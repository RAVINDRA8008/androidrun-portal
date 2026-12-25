package com.mobilerun.portal.aagna.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketModeGuardTest {

    private fun inputs(
        isTelephonyCallActive: Boolean = false,
        audioMode: Int = 0,
        hasProximitySensor: Boolean = true,
        isProximityNear: Boolean = false,
        isScreenInteractive: Boolean = true,
        lightLux: Float = 100f,
        nowMs: Long = 0L,
    ): PocketInputs = PocketInputs(
        isTelephonyCallActive = isTelephonyCallActive,
        audioMode = audioMode,
        hasProximitySensor = hasProximitySensor,
        isProximityNear = isProximityNear,
        isScreenInteractive = isScreenInteractive,
        lightLux = lightLux,
        nowMs = nowMs,
    )

    @Test
    fun constants_matchLockedValues() {
        assertEquals(10f, LIGHT_DARK_THRESHOLD_LUX, 1e-6f)
        assertEquals(500L, HYSTERESIS_MS)
        assertEquals(2, AUDIO_MODE_IN_CALL)
        assertEquals(3, AUDIO_MODE_IN_COMMUNICATION)
    }

    @Test
    fun callAndVoipModes_suppressWakeWordImmediately() {
        val evaluator = PocketModeEvaluator()

        assertTrue(evaluator.shouldSuppressWakeWord(inputs(isTelephonyCallActive = true)))
        assertTrue(evaluator.shouldSuppressWakeWord(inputs(audioMode = AUDIO_MODE_IN_CALL)))
        assertTrue(evaluator.shouldSuppressWakeWord(inputs(audioMode = AUDIO_MODE_IN_COMMUNICATION)))
    }

    @Test
    fun proximityNearAndScreenOff_suppressesImmediately() {
        val evaluator = PocketModeEvaluator()
        assertTrue(
            evaluator.shouldSuppressWakeWord(
                inputs(
                    hasProximitySensor = true,
                    isProximityNear = true,
                    isScreenInteractive = false,
                    lightLux = 50f,
                    nowMs = 0L,
                ),
            ),
        )
    }

    @Test
    fun proximityNearScreenOnAndDarkLight_applies500msHysteresisAndResetsOnBrightLight() {
        val evaluator = PocketModeEvaluator()

        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 0L),
            ),
        )
        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 499L),
            ),
        )
        assertTrue(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 500L),
            ),
        )

        // Light rising to 25f clears suppression and resets hysteresis timer.
        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 25f, nowMs = 600L),
            ),
        )
        // Going dark again must restart the 500ms window from 700ms.
        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 700L),
            ),
        )
        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 1199L),
            ),
        )
        assertTrue(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = true, lightLux = 5f, nowMs = 1200L),
            ),
        )
    }

    @Test
    fun proximityFar_clearsSuppression() {
        val evaluator = PocketModeEvaluator()

        assertTrue(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = true, isScreenInteractive = false, lightLux = 2f, nowMs = 0L),
            ),
        )
        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(isProximityNear = false, isScreenInteractive = false, lightLux = 2f, nowMs = 100L),
            ),
        )
    }

    @Test
    fun missingProximitySensor_failsOpenEvenWhenDarkAndScreenOff() {
        val evaluator = PocketModeEvaluator()

        assertFalse(
            evaluator.shouldSuppressWakeWord(
                inputs(
                    hasProximitySensor = false,
                    isProximityNear = true,
                    isScreenInteractive = false,
                    lightLux = 0f,
                    nowMs = 1000L,
                ),
            ),
        )
    }
}
