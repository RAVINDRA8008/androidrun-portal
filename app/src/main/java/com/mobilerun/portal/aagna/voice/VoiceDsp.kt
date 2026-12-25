package com.mobilerun.portal.aagna.voice

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tanh

object VoiceDsp {

    const val SAMPLE_RATE_TTS = 24000
    const val SAMPLE_RATE_STT = 16000
    const val STT_CHUNK_BYTES = 3200
    const val FADE_MS = 10
    const val SOFT_LIMIT_THRESHOLD = 0.75f
    const val BARGE_IN_MIN_WORDS = 2

    private val FATAL_HTTP_CODES = setOf(401, 402, 403)
    private val RETRYABLE_WS_CODES = setOf(1003, 1006, 1011, 1012, 1013)
    private val RETRYABLE_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)
    private val FATAL_ERROR_SUBSTRINGS = listOf(
        "unauthorized",
        "invalid_api_key",
        "invalid_key",
        "quota",
        "insufficient",
        "forbidden",
        "401",
        "402",
        "403"
    )
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun softLimitSample(sample: Float): Float {
        if (abs(sample) <= SOFT_LIMIT_THRESHOLD) {
            return sample
        }
        val sign = if (sample < 0f) -1f else 1f
        val headroom = 1f - SOFT_LIMIT_THRESHOLD
        val excess = (abs(sample) - SOFT_LIMIT_THRESHOLD) / headroom
        val limited = sign * (SOFT_LIMIT_THRESHOLD + headroom * tanh(excess.toDouble()).toFloat())
        return limited.coerceIn(-1f, 1f)
    }

    fun applySoftLimiter(samples: ShortArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val normalized = samples[i].toFloat() / 32768f
            val limited = softLimitSample(normalized)
            val scaled = (limited * 32767f).roundToInt()
            out[i] = scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    fun applyFadeIn(
        samples: ShortArray,
        sampleRate: Int = SAMPLE_RATE_TTS,
        fadeMs: Int = FADE_MS
    ): ShortArray {
        if (samples.isEmpty()) return ShortArray(0)
        val out = samples.copyOf()
        val fadeFrames = (sampleRate * fadeMs / 1000).coerceIn(1, out.size)
        val denom = (fadeFrames - 1).toDouble()
        for (i in 0 until fadeFrames) {
            val gain = if (fadeFrames == 1) 0.0 else i.toDouble() / denom
            val value = (out[i] * gain).roundToInt()
            out[i] = value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    fun applyFadeOut(
        samples: ShortArray,
        sampleRate: Int = SAMPLE_RATE_TTS,
        fadeMs: Int = FADE_MS
    ): ShortArray {
        if (samples.isEmpty()) return ShortArray(0)
        val out = samples.copyOf()
        val fadeFrames = (sampleRate * fadeMs / 1000).coerceIn(1, out.size)
        val start = out.size - fadeFrames
        val denom = (fadeFrames - 1).toDouble()
        for (i in start until out.size) {
            val remaining = (out.size - 1 - i).toDouble()
            val gain = if (fadeFrames == 1) 0.0 else remaining / denom
            val value = (out[i] * gain).roundToInt()
            out[i] = value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    class Pcm16CarryDecoder {
        private var hasCarry = false
        private var carryByte: Byte = 0

        fun decode(chunk: ByteArray): ShortArray {
            if (chunk.isEmpty()) return ShortArray(0)
            val total = chunk.size + if (hasCarry) 1 else 0
            val sampleCount = total / 2
            val out = ShortArray(sampleCount)

            var readPos = 0
            var sampleIdx = 0

            if (hasCarry && chunk.isNotEmpty()) {
                val lo = carryByte.toInt() and 0xFF
                val hi = chunk[0].toInt()
                out[sampleIdx++] = ((hi shl 8) or lo).toShort()
                readPos = 1
                hasCarry = false
            }

            while (sampleIdx < sampleCount) {
                val lo = chunk[readPos].toInt() and 0xFF
                val hi = chunk[readPos + 1].toInt()
                out[sampleIdx++] = ((hi shl 8) or lo).toShort()
                readPos += 2
            }

            if (readPos < chunk.size) {
                hasCarry = true
                carryByte = chunk[readPos]
            } else {
                hasCarry = false
            }

            return out
        }

        fun reset() {
            hasCarry = false
            carryByte = 0
        }
    }

    fun shortsToLittleEndianBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var j = 0
        for (s in samples) {
            val v = s.toInt()
            out[j++] = (v and 0xFF).toByte()
            out[j++] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun countWords(text: String): Int {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0
        return trimmed.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
    }

    fun shouldRetryWsClose(
        closeCode: Int,
        errorStatusCode: Int? = null,
        errorCode: String? = null
    ): Boolean {
        if (errorStatusCode != null && errorStatusCode in FATAL_HTTP_CODES) return false
        if (closeCode in FATAL_HTTP_CODES) return false
        val normalizedError = errorCode?.lowercase(Locale.ROOT)
        if (normalizedError != null && FATAL_ERROR_SUBSTRINGS.any { normalizedError.contains(it) }) {
            return false
        }
        if (closeCode == 1000) return false
        return closeCode in RETRYABLE_WS_CODES ||
            closeCode in RETRYABLE_HTTP_CODES ||
            (errorStatusCode != null && errorStatusCode in RETRYABLE_HTTP_CODES)
    }
}
