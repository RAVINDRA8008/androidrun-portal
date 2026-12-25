package com.mobilerun.portal.aagna.wakeword

import java.util.Locale

object WakeWordMatcher {

    private val INDIC_PHRASES = listOf(
        "హే ఆజ్ఞ",
        "हे आज्ञा",
        "ఆజ్ఞ",
        "आज्ञा"
    )

    private val LATIN_TARGETS = listOf(
        "aagna",
        "aagnya",
        "agna"
    )

    private val LATIN_PREFIXES = setOf("hey", "ok", "okay", "hi")

    private val TOKEN_REGEX = Regex("[\\p{L}\\p{M}\\p{N}']+")

    fun isWakeWordMatch(transcript: String): Boolean {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return false

        if (INDIC_PHRASES.any { trimmed.contains(it) }) {
            return true
        }

        val matches = TOKEN_REGEX.findAll(trimmed).toList()
        for (match in matches) {
            val token = match.value.lowercase(Locale.ROOT)
            if (isLatinWakeToken(token)) {
                return true
            }
        }
        return false
    }

    fun stripWakeWord(transcript: String): String {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return ""

        // Check Indic phrases first (longest phrases are ordered first).
        for (phrase in INDIC_PHRASES) {
            val idx = trimmed.indexOf(phrase)
            if (idx >= 0) {
                val after = trimmed.substring(idx + phrase.length)
                return cleanLeadingSeparators(after)
            }
        }

        // Check Latin tokens (with optional preceding prefix like "hey"/"ok").
        val matches = TOKEN_REGEX.findAll(trimmed).toList()
        for (i in matches.indices) {
            val token = matches[i].value.lowercase(Locale.ROOT)
            if (isLatinWakeToken(token)) {
                val after = trimmed.substring(matches[i].range.last + 1)
                return cleanLeadingSeparators(after)
            }
        }

        // Verify prefix usage didn't interfere (already handled by scanning all tokens above).
        if (matches.size >= 2) {
            val first = matches[0].value.lowercase(Locale.ROOT)
            val second = matches[1].value.lowercase(Locale.ROOT)
            if (first in LATIN_PREFIXES && isLatinWakeToken(second)) {
                val after = trimmed.substring(matches[1].range.last + 1)
                return cleanLeadingSeparators(after)
            }
        }

        return trimmed
    }

    private fun isLatinWakeToken(token: String): Boolean {
        if (token.length < 3) return false
        for (target in LATIN_TARGETS) {
            if (target.length >= 4 && levenshteinDistance(token, target) <= 1) {
                return true
            }
        }
        return false
    }

    private fun cleanLeadingSeparators(text: String): String {
        return text.trimStart { ch ->
            ch.isWhitespace() || ch == ',' || ch == ':' || ch == ';' || ch == '-' || ch == '.' || ch == '!' || ch == '?'
        }.trim()
    }

    internal fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
