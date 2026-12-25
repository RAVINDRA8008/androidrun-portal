package com.mobilerun.portal.aagna.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoiceDspAndStaggerTest {

    @Before
    fun setUp() {
        WsOpenStagger.resetForTest()
    }

    @Test
    fun wsOpenStagger_enforcesMinGapAndResetsCleanly() {
        assertEquals(300L, WsOpenStagger.MIN_GAP_MS)

        var clock = 1000L
        val sleeps = mutableListOf<Long>()

        WsOpenStagger.acquireSlot(
            minGapMs = WsOpenStagger.MIN_GAP_MS,
            nowMs = { clock },
            sleeper = { ms ->
                sleeps.add(ms)
                clock += ms
            },
        )

        clock = 1100L
        WsOpenStagger.acquireSlot(
            minGapMs = WsOpenStagger.MIN_GAP_MS,
            nowMs = { clock },
            sleeper = { ms ->
                sleeps.add(ms)
                clock += ms
            },
        )

        // Second slot completed at 1300L; 400ms later is 1700L.
        clock = 1700L
        WsOpenStagger.acquireSlot(
            minGapMs = WsOpenStagger.MIN_GAP_MS,
            nowMs = { clock },
            sleeper = { ms ->
                sleeps.add(ms)
                clock += ms
            },
        )

        assertEquals(listOf(200L), sleeps)

        // Verify resetForTest clears previous slot timestamp.
        WsOpenStagger.resetForTest()
        val afterResetSleeps = mutableListOf<Long>()
        clock = 1750L
        WsOpenStagger.acquireSlot(
            minGapMs = WsOpenStagger.MIN_GAP_MS,
            nowMs = { clock },
            sleeper = { ms -> afterResetSleeps.add(ms) },
        )
        assertEquals(emptyList<Long>(), afterResetSleeps)
    }

    @Test
    fun pcm16CarryDecoder_reconstructsSplitOddChunksAndResetsCarry() {
        val original = shortArrayOf(1000, -2500, 12345, -32000)
        val fullBytes = VoiceDsp.shortsToLittleEndianBytes(original)
        assertEquals(8, fullBytes.size)

        val singleDecoder = VoiceDsp.Pcm16CarryDecoder()
        val singleResult = singleDecoder.decode(fullBytes)
        assertArrayEquals(original, singleResult)

        val chunkDecoder = VoiceDsp.Pcm16CarryDecoder()
        val part1 = chunkDecoder.decode(fullBytes.copyOfRange(0, 3))
        val part2 = chunkDecoder.decode(fullBytes.copyOfRange(3, 4))
        val part3 = chunkDecoder.decode(fullBytes.copyOfRange(4, 8))
        val combined = part1 + part2 + part3
        assertArrayEquals(original, combined)

        // Verify reset() drops leftover odd carry byte.
        chunkDecoder.decode(byteArrayOf(0x34))
        chunkDecoder.reset()
        val afterReset = chunkDecoder.decode(byteArrayOf(0x12, 0x00))
        assertArrayEquals(shortArrayOf(0x0012), afterReset)
    }

    @Test
    fun applyFadeIn_rampsFromZeroAndLeavesInteriorUnchanged() {
        val empty = VoiceDsp.applyFadeIn(shortArrayOf(), VoiceDsp.SAMPLE_RATE_TTS, VoiceDsp.FADE_MS)
        assertEquals(0, empty.size)

        val fadeSamples = VoiceDsp.SAMPLE_RATE_TTS * VoiceDsp.FADE_MS / 1000
        val input = ShortArray(fadeSamples + 50) { 10000 }
        val output = VoiceDsp.applyFadeIn(input, VoiceDsp.SAMPLE_RATE_TTS, VoiceDsp.FADE_MS)

        assertEquals(0, output[0].toInt())
        for (i in 1 until fadeSamples) {
            assertTrue(
                "Expected monotonic increase at $i: ${output[i - 1]} -> ${output[i]}",
                output[i] >= output[i - 1],
            )
        }
        assertTrue(output[fadeSamples - 1] > output[0])
        for (i in fadeSamples until input.size) {
            assertEquals(10000, output[i].toInt())
        }
    }

    @Test
    fun applyFadeOut_leavesInteriorUnchangedAndRampsToZero() {
        val empty = VoiceDsp.applyFadeOut(shortArrayOf(), VoiceDsp.SAMPLE_RATE_TTS, VoiceDsp.FADE_MS)
        assertEquals(0, empty.size)

        val fadeSamples = VoiceDsp.SAMPLE_RATE_TTS * VoiceDsp.FADE_MS / 1000
        val input = ShortArray(fadeSamples + 50) { 10000 }
        val output = VoiceDsp.applyFadeOut(input, VoiceDsp.SAMPLE_RATE_TTS, VoiceDsp.FADE_MS)

        for (i in 0 until 50) {
            assertEquals(10000, output[i].toInt())
        }
        for (i in 51 until output.size) {
            assertTrue(
                "Expected monotonic decrease at $i: ${output[i - 1]} -> ${output[i]}",
                output[i] <= output[i - 1],
            )
        }
        assertEquals(0, output.last().toInt())
    }

    @Test
    fun softLimiter_isLinearInsideThresholdAndClampsExtremes() {
        assertEquals(0.75f, VoiceDsp.SOFT_LIMIT_THRESHOLD, 1e-6f)

        // Linear region [-0.75, 0.75]
        assertEquals(0.0f, VoiceDsp.softLimitSample(0.0f), 1e-5f)
        assertEquals(0.5f, VoiceDsp.softLimitSample(0.5f), 1e-5f)
        assertEquals(-0.5f, VoiceDsp.softLimitSample(-0.5f), 1e-5f)
        assertEquals(0.75f, VoiceDsp.softLimitSample(0.75f), 1e-5f)
        assertEquals(-0.75f, VoiceDsp.softLimitSample(-0.75f), 1e-5f)

        // Smooth compression above threshold
        val high = VoiceDsp.softLimitSample(1.2f)
        assertTrue(high > 0.75f && high < 1.0f)

        val negHigh = VoiceDsp.softLimitSample(-1.2f)
        assertTrue(negHigh < -0.75f && negHigh > -1.0f)

        // Strictly bounded even for extreme inputs
        val extremePos = VoiceDsp.softLimitSample(5.0f)
        val extremeNeg = VoiceDsp.softLimitSample(-5.0f)
        assertTrue(extremePos in 0.75f..1.0f)
        assertTrue(extremeNeg in -1.0f..-0.75f)

        val limited = VoiceDsp.applySoftLimiter(shortArrayOf(-32768, 0, 16384, 32767))
        assertEquals(4, limited.size)
        assertEquals(0, limited[1].toInt())
        assertEquals(16384, limited[2].toInt())
        assertTrue(limited[0] < -24000 && limited[0] >= Short.MIN_VALUE)
        assertTrue(limited[3] > 24000 && limited[3] <= Short.MAX_VALUE)
    }

    @Test
    fun countWords_handlesEmptyWhitespaceAndIndicTokens() {
        assertEquals(0, VoiceDsp.countWords(""))
        assertEquals(0, VoiceDsp.countWords("   \t\n  "))
        assertEquals(1, VoiceDsp.countWords("hello"))
        assertEquals(2, VoiceDsp.countWords("stop now"))
        assertEquals(2, VoiceDsp.countWords("  stop   now  "))
        assertEquals(2, VoiceDsp.countWords("ఆపు ఇప్పుడు"))
        assertEquals(2, VoiceDsp.countWords("अभी रुको"))
    }

    @Test
    fun shouldRetryWsClose_blocksFatalAndNormalAllowsTransient() {
        // Direct fatal codes
        assertFalse(VoiceDsp.shouldRetryWsClose(401))
        assertFalse(VoiceDsp.shouldRetryWsClose(402))
        assertFalse(VoiceDsp.shouldRetryWsClose(403))

        // Fatal errorStatusCode with closeCode = 1003
        assertFalse(VoiceDsp.shouldRetryWsClose(closeCode = 1003, errorStatusCode = 401))
        assertFalse(VoiceDsp.shouldRetryWsClose(closeCode = 1003, errorStatusCode = 402))
        assertFalse(VoiceDsp.shouldRetryWsClose(closeCode = 1003, errorStatusCode = 403))

        // Fatal errorCode strings
        assertFalse(VoiceDsp.shouldRetryWsClose(closeCode = 1003, errorCode = "invalid_api_key"))
        assertFalse(VoiceDsp.shouldRetryWsClose(closeCode = 1003, errorCode = "quota_exceeded"))

        // Normal close
        assertFalse(VoiceDsp.shouldRetryWsClose(1000))

        // Transient errors
        assertTrue(VoiceDsp.shouldRetryWsClose(1003))
        assertTrue(VoiceDsp.shouldRetryWsClose(1011))
        assertTrue(VoiceDsp.shouldRetryWsClose(429))
        assertTrue(VoiceDsp.shouldRetryWsClose(503))
    }
}
