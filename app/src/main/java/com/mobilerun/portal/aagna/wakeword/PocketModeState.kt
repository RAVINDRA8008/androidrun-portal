package com.mobilerun.portal.aagna.wakeword

const val LIGHT_DARK_THRESHOLD_LUX = 10f
const val HYSTERESIS_MS = 500L
const val AUDIO_MODE_IN_CALL = 2
const val AUDIO_MODE_IN_COMMUNICATION = 3

data class PocketInputs(
    val isTelephonyCallActive: Boolean,
    val audioMode: Int,
    val hasProximitySensor: Boolean,
    val isProximityNear: Boolean,
    val isScreenInteractive: Boolean,
    val lightLux: Float?,
    val nowMs: Long
)

class PocketModeEvaluator {

    private var darkSinceMs: Long? = null

    fun shouldSuppressWakeWord(inputs: PocketInputs): Boolean {
        if (inputs.isTelephonyCallActive) {
            return true
        }
        if (inputs.audioMode == AUDIO_MODE_IN_CALL || inputs.audioMode == AUDIO_MODE_IN_COMMUNICATION) {
            return true
        }
        if (!inputs.hasProximitySensor) {
            darkSinceMs = null
            return false
        }
        if (!inputs.isProximityNear) {
            darkSinceMs = null
            return false
        }
        if (!inputs.isScreenInteractive) {
            return true
        }
        val lux = inputs.lightLux
        if (lux != null && lux < LIGHT_DARK_THRESHOLD_LUX) {
            val started = darkSinceMs ?: inputs.nowMs.also { darkSinceMs = it }
            return (inputs.nowMs - started) >= HYSTERESIS_MS
        }
        darkSinceMs = null
        return false
    }

    fun reset() {
        darkSinceMs = null
    }
}
