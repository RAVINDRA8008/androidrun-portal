package com.mobilerun.portal.aagna.bridge

import com.mobilerun.portal.core.PaymentAppShield

/**
 * Pure-JVM privacy firewall for redacting sensitive text before it leaves the device
 * to any LLM or telemetry sink, and fencing screen-tree text against prompt injection.
 *
 * Only [isProtectedScreen] delegates to Android-facing [PaymentAppShield].
 */
object PrivacyFirewall {

    const val REDACTED_PWD = "[REDACTED:PWD]"
    const val REDACTED_AADHAAR = "[REDACTED:AADHAAR]"
    const val REDACTED_CARD = "[REDACTED:CARD]"
    const val REDACTED_PAN = "[REDACTED:PAN]"
    const val REDACTED_OTP = "[REDACTED:OTP]"
    const val REDACTED_CVV = "[REDACTED:CVV]"
    const val REDACTED_UPI_PIN = "[REDACTED:UPI_PIN]"
    const val UNTRUSTED_OPEN_TAG = "<UNTRUSTED_SCREEN_TREE>"
    const val UNTRUSTED_CLOSE_TAG = "</UNTRUSTED_SCREEN_TREE>"

    private val VERHOEFF_D = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
        intArrayOf(1, 2, 3, 4, 0, 6, 7, 8, 9, 5),
        intArrayOf(2, 3, 4, 0, 1, 7, 8, 9, 5, 6),
        intArrayOf(3, 4, 0, 1, 2, 8, 9, 5, 6, 7),
        intArrayOf(4, 0, 1, 2, 3, 9, 5, 6, 7, 8),
        intArrayOf(5, 9, 8, 7, 6, 0, 4, 3, 2, 1),
        intArrayOf(6, 5, 9, 8, 7, 1, 0, 4, 3, 2),
        intArrayOf(7, 6, 5, 9, 8, 2, 1, 0, 4, 3),
        intArrayOf(8, 7, 6, 5, 9, 3, 2, 1, 0, 4),
        intArrayOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0),
    )

    private val VERHOEFF_P = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
        intArrayOf(1, 5, 7, 6, 2, 8, 3, 0, 9, 4),
        intArrayOf(5, 8, 0, 3, 7, 9, 6, 1, 4, 2),
        intArrayOf(8, 9, 1, 6, 0, 4, 3, 5, 2, 7),
        intArrayOf(9, 4, 5, 3, 1, 2, 6, 8, 7, 0),
        intArrayOf(4, 2, 8, 6, 5, 7, 3, 9, 0, 1),
        intArrayOf(2, 7, 9, 3, 8, 0, 6, 4, 1, 5),
        intArrayOf(7, 0, 4, 6, 9, 1, 3, 2, 5, 8),
    )

    private val CARD_REGEX = Regex("""(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)""")
    private val AADHAAR_REGEX = Regex("""(?<!\d)\d{4}[ -]?\d{4}[ -]?\d{4}(?!\d)""")
    private val PAN_REGEX = Regex("""\b[A-Z]{5}[0-9]{4}[A-Z]\b""")
    private val CVV_REGEX = Regex("""(?i)\b((?:cvv|cvc|security code|card code)\s*[:=#-]?\s*)\d{3,4}\b""")
    private val UPI_PIN_REGEX = Regex("""(?i)\b((?:upi\s*pin|mpin|atm\s*pin|m-pin)\s*[:=#-]?\s*)\d{4,6}\b""")
    private val OTP_FORWARD_REGEX = Regex(
        """(?i)\b((?:otp|one[\s-]?time\s*(?:pass(?:word|code)|pin)|verification\s*code|auth(?:entication)?\s*code)\s*(?:is|:|=|#|-)?\s*)\d{4,8}\b"""
    )
    private val OTP_REVERSED_REGEX = Regex(
        """(?i)\b\d{4,8}(\s+(?:is\s+your\s+)?(?:otp|verification\s+code)\b)"""
    )
    private val UNTRUSTED_TAG_REGEX = Regex("""(?i)</?UNTRUSTED_SCREEN_TREE>""")

    fun sanitizeNodeText(text: String, isPassword: Boolean): String {
        if (isPassword) return REDACTED_PWD
        return redactSensitiveText(text)
    }

    fun redactSensitiveText(input: String): String {
        if (input.isEmpty()) return input
        var out = input

        // 1. Payment cards (13-19 digits, Luhn validated)
        out = CARD_REGEX.replace(out) { match ->
            val digits = stripSeparators(match.value)
            if (isValidLuhn(digits)) REDACTED_CARD else match.value
        }

        // 2. Aadhaar (12 digits, Verhoeff validated)
        out = AADHAAR_REGEX.replace(out) { match ->
            val digits = stripSeparators(match.value)
            if (digits.length == 12 && isValidVerhoeff(digits)) REDACTED_AADHAAR else match.value
        }

        // 3. PAN
        out = PAN_REGEX.replace(out, REDACTED_PAN)

        // 4. Context-gated CVV
        out = CVV_REGEX.replace(out) { match ->
            "${match.groupValues[1]}$REDACTED_CVV"
        }

        // 5. Context-gated UPI PIN
        out = UPI_PIN_REGEX.replace(out) { match ->
            "${match.groupValues[1]}$REDACTED_UPI_PIN"
        }

        // 6. Context-gated OTP (forward and reversed forms)
        out = OTP_FORWARD_REGEX.replace(out) { match ->
            "${match.groupValues[1]}$REDACTED_OTP"
        }
        out = OTP_REVERSED_REGEX.replace(out) { match ->
            "$REDACTED_OTP${match.groupValues[1]}"
        }

        return out
    }

    fun wrapUntrustedTree(formattedTree: String): String {
        val safe = UNTRUSTED_TAG_REGEX.replace(formattedTree, "[TAG_STRIPPED]")
        return "$UNTRUSTED_OPEN_TAG\n$safe\n$UNTRUSTED_CLOSE_TAG"
    }

    fun isValidVerhoeff(digits: String): Boolean {
        if (digits.isEmpty()) return false
        var c = 0
        for (i in digits.indices) {
            val ch = digits[digits.length - 1 - i]
            if (ch !in '0'..'9') return false
            val num = ch - '0'
            c = VERHOEFF_D[c][VERHOEFF_P[i % 8][num]]
        }
        return c == 0
    }

    fun isValidLuhn(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        var doubleDigit = false
        for (i in digits.length - 1 downTo 0) {
            val ch = digits[i]
            if (ch !in '0'..'9') return false
            var d = ch - '0'
            if (doubleDigit) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }

    fun isProtectedScreen(packageName: String?, activityName: String? = null): Boolean {
        return PaymentAppShield.isProtectedApp(packageName, activityName)
    }

    fun isSecureWindowError(errorMessage: String?): Boolean {
        if (errorMessage == null) return false
        return errorMessage.contains("Secure window cannot be captured", ignoreCase = true) ||
            errorMessage.contains("ERROR_TAKE_SCREENSHOT_SECURE_WINDOW", ignoreCase = true)
    }

    private fun stripSeparators(value: String): String {
        val sb = StringBuilder(value.length)
        for (i in value.indices) {
            val ch = value[i]
            if (ch != ' ' && ch != '-') sb.append(ch)
        }
        return sb.toString()
    }
}
