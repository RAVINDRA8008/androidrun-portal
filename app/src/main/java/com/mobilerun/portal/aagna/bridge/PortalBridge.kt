package com.mobilerun.portal.aagna.bridge

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.input.MobilerunKeyboardIME
import com.mobilerun.portal.input.TextInputResult
import com.mobilerun.portal.model.ElementNode
import com.mobilerun.portal.service.GestureController
import com.mobilerun.portal.service.MobilerunAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * In-process bridge over Mobilerun's AccessibilityService, GestureController,
 * ActionDispatcher, and MobilerunKeyboardIME.
 */
class PortalBridge(private val context: Context) {

    @Volatile
    private var lastTapTargets: Map<Int, RawElementSnapshot> = emptyMap()

    fun isAccessibilityConnected(): Boolean = MobilerunAccessibilityService.getInstance() != null

    fun isKeyboardSelected(): Boolean = MobilerunKeyboardIME.isSelected(context)

    fun observeScreen(): ScreenObservation? {
        val svc = MobilerunAccessibilityService.getInstance() ?: return null
        val phoneState = runCatching { svc.getPhoneState() }.getOrNull() ?: return null

        val pkg: String
        val act: String
        val appName: String
        val keyboardVisible: Boolean
        val focusedText: String
        val focusedNode = phoneState.focusedElement
        try {
            pkg = phoneState.packageName.orEmpty()
            act = phoneState.activityName.orEmpty()
            appName = phoneState.appName.orEmpty()
            keyboardVisible = phoneState.keyboardVisible
            focusedText = if (focusedNode != null) {
                val isPwd = runCatching { focusedNode.isPassword }.getOrDefault(false)
                val raw = runCatching { focusedNode.text?.toString().orEmpty() }.getOrDefault("")
                PrivacyFirewall.sanitizeNodeText(raw, isPwd)
            } else {
                ""
            }
        } finally {
            runCatching { focusedNode?.recycle() }
        }

        // Security check FIRST: never read the accessibility tree on protected screens.
        if (PrivacyFirewall.isProtectedScreen(pkg, act)) {
            lastTapTargets = emptyMap()
            return ScreenObservation(
                packageName = pkg,
                appName = appName,
                activityName = act,
                keyboardVisible = keyboardVisible,
                focusedText = "",
                elements = emptyList(),
                tapTargets = emptyMap(),
                formattedText = "",
                wrappedPromptText = PrivacyFirewall.wrapUntrustedTree("[SECURE_SCREEN_BLOCKED]"),
                fingerprint = PortalBridgeFormatter.computeFingerprint(pkg, act, emptyList()),
                blockedBySecureScreen = true,
                blockReason = "Protected banking/UPI screen detected ($pkg). Hand off to user."
            )
        }

        val rawNodes = runCatching { svc.getVisibleElements() }.getOrElse { emptyList() }
        val flatNodes = flattenElements(rawNodes)
        val snapshots = ArrayList<RawElementSnapshot>(flatNodes.size)
        for ((index, el) in flatNodes.withIndex()) {
            val snap = runCatching {
                val node = el.nodeInfo
                val isPassword = runCatching { node.isPassword }.getOrDefault(false)
                val rawNodeText = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
                val contentDesc = runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault("")
                val nodePkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("")
                val resId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault("")
                val isClickable = runCatching { node.isClickable }.getOrDefault(false)
                val isEditable = runCatching { node.isEditable }.getOrDefault(false)
                val tappable = isClickable || isEditable || el.clickableIndex >= 0
                val hasMeaningfulLabel = rawNodeText.isNotBlank() || contentDesc.isNotBlank()
                // Drop unlabeled, non-interactive layout wrappers (FrameLayout/ViewGroup noise)
                // that drown out real buttons/inputs in YouTube/WhatsApp/Swiggy trees.
                if (!tappable && !hasMeaningfulLabel && !isPassword) {
                    return@runCatching null
                }
                val effectiveClickableIndex = if (el.clickableIndex >= 0) {
                    el.clickableIndex
                } else if (tappable) {
                    index
                } else {
                    -1
                }
                val rect = el.rect
                RawElementSnapshot(
                    index = index,
                    className = el.className,
                    resourceId = resId,
                    text = rawNodeText,
                    contentDescription = contentDesc,
                    packageName = nodePkg,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                    clickable = tappable,
                    clickableIndex = effectiveClickableIndex,
                    editable = isEditable,
                    isPassword = isPassword
                )
            }.getOrNull()
            // Never recycle el.nodeInfo; Portal owns and recycles ElementNode instances.
            if (snap != null) {
                snapshots.add(snap)
            }
        }

        val filtered = PortalBridgeFormatter.filterElements(snapshots, context.packageName)
            .let { list ->
                if (list.size > MAX_PROMPT_ELEMENTS) {
                    // Prioritize labeled/editable elements first while preserving top-to-bottom order.
                    list.filter { it.editable || it.displayLabel.isNotBlank() || it.resourceId.isNotBlank() }
                        .take(MAX_PROMPT_ELEMENTS)
                } else {
                    list
                }
            }
        val tapTargets = PortalBridgeFormatter.buildTapTargets(filtered)
        lastTapTargets = tapTargets
        android.util.Log.i(
            "AagnaBridge",
            "pkg=$pkg kb=$keyboardVisible flat=${flatNodes.size} kept=${filtered.size} taps=${tapTargets.size}"
        )

        val formattedText = PortalBridgeFormatter.formatPhoneState(
            appName = appName,
            packageName = pkg,
            keyboardVisible = keyboardVisible,
            focusedText = focusedText,
            elements = filtered,
            tapTargets = tapTargets,
            textSanitizer = PrivacyFirewall::sanitizeNodeText
        )
        val wrappedPromptText = PrivacyFirewall.wrapUntrustedTree(formattedText)
        val fingerprint = PortalBridgeFormatter.computeFingerprint(pkg, act, filtered)

        return ScreenObservation(
            packageName = pkg,
            appName = appName,
            activityName = act,
            keyboardVisible = keyboardVisible,
            focusedText = focusedText,
            elements = filtered,
            tapTargets = tapTargets,
            formattedText = formattedText,
            wrappedPromptText = wrappedPromptText,
            fingerprint = fingerprint,
            blockedBySecureScreen = false,
            blockReason = null
        )
    }

    fun probeSecureWindowFlag(timeoutMs: Long = 1500L): Boolean {
        val svc = MobilerunAccessibilityService.getInstance() ?: return false
        val res = runCatching {
            svc.takeScreenshotBase64(hideOverlay = true).get(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
        return PrivacyFirewall.isSecureWindowError(res)
    }

    fun execute(action: AgentAction): ActionResult {
        return when (action) {
            is AgentAction.TapElement -> executeTapElement(action)
            is AgentAction.Tap -> executeTap(action)
            is AgentAction.Swipe -> executeSwipe(action)
            is AgentAction.Type -> executeType(action)
            is AgentAction.Key -> executeKey(action)
            is AgentAction.Wait -> executeWait(action)
            is AgentAction.StartApp -> executeStartApp(action)
            is AgentAction.StopApp -> executeStopApp(action)
            is AgentAction.ListApps -> executeListApps(action)
            is AgentAction.OpenDeepLink -> executeOpenDeepLink(action)
            is AgentAction.Complete -> ActionResult(action.success, action.message, action.name)
        }
    }

    private fun executeTapElement(action: AgentAction.TapElement): ActionResult {
        val target = lastTapTargets[action.index]
            ?: return ActionResult(false, "Unknown element index: ${action.index}", action.name)
        val ok = GestureController.tap(target.centerX, target.centerY)
        return if (ok) {
            val labelHint = target.displayLabel.take(40).ifBlank { target.resourceId.substringAfterLast('/') }
            val labelPart = if (labelHint.isNotBlank()) " '$labelHint'" else ""
            ActionResult(
                success = true,
                message = "Tapped element ${action.index}$labelPart at (${target.centerX}, ${target.centerY})",
                actionName = action.name
            )
        } else {
            ActionResult(false, "Failed to tap element ${action.index}", action.name)
        }
    }

    private fun executeTap(action: AgentAction.Tap): ActionResult {
        val svc = MobilerunAccessibilityService.getInstance()
            ?: return ActionResult(false, "Accessibility service not connected", action.name)
        val bounds = runCatching { svc.getScreenBounds() }.getOrNull()
        if (bounds != null && bounds.right > 0 && bounds.bottom > 0) {
            if (action.x !in 0..bounds.right || action.y !in 0..bounds.bottom) {
                return ActionResult(
                    success = false,
                    message = "Tap coordinates (${action.x}, ${action.y}) out of screen bounds (0..${bounds.right}, 0..${bounds.bottom})",
                    actionName = action.name
                )
            }
        }
        val ok = GestureController.tap(action.x, action.y)
        return if (ok) {
            ActionResult(true, "Tapped (${action.x}, ${action.y})", action.name)
        } else {
            ActionResult(false, "Failed to tap (${action.x}, ${action.y})", action.name)
        }
    }

    private fun executeSwipe(action: AgentAction.Swipe): ActionResult {
        val clampedDuration = action.durationMs.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)
        val ok = GestureController.swipe(action.x1, action.y1, action.x2, action.y2, clampedDuration)
        return if (ok) {
            ActionResult(
                success = true,
                message = "Swiped (${action.x1},${action.y1})->(${action.x2},${action.y2}) in ${clampedDuration}ms",
                actionName = action.name
            )
        } else {
            ActionResult(false, "Failed to dispatch swipe", action.name)
        }
    }

    private fun executeType(action: AgentAction.Type): ActionResult {
        val ime = MobilerunKeyboardIME.getInstance()
        if (ime != null && ime.hasInputConnection()) {
            return when (ime.inputTextResult(action.text, action.clear)) {
                TextInputResult.Verified -> {
                    ActionResult(true, "Typed via Mobilerun Keyboard", action.name)
                }
                TextInputResult.AcceptedUnverified -> {
                    // Treat as success; do NOT fall back to avoid double-typing.
                    ActionResult(true, "Typed via Mobilerun Keyboard (accepted unverified)", action.name)
                }
                TextInputResult.CommitOutcomeUnknown -> {
                    // Treat as committed/do-not-retry to prevent double-typing.
                    ActionResult(true, "Text committed (unverified outcome)", action.name)
                }
                TextInputResult.InputSessionChanged -> {
                    // Safe abort: do NOT fall back or retry.
                    ActionResult(false, "Input session changed before typing", action.name)
                }
                TextInputResult.Rejected -> {
                    fallbackTypeViaAccessibility(action)
                }
            }
        }
        return fallbackTypeViaAccessibility(action)
    }

    private fun flattenElements(roots: List<ElementNode>): List<ElementNode> {
        if (roots.isEmpty()) return emptyList()
        val result = ArrayList<ElementNode>(roots.size * 4)
        val visited = Collections.newSetFromMap(IdentityHashMap<ElementNode, Boolean>())
        fun visit(node: ElementNode) {
            if (!visited.add(node)) return
            result.add(node)
            for (child in node.children) {
                visit(child)
            }
        }
        for (root in roots) {
            visit(root)
        }
        return result
    }

    private fun fallbackTypeViaAccessibility(action: AgentAction.Type): ActionResult {
        val svc = MobilerunAccessibilityService.getInstance()
            ?: return ActionResult(false, "Accessibility service not connected", action.name)

        // Prefer Portal's inputText which handles findEditableNode fallback, append (clear=false), and cursor selection.
        val serviceInputOk = runCatching { svc.inputText(action.text, action.clear) }.getOrDefault(false)
        if (serviceInputOk) {
            return ActionResult(true, "Typed via Accessibility service inputText", action.name)
        }

        val focused = runCatching { svc.getPhoneState().focusedElement }.getOrNull()
            ?: return ActionResult(false, "No focused input field", action.name)
        return try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
            }
            var ok = runCatching {
                focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            if (ok) {
                ActionResult(true, "Typed via Accessibility ACTION_SET_TEXT", action.name)
            } else {
                ok = runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("aagna", action.text))
                    focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)
                if (ok) {
                    ActionResult(true, "Typed via clipboard paste fallback", action.name)
                } else {
                    ActionResult(false, "Text input failed — enable Mobilerun Keyboard", action.name)
                }
            }
        } finally {
            runCatching { focused.recycle() }
        }
    }

    private fun executeKey(action: AgentAction.Key): ActionResult {
        val key = action.nameOrCode.trim().lowercase(Locale.ROOT)
        return when (key) {
            "back" -> performGlobalKey(AccessibilityService.GLOBAL_ACTION_BACK, "back", action.name)
            "home" -> performGlobalKey(AccessibilityService.GLOBAL_ACTION_HOME, "home", action.name)
            "recents" -> performGlobalKey(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents", action.name)
            "enter", "search" -> sendEnterOrSearchAction(
                actionName = action.name,
                preferSearchAction = key == "search"
            )
            "tab" -> sendKeyCode(KeyEvent.KEYCODE_TAB, action.name, allowImeEnterFallback = false)
            "space" -> sendKeyCode(KeyEvent.KEYCODE_SPACE, action.name, allowImeEnterFallback = false)
            "delete", "backspace" -> sendKeyCode(KeyEvent.KEYCODE_DEL, action.name, allowImeEnterFallback = false)
            else -> {
                val numericCode = key.toIntOrNull()
                    ?: return ActionResult(false, "Unknown key: ${action.nameOrCode}", action.name)
                sendKeyCode(numericCode, action.name, allowImeEnterFallback = false)
            }
        }
    }

    private fun performGlobalKey(globalAction: Int, label: String, actionName: String): ActionResult {
        val svc = MobilerunAccessibilityService.getInstance()
            ?: return ActionResult(false, "Accessibility service not connected", actionName)
        val ok = runCatching { svc.performGlobalAction(globalAction) }.getOrDefault(false)
        return if (ok) {
            ActionResult(true, "Performed key: $label", actionName)
        } else {
            ActionResult(false, "Failed global key: $label", actionName)
        }
    }

    private fun sendEnterOrSearchAction(actionName: String, preferSearchAction: Boolean): ActionResult {
        // Universal OS-level submit order for ALL Android apps (search bars, browsers, chat, forms):
        // 1) AccessibilityNodeInfo.ACTION_IME_ENTER (API 30+) — invokes the app's native editor action.
        // 2) InputConnection.performEditorAction(editorInfo.imeOptions & IME_MASK_ACTION) — sends
        //    SEARCH/SEND/GO/DONE directly to the focused input instead of a raw KEYCODE_ENTER (66)
        //    that search bars routinely ignore.
        // 3) Fallback to raw KEYCODE_ENTER via IME.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val svc = MobilerunAccessibilityService.getInstance()
            val focused = runCatching { svc?.getPhoneState()?.focusedElement }.getOrNull()
            if (focused != null) {
                val performed = try {
                    runCatching {
                        focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }.getOrDefault(false)
                } finally {
                    runCatching { focused.recycle() }
                }
                if (performed) {
                    return ActionResult(true, "Submitted IME action via Accessibility", actionName)
                }
            }
        }

        val ime = MobilerunKeyboardIME.getInstance()
        if (ime != null && ime.hasInputConnection()) {
            val ic = runCatching { ime.currentInputConnection }.getOrNull()
            if (ic != null) {
                val rawAction = runCatching {
                    ime.currentInputEditorInfo?.imeOptions?.and(android.view.inputmethod.EditorInfo.IME_MASK_ACTION) ?: 0
                }.getOrDefault(0)
                val editorAction = when {
                    rawAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                        rawAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                        rawAction == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                        rawAction == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT ||
                        rawAction == android.view.inputmethod.EditorInfo.IME_ACTION_DONE -> rawAction
                    preferSearchAction -> android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                    else -> android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                }
                val actionOk = runCatching { ic.performEditorAction(editorAction) }.getOrDefault(false)
                if (actionOk) {
                    return ActionResult(true, "Submitted IME editor action ($editorAction)", actionName)
                }
            }
        }

        return sendKeyCode(KeyEvent.KEYCODE_ENTER, actionName, allowImeEnterFallback = false)
    }

    private fun sendKeyCode(keyCode: Int, actionName: String, allowImeEnterFallback: Boolean): ActionResult {
        val ime = MobilerunKeyboardIME.getInstance()
        if (ime != null && ime.hasInputConnection()) {
            val ok = runCatching { ime.sendKeyEventDirect(keyCode) }.getOrDefault(false)
            if (ok) {
                return ActionResult(true, "Sent keyCode $keyCode via IME", actionName)
            }
        }
        if (allowImeEnterFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val svc = MobilerunAccessibilityService.getInstance()
            val focused = runCatching { svc?.getPhoneState()?.focusedElement }.getOrNull()
            if (focused != null) {
                return try {
                    val ok = runCatching {
                        focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }.getOrDefault(false)
                    if (ok) {
                        ActionResult(true, "Sent IME enter via Accessibility", actionName)
                    } else {
                        ActionResult(false, "Failed to send enter key", actionName)
                    }
                } finally {
                    runCatching { focused.recycle() }
                }
            }
        }
        return ActionResult(false, "IME unavailable to send keyCode $keyCode", actionName)
    }

    private fun executeWait(action: AgentAction.Wait): ActionResult {
        return try {
            Thread.sleep(WAIT_DURATION_MS)
            ActionResult(true, "Waited ${WAIT_DURATION_MS}ms", action.name)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ActionResult(false, "Wait interrupted", action.name)
        }
    }

    private fun executeStartApp(action: AgentAction.StartApp): ActionResult {
        if (action.appId == android.provider.Settings.ACTION_WIFI_SETTINGS) {
            val intent = Intent(action.appId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val handler = intent.resolveActivity(context.packageManager)
                ?: return ActionResult(false, "No Wi-Fi settings handler", action.name)
            return runCatching {
                context.startActivity(intent)
                ActionResult(true, "Opened Wi-Fi settings", action.name, data = handler.packageName)
            }.getOrElse { ActionResult(false, "Could not open Wi-Fi settings", action.name) }
        }
        val targetPkg = resolveLaunchablePackage(action.appId)
            ?: return ActionResult(false, "App not found: ${action.appId}", action.name)
        if (PrivacyFirewall.isProtectedScreen(targetPkg)) {
            return ActionResult(
                success = false,
                message = "Protected banking/UPI app ($targetPkg) cannot be opened by the agent. Hand off to user.",
                actionName = action.name,
                requiresUserHandoff = true
            )
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return ActionResult(false, "Cannot launch package: $targetPkg", action.name)

        return runCatching {
            context.startActivity(launchIntent)
            ActionResult(true, "Started $targetPkg", action.name, data = targetPkg)
        }.getOrElse { e ->
            ActionResult(false, "Failed to start $targetPkg: ${e.message}", action.name)
        }
    }

    private fun executeStopApp(action: AgentAction.StopApp): ActionResult {
        val targetPkg = resolveLaunchablePackage(action.appId)
            ?: action.appId.trim().takeIf { it.contains('.') }
            ?: return ActionResult(false, "App not found: ${action.appId}", action.name)

        if (targetPkg == context.packageName) {
            return ActionResult(false, "Refusing to stop self ($targetPkg)", action.name)
        }

        val svc = MobilerunAccessibilityService.getInstance()
        if (svc != null) {
            val response = runCatching {
                svc.getActionDispatcher().dispatch("app/stop", JSONObject().put("package", targetPkg))
            }.getOrNull()
            if (response != null && response !is ApiResponse.Error) {
                return ActionResult(true, "Stopped $targetPkg via ActionDispatcher", action.name, data = targetPkg)
            }
        }

        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.killBackgroundProcesses(targetPkg)
            ActionResult(true, "Requested stop for $targetPkg", action.name, data = targetPkg)
        }.getOrElse { e ->
            ActionResult(false, "Failed to stop $targetPkg: ${e.message}", action.name)
        }
    }

    private fun executeListApps(action: AgentAction.ListApps): ActionResult {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrElse { emptyList() }
        val seen = HashSet<String>()
        val apps = ArrayList<AppInfo>(resolveInfos.size)

        for (ri in resolveInfos) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (!seen.add(pkg)) continue
            val isSystem = (ai.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!action.includeSystem && isSystem) continue
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty() }
                .getOrDefault("")
                .ifBlank { pkg }
            apps.add(AppInfo(packageName = pkg, label = label, isSystem = isSystem))
        }

        apps.sortBy { it.label.lowercase(Locale.ROOT) }
        val arr = JSONArray()
        for (app in apps) {
            arr.put(
                JSONObject()
                    .put("packageName", app.packageName)
                    .put("label", app.label)
                    .put("isSystem", app.isSystem)
            )
        }
        return ActionResult(true, "Listed ${apps.size} apps", action.name, data = arr.toString())
    }

    private fun executeOpenDeepLink(action: AgentAction.OpenDeepLink): ActionResult {
        if (!PortalBridgeFormatter.validateDeepLink(action.deepLink)) {
            return ActionResult(false, "Invalid or disallowed deep link: ${action.deepLink}", action.name)
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(action.deepLink)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionResult(true, "Opened deep link: ${action.deepLink}", action.name, data = action.deepLink)
        }.getOrElse { e ->
            ActionResult(false, "Failed to open deep link: ${e.message}", action.name)
        }
    }

    private fun resolveLaunchablePackage(appId: String): String? {
        val trimmed = appId.trim()
        if (trimmed.isEmpty()) return null
        val pm = context.packageManager

        if (pm.getLaunchIntentForPackage(trimmed) != null) {
            return trimmed
        }

        val queryLower = trimmed.lowercase(Locale.ROOT)
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrElse { emptyList() }
        var partialMatch: String? = null
        for (ri in apps) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty() }
                .getOrDefault("")
                .trim()
                .lowercase(Locale.ROOT)
            if (label == queryLower) {
                return pkg
            }
            if (partialMatch == null && label.contains(queryLower)) {
                partialMatch = pkg
            }
        }
        return partialMatch
    }

    companion object {
        private const val MIN_SWIPE_DURATION_MS = 10
        private const val MAX_SWIPE_DURATION_MS = 5000
        private const val WAIT_DURATION_MS = 1000L
        private const val MAX_PROMPT_ELEMENTS = 60
    }
}
