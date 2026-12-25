package com.mobilerun.portal.aagna.bridge

import java.security.MessageDigest

data class RawElementSnapshot(
    val index: Int,
    val className: String,
    val resourceId: String,
    val text: String,
    val contentDescription: String,
    val packageName: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val clickableIndex: Int,
    val editable: Boolean,
    val isPassword: Boolean
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val displayLabel: String get() = text.ifBlank { contentDescription }
    val isTappable: Boolean get() = clickable && clickableIndex >= 0
}

data class ScreenFingerprint(
    val packageName: String,
    val activityName: String,
    val sortedElementKeys: List<String>
) {
    val digest: String = computeSha256Hex(
        "$packageName|$activityName|${sortedElementKeys.joinToString(";")}"
    )

    companion object {
        private fun computeSha256Hex(input: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                sb.append(String.format("%02x", b))
            }
            return sb.toString()
        }
    }
}

data class ScreenObservation(
    val packageName: String,
    val appName: String,
    val activityName: String,
    val keyboardVisible: Boolean,
    val focusedText: String,
    val elements: List<RawElementSnapshot>,
    val tapTargets: Map<Int, RawElementSnapshot>,
    val formattedText: String,
    val wrappedPromptText: String,
    val fingerprint: ScreenFingerprint,
    val blockedBySecureScreen: Boolean = false,
    val blockReason: String? = null
)

data class AppInfo(
    val packageName: String,
    val label: String,
    val isSystem: Boolean
)

data class ActionResult(
    val success: Boolean,
    val message: String,
    val actionName: String,
    val data: String? = null,
    val requiresUserHandoff: Boolean = false
)

sealed class AgentAction(val name: String) {
    data class TapElement(val index: Int) : AgentAction("tap_element")
    data class Tap(val x: Int, val y: Int) : AgentAction("tap")
    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int = 300
    ) : AgentAction("swipe")
    data class Type(val text: String, val clear: Boolean = false) : AgentAction("type")
    data class Key(val nameOrCode: String) : AgentAction("key")
    data object Wait : AgentAction("wait")
    data class StartApp(val appId: String) : AgentAction("start_app")
    data class StopApp(val appId: String) : AgentAction("stop_app")
    data class ListApps(val includeSystem: Boolean = false) : AgentAction("list_apps")
    data class OpenDeepLink(val deepLink: String) : AgentAction("open_deep_link")
    data class Complete(val success: Boolean, val message: String) : AgentAction("complete")
}
