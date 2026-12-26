# Aagna background tasks

Use a private debug build on an unlocked test phone. The current build can contain a Sarvam key from local.properties. Keep the APK private.

## Setup

1. Open Aagna Voice. Allow Mobilerun Portal notifications and enable its accessibility service in Android settings. Check that the A11Y indicator is on. Leave the existing keyboard selected unless a target app needs the Portal IME.
2. Start with typed commands. Pocket Mode has separate microphone and wake-word requirements. Aagna's speech input still uses Sarvam.
3. For local testing, turn off network access on a test device or use a build without a key. Restore network access before testing the remote planner.

## CPU test

The 288,964,608-byte Mobile Actions model lives in the application's private files directory as `functiongemma.litertlm`. Installing an update retains it. Clearing app data or uninstalling removes it. The APK does not contain the weights.

Select **Test FunctionGemma CPU** in Aagna Voice. MobileRun should open the system Wi-Fi settings without changing any setting. Reopen Aagna and select **View last Deep Task report**. Check for a fresh CPU timing line, an open_wifi_settings prediction and a successful end. This test cannot fall back to Sarvam. A missing or invalid prediction stops it.

## Checks

| Command or event | Expected result |
| --- | --- |
| Open Settings then go home | Settings comes to the foreground, followed by the launcher. Check the completion notification for two local steps. |
| Open Settings then open Settings | The second step observes the existing package and avoids launching it again. |
| Search YouTube for rain sounds | The remote planner navigates through the app using accessibility controls. |
| Open Settings and find the Android version | The remote planner uses the current screen and reports the version. Compare it with the phone's About page. |
| Stop during a long run | Press Stop in the running notification. Check that no subsequent gestures occur. An action already dispatched cannot be undone. |
| Change the target screen during approval | The agent must discard the old action if the screen or target changed. |
| Deny an approval or leave it unanswered | Nothing is dispatched after denial or the 60-second timeout. Test only with a disposable fixture, never with a real recipient or purchase. |

## Limits

The agent runs one user-initiated task at a time. A foreground service keeps working when the activity closes. Force-stop and process death end the run without replay. Use the notification buttons while the target app is visible. Opening the dashboard during approval changes the target screen.

FunctionGemma runs on two CPU threads for supported single-step navigation and app-opening requests. The model proposes a tool call. Aagna validates it against the original command and installed apps before execution. Normal commands can fall back to local rules. The dedicated CPU test rejects an invalid or absent prediction. After 60 seconds of inactivity the engine releases its model.

Complex goals may send the instruction and sanitized accessibility text to Sarvam. Protected screens require manual handoff. A changed page is evidence of UI progress only. Check the final result in the destination app before retrying a potentially irreversible action.
