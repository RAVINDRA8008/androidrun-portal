# AAGNA UNIFIED OS — Full Forensic Audit & Root-Cause Report

> **Status:** Read-only investigation complete (0 source files edited, 0 rebuilds run).
> **Device tested:** OnePlus `CPH2767` (`OP612DL1`), **Android 16 (SDK 36)**, via USB `adb`.
> **Why actions only opened YouTube and stopped:** There is not just one bug — there are **14 stacked P0 bugs** across the Accessibility Bridge, Fast Router, Sarvam Prism schema, MobileRun loop timing, Voice DSP/audio routing, and background UI lifecycle.

---

## 1. Live Test Evidence (Without Rebuilding)

| Component | Live Test Result |
| :--- | :--- |
| Phone state (`adb`) | `KEY: OK`, `A11Y: OK` (`MobilerunAccessibilityService`), `RECORD_AUDIO: granted`, **`IME: OFF`** (still Gboard) |
| `sarvam-105b` Manager (`reasoning_effort: "low"`) | **HTTP 200 in `0.39 s`** — returned `["Open YouTube", "Search for OM song", "Play the song"]` |
| `sarvam-105b` Executor (`reasoning_effort: "none"`) | **HTTP 200 in `0.25 s`** — returned `tap_element`, **but guessed `index: 0`** for a `1.` item |
| `sarvam-prism` (`/v2/systemone`) — current payload | **HTTP 400 in `0.15 s`** (`'model' is required`) |
| `sarvam-prism` — with `model` only | **HTTP 422 in `0.15 s`** (`choice.criteria: Field required; choice.options: Extra inputs are not permitted`) |
| `sarvam-prism` — with fixed schema | **HTTP 200 in `0.749 s`** (returns `answers.*.noul` + `answers.action_category.probabilities`) |

### Why Keys / Custom TTS Were Empty on First Install
- This workspace was freshly cloned from `RAVINDRA8008/androidrun-portal`. `local.properties` is gitignored (lines 3 & 15 of `.gitignore`) and was not present, and `SARVAM_API_KEY` is not set in the OS environment.
- **Recommended clean setup (zero secret leakage to Git):** put `SARVAM_API_KEY=...` in gitignored `local.properties` — `app/build.gradle.kts` already wires it into `BuildConfig.DEFAULT_SARVAM_API_KEY` so debug builds come pre-seeded automatically without hardcoding secrets in tracked Kotlin files.

---

## 2. All 14 P0 Bugs (Direct Causes of Half-Actions / Silent Failures)

### Layer A — Accessibility Bridge & Fast Router
1. **`PortalBridge.observeScreen()` does NOT flatten `ElementNode.children`**
   - *Where:* `aagna/bridge/PortalBridge.kt:82-115` (vs `MobilerunAccessibilityService.kt:847-851`)
   - *Why it breaks:* `getVisibleElements()` returns a **tree** of root `ElementNode`s with all real buttons/inputs nested inside `el.children`. The bridge only reads the top-level list, so the LLM only sees 1–3 root `FrameLayout`s on YouTube/WhatsApp/Swiggy/Zomato/Gmail. Fingerprints also collide across different screens → false `cycle` stops.
   - *Fix:* Recursively flatten `el.children` in DFS order using an `IdentityHashMap`-backed visited set before building `RawElementSnapshot`s.

2. **`clickableIndex` is ALWAYS `-1` → `tapTargets` is ALWAYS empty → `TapElement` ALWAYS fails**
   - *Where:* `aagna/bridge/PortalBridge.kt:103-105`, `PortalBridgeModels.kt:23`, `ElementNode.kt:23`
   - *Why it breaks:* `MobilerunAccessibilityService.collectVisibleElements()` never sets `clickableIndex` (stays `-1`). `RawElementSnapshot.isTappable` requires `clickable && clickableIndex >= 0`, so **every single element renders with `- `**, `buildTapTargets()` returns an empty map, and every `tap_element(i)` fails with `"Unknown element index"`.
   - *Fix:* After flattening, compute `tappable = isClickable || isEditable || el.clickableIndex >= 0` and assign `effectiveClickableIndex = if (el.clickableIndex >= 0) el.clickableIndex else if (tappable) index else -1`.

3. **`LocalFastRouter` silently hijacks multi-step commands**
   - *Where:* `aagna/mobilerun/LocalFastRouter.kt:30-33, 67-78, 153-163, 172-174` (and `InProcessDeviceBridge.kt:238`)
   - *Why it breaks:* `OPEN_APP_REGEX` matches `"open <anything>"` unless one of 10 literal words appears. Commands like `"open YouTube to watch cricket"`, `"open YouTube find MrBeast"`, or `"open WhatsApp call Mom"` pass as `OpenApp(...)`, substring-match `"youtube"`/`"whatsapp"`, launch the app, and **discard the rest of the command**.
   - *Fix:* Reject `OpenApp` when `appQuery` has `> 3` words or a comma, expand `COMPLEX_TASK_MARKERS` (`" to "`, `" for "`, `" find "`, `" watch "`, `" call "`, `" check "`, `" get "`, `" type "`, `" show "`, `" tell "`), and match exact app labels/aliases instead of substring matching inside a sentence.

### Layer B — Sarvam Prism & MobileRun 1.0 Loop
4. **`PrismSafetyGate` missing `"model": "sarvam-prism"` (HTTP 400 — verified live)**
   - *Where:* `aagna/mobilerun/PrismSafetyGate.kt:95-99`
   - *Fix:* Add `put("model", MODEL)` to `buildRequestPayload()`.

5. **`PrismSafetyGate` sends `"options"` instead of `"criteria"` map (HTTP 422 — verified live)**
   - *Where:* `aagna/mobilerun/PrismSafetyGate.kt:90`
   - *Fix:* Replace `put("options", JSONArray(...))` with `put("criteria", JSONObject().apply { ... })` mapping each category name to its description.

6. **`PrismSafetyGate.TIMEOUT_MS = 800L` vs ~749 ms live RTT**
   - *Where:* `aagna/mobilerun/PrismSafetyGate.kt:26`, `SarvamApiClient.kt:182-186`
   - *Why it breaks:* `connectTimeout = readTimeout = callTimeout = 800L` leaves almost zero margin for TLS handshake or mobile data jitter → constant fail-closed timeouts.
   - *Fix:* Bump `TIMEOUT_MS` to `2500L`–`3000L` and separate `connectTimeout` from `callTimeout`.

7. **`MobileRunLoop` has ZERO settle delay after `execute(action)` before `observeScreen()`**
   - *Where:* `aagna/mobilerun/MobileRunLoop.kt:190-196`
   - *Why it breaks:* `start_app` returns in ~5 ms while Android takes 400–1500 ms to render; `GestureController.tap`/`swipe` are async. Immediate `observeScreen()` reads the **stale pre-action screen**, falsely records `screenChanged = false`, confuses the Executor, and trips `StuckRecoveryPolicy`.
   - *Fix:* Action-aware settle waits (`StartApp`/`OpenDeepLink`: poll until `packageName` changes up to ~2000 ms; `Swipe`: `durationMs + 250 ms`; `Tap`/`TapElement`/`Key`/`Type`/`StopApp`: ~450–600 ms; `Wait`: 0 ms extra).

8. **`SarvamExecutorClient` never tells `sarvam-105b` indices are 1-based + throws uncaught exception**
   - *Where:* `aagna/mobilerun/SarvamExecutorClient.kt:79-83, 210-241`
   - *Why it breaks:* Confirmed live — `sarvam-105b` (`reasoning_effort: "none"`) guessed `tap_element(index: 0)` for `1. Button: "Search"`. After 3 failed `<repair>` retries, `IllegalArgumentException` crashes straight out of `MobileRunLoop.run()`.
   - *Fix:* State 1-based indexing explicitly in `SYSTEM_PROMPT`, include `Valid tap_element indices: [...]` on attempt 1, and catch `IllegalArgumentException` in `MobileRunLoop` to replan instead of crashing.

9. **`MobileRunLoop` exits prematurely with stale `plan.findings`**
   - *Where:* `aagna/mobilerun/MobileRunLoop.kt:132-141, 258-265`
   - *Why it breaks:* Once all subgoals in the first plan finish, it immediately returns `success = true` without verifying the overall goal on the current screen, and speaks the initial pre-action `plan.findings`.
   - *Fix:* Track the last `Complete.message` and run a verification Manager call before declaring overall success.

10. **`MobileRunLoop` runs Prism on harmless navigation actions**
    - *Where:* `aagna/mobilerun/MobileRunLoop.kt:275-280`
    - *Why it breaks:* `Swipe`, `StartApp`, and `Key("back"|"home"|"recents")` each pay a ~750 ms+ Prism round-trip and risk false confirmation pauses (especially at Indic `0.70` threshold).
    - *Fix:* Gate risky/mutating actions (`TapElement`, `Tap`, `Type`, `OpenDeepLink`, `StopApp`, `Key("enter")`) and skip Prism on purely navigational actions.

### Layer C — Voice Duplex & Audio Routing
11. **`BulbulTtsClient` discards `VoiceDsp` return values & passes wrong `sampleRate`**
    - *Where:* `aagna/voice/BulbulTtsClient.kt:279, 281, 305, 329`
    - *Why it breaks:* `VoiceDsp.applySoftLimiter`, `applyFadeIn`, and `applyFadeOut` return a **new** `ShortArray`. Calling them without reassignment means soft-limiting, fade-in, and fade-out **never run** — AND passing `tail.size` / `240` as `sampleRate` produces a flat DC plateau (pops/clicks on stop & barge-in).
    - *Fix:* Reassign returned arrays and pass `SAMPLE_RATE, VoiceDsp.FADE_MS`.

12. **`MODE_IN_COMMUNICATION` + `USAGE_VOICE_COMMUNICATION` routes TTS to earpiece (nearly silent)**
    - *Where:* `aagna/voice/SaarasSttClient.kt:445`, `aagna/voice/BulbulTtsClient.kt:398`
    - *Why it breaks:* On OnePlus / Android 16, `MODE_IN_COMMUNICATION` without selecting `TYPE_BUILTIN_SPEAKER` routes TTS to the earpiece instead of loudspeaker.
    - *Fix:* Call `audioManager.setCommunicationDevice(speaker)` (API 31+) when no wired/BT headset is connected, and `clearCommunicationDevice()` on restore.

### Layer D — Activity Lifecycle, Safety UX & Wake-Word
13. **Invisible inline Safety Hold card (silent `user_denied` after 25 s)**
    - *Where:* `aagna/AagnaAgentActivity.kt:318-358, 460-482`
    - *Why it breaks:* When the agent is inside YouTube/WhatsApp, `AagnaAgentActivity` is in the background. `safetyHoldCard` becomes `VISIBLE` invisibly behind YouTube, waits 25 s on `CountDownLatch`, then fails closed with `user_denied`.
    - *Fix:* Speak a short TTS prompt AND post a high-priority notification with **Confirm / Cancel** `PendingIntent` actions (or an overlay dialog when `SYSTEM_ALERT_WINDOW` is granted) so the user can approve without leaving YouTube.

14. **`onDestroy()` kills the active loop + Wake-word drops trailing commands + missing `POST_NOTIFICATIONS`**
    - *Where:* `aagna/AagnaAgentActivity.kt:660-669`, `aagna/service/AagnaVoiceService.kt:79-99, 132-145`
    - *Why it breaks:* Rotation or OEM background kill aborts the loop mid-goal. `AagnaAgentActivity` never handles `EXTRA_COMMAND` (`onCreate`/`onNewIntent`) or `ACTION_WAKE_WORD` broadcast, and Android 10–16 blocks background `startActivity()` from a service. `POST_NOTIFICATIONS` is never requested on Android 13–16.
    - *Fix:* Move active loop state/logs/safety latch into a process-scoped `AagnaSessionController`, handle `EXTRA_COMMAND` + `ACTION_WAKE_WORD`, and request `POST_NOTIFICATIONS` on API 33+.

---

## 3. High-Impact P1 Bugs Summary

| File | Bug | Fix |
| :--- | :--- | :--- |
| `PortalBridge.kt:246-276` | `fallbackTypeViaAccessibility()` ignores `clear`, skips `findEditableNode`, relies on blocked background clipboard paste | Reuse `svc.inputText(text, clear)` before clipboard fallback |
| `PortalBridge.kt:283-326` | `Key("enter")` fails without IME; `"search"`/`"tab"`/`"space"` rejected | Add `"search"`, `"tab"`, `"space"` handling |
| `PortalBridge.kt:88-90` | Pollutes empty `resourceId` with synthetic `el.id` | Keep `resourceId = ""` when `viewIdResourceName` is absent |
| `StuckRecoveryPolicy.kt:52-74` | Lifetime `visitCounts` counts `Wait` and legitimate revisits | Exclude `Wait` from unchanged/visit counters; scope per subgoal |
| `MobileRunLoop.kt:94-96, 67-76` | Wipes `recentActions`/`lastStep` on subgoal transition; replan lacks recent history | Carry last 2–3 actions + remaining budget across subgoals |
| `MobileRunLoop.kt:145-190` | `cancelled` not re-checked right before `execute(action)` | Re-check `cancelled.get()` before executing |
| `SarvamManagerClient.kt:168-171` | No `JSONException` catch / retry on malformed Manager tool JSON | Catch `JSONException` and throw/repair |
| `BulbulTtsClient.kt:105, 207, 254, 286` | Stale epoch promoted, `onFailure` passes `0` instead of `1006`, server `error` frames ignored, `WRITE_BLOCKING` holds `audioLock` on WS thread, `speaking=false` before buffer drains | Reject `turnEpoch < activeEpoch`, pass `1006`, handle `error` frames, dedicated playback thread + `2x` buffer |
| `SaarasSttClient.kt:320, 369, 497` | `WS 1000` kills STT while running, `AudioRecord.read < 0` infinite spin, duplicate `onError` | Reconnect on `1000` if `running`, cap read errors, emit fatal error once |
| `AagnaAgentActivity.kt:99, 252, 361, 460` | Uncaught Keystore `encrypt()` crash risk, `pocketModeSwitch` doesn't sync real service state, trace log wiped on recreate, `CountDownLatch` stale-click race | Wrap `encrypt()` in `runCatching`, expose `AagnaVoiceService.isRunning`, keep log buffer in controller, add confirmation token ID |
| `WakeWordAndPocketGuard.kt:116, 265` | Fixed 450 ms infinite restart loop on fatal `SpeechRecognizer` errors + partial/final double trigger | Stop on fatal errors, backoff on transient errors, 1500 ms debounce |

---

## 4. P2 Polish Items
- Add popup/banner dismissal hints to `app/src/main/assets/app_cards/android/youtube.md` and duplicate contact/group confirmation hints to `whatsapp.md`.
- Cap total stored entries in `MemoryStoreCore.addFact()` (e.g., 100–200, pruning oldest `EPISODIC` first).
- Reset `bargedInThisUtterance` in `SaarasSttClient.onOpen()` and track `lastServerMessageAtMs` separately from send time so ping keepalive fires while streaming.
- Guard `BulbulTtsClient.cancelPing()` with an epoch check and synchronize `activeWs` assignment.
- Remove `"1003"` retry spam when caused by invalid config; handle `InterruptedException` in `WsOpenStagger`.
- Consider adding `MobilerunKeyboardIME` activation prompt (or `adb shell ime enable/set` during USB testing) so `IME: ON` works reliably for typing.

---

## 5. Recommended Fix Order (Minimal, Clean Batches)
1. **Batch 1 (Fixes "opens YouTube and does nothing"):** `PortalBridge.kt` (flatten children + synthesize `clickableIndex` + `svc.inputText` fallback + clean `resourceId`), `LocalFastRouter.kt` (stop hijacking multi-step commands), `PrismSafetyGate.kt` (`model`, `criteria`, `TIMEOUT_MS = 2500L` + update `PrismSafetyGateTest.kt`), `SarvamExecutorClient.kt` (1-based index prompt + catch/replan), `MobileRunLoop.kt` (settle waits, skip Prism on nav-only, re-check cancel, goal verification).
2. **Batch 2 (Fixes invisible confirmation & loop survival):** `AagnaSessionController` / `AagnaVoiceService` notification with Confirm/Cancel actions + `EXTRA_COMMAND` + `POST_NOTIFICATIONS` + `AagnaAgentActivity` sync/log retention + confirmation token ID.
3. **Batch 3 (Fixes silent/popping voice):** `BulbulTtsClient.kt` (assign DSP returns, pass `SAMPLE_RATE`, stale epoch rejection, `1006` retry, error frame handling, playback queue), `SaarasSttClient.kt` (speakerphone routing via `setCommunicationDevice`, `WS 1000` reconnect, read-error cap).
4. **Local key seeding (non-committed):** Put `SARVAM_API_KEY` in gitignored `local.properties` so `BuildConfig.DEFAULT_SARVAM_API_KEY` pre-populates debug builds automatically with zero secrets in git.
