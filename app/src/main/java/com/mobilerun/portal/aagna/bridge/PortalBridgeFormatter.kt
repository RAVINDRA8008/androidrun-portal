package com.mobilerun.portal.aagna.bridge

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

object PortalBridgeFormatter {

    const val GBOARD_ID_PREFIX = "com.google.android.inputmethod.latin:id/"
    const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"

    private val ALLOWED_DEEP_LINK_SCHEMES = setOf("http", "https", "geo", "tel")

    fun filterElements(
        raw: List<RawElementSnapshot>,
        selfPackageName: String
    ): List<RawElementSnapshot> {
        val selfIdPrefix = if (selfPackageName.isNotEmpty()) "$selfPackageName:id/" else ""
        return raw.filterNot { el ->
            (selfPackageName.isNotEmpty() && el.packageName == selfPackageName) ||
                (selfIdPrefix.isNotEmpty() && el.resourceId.startsWith(selfIdPrefix)) ||
                el.packageName == GBOARD_PACKAGE ||
                el.resourceId.startsWith(GBOARD_ID_PREFIX)
        }
    }

    fun buildTapTargets(elements: List<RawElementSnapshot>): Map<Int, RawElementSnapshot> {
        val targets = LinkedHashMap<Int, RawElementSnapshot>()
        var nextIndex = 1
        for (el in elements) {
            if (el.isTappable) {
                targets[nextIndex++] = el
            }
        }
        return targets
    }

    fun formatPhoneState(
        appName: String,
        packageName: String,
        keyboardVisible: Boolean,
        focusedText: String,
        elements: List<RawElementSnapshot>,
        tapTargets: Map<Int, RawElementSnapshot>,
        textSanitizer: (text: String, isPassword: Boolean) -> String = { t, p ->
            if (p) "[REDACTED:PWD]" else t
        }
    ): String {
        val sb = StringBuilder()
        val sanitizedAppName = sanitizeInline(textSanitizer(appName, false))
        val sanitizedPackage = sanitizeInline(packageName)
        val sanitizedFocused = sanitizeInline(textSanitizer(focusedText, false))
        val keyboardLabel = if (keyboardVisible) "Visible" else "Hidden"

        sb.append("**Current Phone State:**\n")
        sb.append("• **App:** ").append(sanitizedAppName).append(" (").append(sanitizedPackage).append(")\n")
        sb.append("• **Keyboard:** ").append(keyboardLabel).append('\n')
        sb.append("• **Focused Element:** '").append(sanitizedFocused).append("'\n")
        sb.append('\n')
        sb.append("Current Clickable UI elements:")

        val indexToTapNumber = HashMap<Int, Int>(tapTargets.size)
        for ((tapNumber, element) in tapTargets) {
            indexToTapNumber[element.index] = tapNumber
        }

        for (el in elements) {
            val tapNumber = indexToTapNumber[el.index]
            val prefix = if (tapNumber != null) "$tapNumber." else "-"
            val className = sanitizeInline(el.className).ifEmpty { "View" }
            val resourceId = sanitizeInline(el.resourceId)
            val label = sanitizeInline(textSanitizer(el.displayLabel, el.isPassword))
            val bounds = "(${el.left},${el.top},${el.right},${el.bottom})"

            sb.append('\n')
            sb.append(prefix).append(' ').append(className).append(": ")
            when {
                resourceId.isNotEmpty() && label.isNotEmpty() -> {
                    sb.append('"').append(resourceId).append("\", \"").append(label).append("\" - ").append(bounds)
                }
                resourceId.isNotEmpty() -> {
                    sb.append('"').append(resourceId).append("\" - ").append(bounds)
                }
                label.isNotEmpty() -> {
                    sb.append('"').append(label).append("\" - ").append(bounds)
                }
                else -> {
                    sb.append(bounds)
                }
            }
        }

        return sb.toString()
    }

    fun computeFingerprint(
        packageName: String,
        activityName: String,
        elements: List<RawElementSnapshot>
    ): ScreenFingerprint {
        val keys = elements.map { el ->
            val labelPart = if (el.isPassword) "PWD" else el.displayLabel
            "${el.className}|${el.resourceId}|$labelPart|${el.left},${el.top},${el.right},${el.bottom}"
        }.sorted()
        return ScreenFingerprint(
            packageName = packageName,
            activityName = activityName,
            sortedElementKeys = keys
        )
    }

    fun validateDeepLink(deepLink: String): Boolean {
        if (deepLink.isBlank()) return false
        for (ch in deepLink) {
            if (ch.code <= 0x1F || ch.code == 0x7F || ch.isWhitespace()) {
                return false
            }
        }
        val uri = try {
            URI(deepLink)
        } catch (_: URISyntaxException) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme !in ALLOWED_DEEP_LINK_SCHEMES) return false

        if (scheme == "http" || scheme == "https") {
            if (uri.host.isNullOrBlank()) return false
            if (uri.rawUserInfo != null) return false
        }
        return true
    }

    private fun sanitizeInline(value: String): String {
        return value
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
            .trim()
    }
}
