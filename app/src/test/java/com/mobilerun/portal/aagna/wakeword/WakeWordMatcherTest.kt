package com.mobilerun.portal.aagna.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {

    @Test
    fun isWakeWordMatch_matchesExactEnglishTeluguAndHindiPhrases() {
        val exactPhrases = listOf(
            "Hey Aagna",
            "Aagna",
            "Ok Agna",
            "Hey Agna",
            "Ok Aagna",
            "Aagnya",
            "ఆజ్ఞ",
            "హే ఆజ్ఞ",
            "आज्ञा",
            "हे आज्ञा",
        )
        for (phrase in exactPhrases) {
            assertTrue("Expected wake word match for: '$phrase'", WakeWordMatcher.isWakeWordMatch(phrase))
        }
    }

    @Test
    fun isWakeWordMatch_matchesFuzzyPhoneticVariants() {
        assertTrue(WakeWordMatcher.isWakeWordMatch("hey aagnh"))
        assertTrue(WakeWordMatcher.isWakeWordMatch("ok agnaa"))
    }

    @Test
    fun isWakeWordMatch_rejectsNonWakePhrases() {
        assertFalse(WakeWordMatcher.isWakeWordMatch("hello world"))
        assertFalse(WakeWordMatcher.isWakeWordMatch("open settings"))
        assertFalse(WakeWordMatcher.isWakeWordMatch(""))
        assertFalse(WakeWordMatcher.isWakeWordMatch("   "))
    }

    @Test
    fun stripWakeWord_removesLeadingWakeWordPhrase() {
        assertEquals("open WhatsApp", WakeWordMatcher.stripWakeWord("Hey Aagna open WhatsApp"))
    }
}
