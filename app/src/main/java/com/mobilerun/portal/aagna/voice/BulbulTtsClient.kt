package com.mobilerun.portal.aagna.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Streaming WebSocket TTS client for Sarvam AI (defaults to `bulbul:v4-flash`,
 * with optional user-configured model override for Sarvam's latest TTS model).
 *
 * Uses epoch-guarded playback, odd-byte PCM16 carry decoding, soft limiting,
 * and 10ms fade-in/fade-out tails for click-free barge-in cancellation.
 */
class BulbulTtsClient(
    private val apiKeyProvider: () -> String,
    private val customModelProvider: () -> String? = { null },
    private val client: OkHttpClient = defaultHttpClient()
) {

    companion object {
        const val DEFAULT_MODEL = "bulbul:v4-flash"
        const val DEFAULT_SPEAKER = "aparna_en_companion"
        const val DEFAULT_LANGUAGE = "en-IN"
        const val SAMPLE_RATE = VoiceDsp.SAMPLE_RATE_TTS
        const val PING_INTERVAL_SEC = 20L
        val VERIFIED_SPEAKERS = listOf(
            "aparna_en_companion",
            "ishita_enhi_companion",
            "shubh_enhi_companion",
            "kavitha_te_conversation"
        )

        private const val FADE_SAMPLES = SAMPLE_RATE / 100 // 10ms at 24kHz = 240 samples
        private const val MAX_WS_RETRIES = 1
        private const val WS_NORMAL_CLOSE = 1000

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val activeEpoch = AtomicLong(0L)
    private val speaking = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private val audioLock = Any()
    private var audioTrack: AudioTrack? = null
    private val carryDecoder = VoiceDsp.Pcm16CarryDecoder()
    private var firstChunkPending = true
    private var lastSample: Short = 0

    @Volatile
    private var activeWs: WebSocket? = null

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aagna-tts-keepalive").apply { isDaemon = true }
    }
    private val wsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aagna-tts-worker").apply { isDaemon = true }
    }
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aagna-tts-playback").apply { isDaemon = true }
    }

    private val pingLock = Any()
    private var pingEpoch: Long = -1L
    private var pingFuture: ScheduledFuture<*>? = null

    fun isSpeaking(): Boolean = speaking.get()

    fun speak(
        text: String,
        turnEpoch: Long,
        speaker: String = DEFAULT_SPEAKER,
        languageCode: String = DEFAULT_LANGUAGE,
        onComplete: (() -> Unit)? = null
    ) {
        if (released.get()) {
            onComplete?.invoke()
            return
        }
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            onComplete?.invoke()
            return
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            onComplete?.invoke()
            return
        }

        // Reject stale utterances whose epoch is older than the latest active/cancelled epoch.
        val currentEpoch = activeEpoch.get()
        if (turnEpoch < currentEpoch) {
            onComplete?.invoke()
            return
        }
        val utteranceEpoch = maxOf(turnEpoch, currentEpoch + 1L)
        activeEpoch.set(utteranceEpoch)
        closeActiveSocketOnly()

        synchronized(audioLock) {
            carryDecoder.reset()
            firstChunkPending = true
            lastSample = 0
            prepareAudioTrackLocked()
        }
        speaking.set(true)

        wsExecutor.execute {
            openAndStream(
                text = cleanText,
                utteranceEpoch = utteranceEpoch,
                apiKey = apiKey,
                speaker = speaker,
                languageCode = languageCode,
                attempt = 0,
                onComplete = onComplete
            )
        }
    }

    private fun openAndStream(
        text: String,
        utteranceEpoch: Long,
        apiKey: String,
        speaker: String,
        languageCode: String,
        attempt: Int,
        onComplete: (() -> Unit)?
    ) {
        if (released.get() || activeEpoch.get() != utteranceEpoch) {
            return
        }

        val model = customModelProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MODEL
        val encodedModel = URLEncoder.encode(model, "UTF-8")
        val url = "wss://api.sarvam.ai/text-to-speech/ws?model=$encodedModel&send_completion_event=true"

        val request = Request.Builder()
            .url(url)
            .header("Api-Subscription-Key", apiKey)
            .build()

        val completedOnce = AtomicBoolean(false)
        fun finishUtterance(emitFadeTail: Boolean) {
            if (!completedOnce.compareAndSet(false, true)) return
            cancelPing(utteranceEpoch)
            if (activeEpoch.get() == utteranceEpoch) {
                if (emitFadeTail) {
                    writeFadeOutTail(utteranceEpoch)
                }
                speaking.set(false)
                onComplete?.invoke()
            }
        }

        // Stagger WebSocket opens to avoid concurrent handshake bursts.
        WsOpenStagger.acquireSlot()
        if (released.get() || activeEpoch.get() != utteranceEpoch) {
            return
        }

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeEpoch.get() != utteranceEpoch || released.get()) {
                    runCatching { webSocket.close(WS_NORMAL_CLOSE, "stale") }
                    return
                }
                val configJson = JSONObject().put("type", "config").put(
                    "data",
                    JSONObject()
                        .put("target_language_code", languageCode)
                        .put("speaker", speaker)
                        .put("speech_sample_rate", SAMPLE_RATE)
                        .put("output_audio_codec", "linear16")
                        .put("min_buffer_size", 30)
                        .put("enable_preprocessing", true)
                        .put("pace", 0.95)
                        .put("loudness", 0.95)
                )
                webSocket.send(configJson.toString())

                val textJson = JSONObject().put("type", "text").put(
                    "data",
                    JSONObject().put("text", text)
                )
                webSocket.send(textJson.toString())
                webSocket.send("""{"type":"flush"}""")
                android.util.Log.i("AagnaTts", "TTS started model=$model speaker=$speaker len=${text.length}")

                startPing(webSocket, utteranceEpoch)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (activeEpoch.get() != utteranceEpoch || released.get()) return
                handleAudioBytes(bytes.toByteArray(), utteranceEpoch)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeEpoch.get() != utteranceEpoch || released.get()) return
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                val type = obj.optString("type", "")
                val event = obj.optString("event", "")

                if (type == "audio") {
                    val b64 = obj.optJSONObject("data")?.optString("audio", "")
                        ?.ifEmpty { obj.optString("audio", "") }
                        .orEmpty()
                    if (b64.isNotEmpty()) {
                        val raw = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                        if (raw != null && raw.isNotEmpty()) {
                            handleAudioBytes(raw, utteranceEpoch)
                        }
                    }
                    return
                }

                if (type == "error" || event == "error") {
                    android.util.Log.e("AagnaTts", "TTS server error: ${obj.toString().take(240)}")
                    cancelPing(utteranceEpoch)
                    finishUtterance(emitFadeTail = false)
                    runCatching { webSocket.close(WS_NORMAL_CLOSE, "server_error") }
                    return
                }

                if (isCompletionEvent(type) || isCompletionEvent(event)) {
                    finishUtterance(emitFadeTail = true)
                    runCatching { webSocket.close(WS_NORMAL_CLOSE, "done") }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(code, reason) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cancelPing(utteranceEpoch)
                if (completedOnce.get()) return
                if (activeEpoch.get() == utteranceEpoch && !released.get() &&
                    attempt < MAX_WS_RETRIES && VoiceDsp.shouldRetryWsClose(code, null)
                ) {
                    wsExecutor.execute {
                        openAndStream(text, utteranceEpoch, apiKey, speaker, languageCode, attempt + 1, onComplete)
                    }
                } else {
                    finishUtterance(emitFadeTail = true)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                cancelPing(utteranceEpoch)
                if (completedOnce.get()) return
                val httpCode = response?.code
                if (activeEpoch.get() == utteranceEpoch && !released.get() &&
                    attempt < MAX_WS_RETRIES && VoiceDsp.shouldRetryWsClose(1006, httpCode)
                ) {
                    wsExecutor.execute {
                        openAndStream(text, utteranceEpoch, apiKey, speaker, languageCode, attempt + 1, onComplete)
                    }
                } else {
                    finishUtterance(emitFadeTail = false)
                }
            }
        })
        activeWs = ws
    }

    private fun handleAudioBytes(raw: ByteArray, utteranceEpoch: Long) {
        if (activeEpoch.get() != utteranceEpoch || released.get()) return
        val samples: ShortArray
        val applyFadeInNow: Boolean
        synchronized(audioLock) {
            if (activeEpoch.get() != utteranceEpoch || released.get()) return
            samples = carryDecoder.decode(raw)
            if (samples.isEmpty()) return
            applyFadeInNow = firstChunkPending
            firstChunkPending = false
        }

        var processed = VoiceDsp.applySoftLimiter(samples)
        if (applyFadeInNow) {
            processed = VoiceDsp.applyFadeIn(processed, SAMPLE_RATE, VoiceDsp.FADE_MS)
        }
        val pcmBytes = VoiceDsp.shortsToLittleEndianBytes(processed)
        val chunkLastSample = processed[processed.size - 1]

        playbackExecutor.execute {
            synchronized(audioLock) {
                if (activeEpoch.get() != utteranceEpoch || released.get()) return@synchronized
                lastSample = chunkLastSample
                val track = audioTrack ?: return@synchronized
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { track.play() }
                }
                runCatching {
                    track.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        }
    }

    private fun writeFadeOutTail(utteranceEpoch: Long) {
        playbackExecutor.execute {
            synchronized(audioLock) {
                if (activeEpoch.get() != utteranceEpoch || released.get()) return@synchronized
                val track = audioTrack ?: return@synchronized
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return@synchronized
                val tail = ShortArray(FADE_SAMPLES) { lastSample }
                val fadedTail = VoiceDsp.applyFadeOut(tail, SAMPLE_RATE, VoiceDsp.FADE_MS)
                val tailBytes = VoiceDsp.shortsToLittleEndianBytes(fadedTail)
                runCatching {
                    track.write(tailBytes, 0, tailBytes.size, AudioTrack.WRITE_BLOCKING)
                }
                lastSample = 0
            }
        }
    }

    /**
     * Immediately cancels active TTS playback with a short fade-out tail to avoid clicks/pops.
     */
    fun bargeInCancel() {
        activeEpoch.incrementAndGet()
        speaking.set(false)
        cancelPing(null)
        closeActiveSocketOnly()

        synchronized(audioLock) {
            val track = audioTrack
            if (track != null) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING && lastSample != 0.toShort()) {
                        val tail = ShortArray(FADE_SAMPLES) { lastSample }
                        val fadedTail = VoiceDsp.applyFadeOut(tail, SAMPLE_RATE, VoiceDsp.FADE_MS)
                        val tailBytes = VoiceDsp.shortsToLittleEndianBytes(fadedTail)
                        track.write(tailBytes, 0, tailBytes.size, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    track.pause()
                    track.flush()
                }
            }
            carryDecoder.reset()
            firstChunkPending = true
            lastSample = 0
        }
    }

    fun close() {
        release()
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        bargeInCancel()
        synchronized(audioLock) {
            runCatching {
                audioTrack?.stop()
                audioTrack?.release()
            }
            audioTrack = null
        }
        scheduler.shutdownNow()
        wsExecutor.shutdownNow()
        playbackExecutor.shutdownNow()
    }

    private fun startPing(ws: WebSocket, utteranceEpoch: Long) {
        synchronized(pingLock) {
            runCatching { pingFuture?.cancel(false) }
            pingEpoch = utteranceEpoch
            pingFuture = runCatching {
                scheduler.scheduleAtFixedRate({
                    if (activeEpoch.get() == utteranceEpoch && !released.get()) {
                        runCatching { ws.send("""{"type":"ping"}""") }
                    } else {
                        cancelPing(utteranceEpoch)
                    }
                }, PING_INTERVAL_SEC, PING_INTERVAL_SEC, TimeUnit.SECONDS)
            }.getOrNull()
        }
    }

    private fun cancelPing(expectedEpoch: Long? = null) {
        synchronized(pingLock) {
            if (expectedEpoch != null && pingEpoch != expectedEpoch) return
            runCatching { pingFuture?.cancel(false) }
            pingFuture = null
            pingEpoch = -1L
        }
    }

    private fun closeActiveSocketOnly() {
        val ws = activeWs
        activeWs = null
        if (ws != null) {
            runCatching { ws.close(WS_NORMAL_CLOSE, "cancelled") }
        }
    }

    private fun prepareAudioTrackLocked() {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            runCatching {
                existing.pause()
                existing.flush()
                existing.play()
            }
            return
        }
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 10 * 2)
        val bufferSize = maxOf(minBuf * 2, SAMPLE_RATE / 4 * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        audioTrack = AudioTrack(
            attrs,
            format,
            bufferSize,
            AudioTrack.MODE_STREAM,
            0
        ).apply {
            runCatching { play() }
        }
    }

    private fun isCompletionEvent(name: String): Boolean {
        return name == "final" || name == "completion" || name == "done"
    }
}
