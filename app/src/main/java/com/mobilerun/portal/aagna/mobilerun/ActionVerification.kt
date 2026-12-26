package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.*
import java.util.concurrent.atomic.AtomicBoolean

object ActionVerification {
    fun changed(before: ScreenObservation, after: ScreenObservation) =
        before.fingerprint.digest != after.fingerprint.digest ||
            before.focusedText != after.focusedText || before.keyboardVisible != after.keyboardVisible

    fun matches(action: AgentAction, result: ActionResult, before: ScreenObservation, after: ScreenObservation): Boolean {
        if (!result.success || after.blockedBySecureScreen || after.packageName.isBlank()) return false
        return when (action) {
            is AgentAction.StartApp -> after.packageName.equals(result.data ?: action.appId, true)
            is AgentAction.StopApp -> before.packageName == (result.data ?: action.appId) &&
                after.packageName != before.packageName
            is AgentAction.Type -> if (action.clear) after.focusedText == action.text
                else after.focusedText != before.focusedText && after.focusedText.contains(action.text)
            is AgentAction.ListApps -> !result.data.isNullOrBlank()
            is AgentAction.Wait -> true
            is AgentAction.Complete -> false
            else -> changed(before, after)
        }
    }

    fun observe(driver: DeviceDriver, action: AgentAction, result: ActionResult, before: ScreenObservation,
        cancelled: AtomicBoolean, sleep: (Long) -> Unit): ScreenObservation? {
        val attempts = when (action) {
            is AgentAction.StartApp, is AgentAction.OpenDeepLink -> 16
            is AgentAction.Wait, is AgentAction.ListApps -> 1
            else -> 7
        }
        var latest: ScreenObservation? = null
        repeat(if (result.success) attempts else 1) { i ->
            if (cancelled.get()) return null
            if (attempts > 1) sleep(if (i == 0 && action is AgentAction.Swipe)
                action.durationMs.coerceIn(10, 5000) + 120L else if (i < 2) 150L else 260L)
            val current = driver.observeScreen()
            latest = current
            if (current != null && (current.blockedBySecureScreen || matches(action, result, before, current))) {
                return current
            }
        }
        return latest
    }
}

object ActionRisk {
    private val sensitive = Regex("""(?i)\b(send|share|pay|buy|purchase|order|checkout|transfer|delete|remove|reset|call|dial|post|publish|subscribe|install|uninstall|allow|grant|confirm|agree|submit|sign in|log in|password|permission|approve|authorize|book|donate|erase|upload|withdraw|accept|enable|disable)\b""")
    private val navigation = setOf("search", "back", "home", "play", "pause", "close", "cancel",
        "navigate up", "go back", "clear search")

    fun target(action: AgentAction, screen: ScreenObservation): RawElementSnapshot? = when (action) {
        is AgentAction.TapElement -> screen.tapTargets[action.index]
        is AgentAction.Tap -> screen.tapTargets.values.filter {
            action.x in it.left until it.right && action.y in it.top until it.bottom
        }.minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
        else -> null
    }

    fun local(action: AgentAction, screen: ScreenObservation): SafetyDecision? {
        val label = target(action, screen)?.let { it.displayLabel.ifBlank { it.resourceId.substringAfterLast('/') } }
            .orEmpty().trim()
        val risky = target(action, screen)?.resourceId?.endsWith("/send") == true ||
            sensitive.containsMatchIn(label.replace('_', ' ')) ||
            action is AgentAction.StopApp || action is AgentAction.OpenDeepLink ||
            (action is AgentAction.Tap && label.isBlank()) ||
            (action is AgentAction.Key && action.nameOrCode.lowercase() !in setOf("back","home","search","recents")) ||
            screen.packageName.contains("permissioncontroller")
        return when {
            risky -> SafetyDecision(true, "Review this action in ${screen.appName}", 1.0, "sensitive")
            label.lowercase() in navigation -> SafetyDecision(false, "Navigation", 0.0, "safe_navigation")
            else -> null
        }
    }
}
