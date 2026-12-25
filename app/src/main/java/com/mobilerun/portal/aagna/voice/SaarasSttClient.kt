package com.mobilerun.portal.aagna.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-duplex streaming STT client for Sarvam Saaras v4 realtime WebSocket.
 *
 * Streams PCM16 mono 16 kHz audio in exact 3,200-byte (100 ms) binary frames using
 * hardware AEC/NS via VOICE_COMMUNICATION mode, supports asymmetric barge-in gated
 * by [VoiceDsp.BARGE_IN_MIN_WORDS] and [turnEpoch], and enforces safe retry rules
 * without retrying 401/402/403 auth or quota errors.
 */
class SaarasSttClient(
    private val context: Context,
    private val apiKeyProvider: () -> String,
    private val isTtsPlaying: () -> Boolean,
    private val listener: Listener,
    private val client: OkHttpClient = defaultHttpClient()
) {

    interface Listener {
        fun onPartialTranscript(text: String, turnEpoch: Long)
        fun onFinalTranscript(text: String, turnEpoch: Long)
        fun onBargeInTriggered(newTurnEpoch: Long, partialText: String)
        fun onStateChanged(connected: Boolean)
        fun onError(message: String, retryable: Boolean)
    }

    companion object {
        private const val TAG = "SaarasSttClient"
        const val WS_URL =
            "wss://api.sarvam.ai/speech-to-text-realtime/ws" +
                "?model=saaras:v4" +
                "&language_code=auto" +
                "&mode=codemix" +
                "&stream_type=fast" +
                "&encoding=linear16" +
                "&sample_rate=16000" +
                "&endpointing=vad" +
                "&silence_duration_ms=500" +
                "&min_speech_duration_ms=250"

        private const val PING_INTERVAL_SECONDS = 20L
        private const val PING_PAYLOAD = """{"event":"ping"}"""
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 10_000L
        private const val MAX_CONSECUTIVE_RETRIES = 3

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    val turnEpoch = AtomicLong(0L)

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val bargedInThisUtterance = AtomicBoolean(false)
    private val fatalErrorEmitted = AtomicBoolean(false)
    private val consecutiveRetries = AtomicInteger(0)
    private val released = AtomicBoolean(false)
    private val connectionLock = Any()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var aec: AcousticEchoCanceler? = null

    @Volatile
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    private var previousAudioMode: Int? = null

    @Volatile
    private var previousSpeakerphoneOn: Boolean? = null

    @Volatile
    private var communicationDeviceSetByUs = false

    @Volatile
    private var lastErrorStatusCode: Int? = null

    @Volatile
    private var lastErrorCode: String? = null

    @Volatile
    private var lastActivityAtMs: Long = 0L

    @Volatile
    private var captureThread: Thread? = null

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SaarasSttScheduler").apply { isDaemon = true }
    }

    @Volatile
    private var pingFuture: ScheduledFuture<*>? = null

    @Volatile
    private var retryFuture: ScheduledFuture<*>? = null

    fun start() {
        if (released.get()) {
            listener.onError("SaarasSttClient has been released.", false)
            return
        }
        if (!running.compareAndSet(false, true)) {
            return
        }

        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            running.set(false)
            listener.onError("Sarvam API key is missing.", false)
            return
        }

        consecutiveRetries.set(0)
        bargedInThisUtterance.set(false)
        fatalErrorEmitted.set(false)
        lastErrorStatusCode = null
        lastErrorCode = null
        lastActivityAtMs = System.currentTimeMillis()

        enterCommunicationAudioMode()
        if (!startAudioCapture()) {
            restoreAudioMode()
            running.set(false)
            return
        }

        startPingKeepalive()
        scheduleOpenWebSocket(0L)
    }

    fun stop() {
        if (!running.compareAndSet(true, false) && webSocket == null && audioRecord == null) {
            return
        }

        cancelScheduledTasks()

        val wsToClose: WebSocket?
        synchronized(connectionLock) {
            wsToClose = webSocket
            webSocket = null
        }
        try {
            wsToClose?.close(1000, "Client stopped")
        } catch (_: Exception) {
        }

        stopAudioCapture()
        restoreAudioMode()
        bargedInThisUtterance.set(false)

        if (connected.compareAndSet(true, false)) {
            listener.onStateChanged(false)
        }
    }

    fun release() {
        if (released.compareAndSet(false, true)) {
            stop()
            scheduler.shutdownNow()
        }
    }

    fun incrementTurnEpoch(): Long = turnEpoch.incrementAndGet()

    fun getCurrentTurnEpoch(): Long = turnEpoch.get()

    private fun scheduleOpenWebSocket(delayMs: Long) {
        retryFuture?.cancel(false)
        if (!running.get() || released.get()) return
        try {
            retryFuture = scheduler.schedule({
                if (running.get() && !released.get()) {
                    openWebSocket()
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule WebSocket open: ${e.message}")
        }
    }

    private fun openWebSocket() {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            listener.onError("Sarvam API key is missing.", false)
            stop()
            return
        }

        WsOpenStagger.acquireSlot()
        if (!running.get() || released.get()) return

        lastErrorStatusCode = null
        lastErrorCode = null

        val request = Request.Builder()
            .url(WS_URL)
            .header("Api-Subscription-Key", apiKey)
            .build()

        val wsListener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!isCurrentSocket(ws)) {
                    ws.close(1000, "Stale socket")
                    return
                }
                consecutiveRetries.set(0)
                bargedInThisUtterance.set(false)
                fatalErrorEmitted.set(false)
                lastErrorStatusCode = null
                lastErrorCode = null
                lastActivityAtMs = System.currentTimeMillis()
                if (connected.compareAndSet(false, true)) {
                    listener.onStateChanged(true)
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (!isCurrentSocket(ws)) return
                lastActivityAtMs = System.currentTimeMillis()
                handleServerMessage(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                try {
                    ws.close(code, reason)
                } catch (_: Exception) {
                }
                handleDisconnect(ws, code, reason, httpStatus = null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                handleDisconnect(ws, code, reason, httpStatus = null)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val httpStatus = response?.code
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "WebSocket failure"
                handleDisconnect(ws, 1006, msg, httpStatus = httpStatus)
            }
        }

        synchronized(connectionLock) {
            if (!running.get() || released.get()) return
            webSocket?.close(1000, "Replaced")
            webSocket = client.newWebSocket(request, wsListener)
        }
    }

    private fun isCurrentSocket(ws: WebSocket): Boolean {
        return running.get() && !released.get() && ws === webSocket
    }

    private fun handleServerMessage(rawJson: String) {
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return
        }

        val event = obj.optString("event").ifBlank { obj.optString("type") }.lowercase()
        when (event) {
            "transcript.partial", "partial" -> {
                val text = extractTranscript(obj)
                if (text.isNotEmpty()) {
                    if (
                        isTtsPlaying() &&
                        VoiceDsp.countWords(text) >= VoiceDsp.BARGE_IN_MIN_WORDS &&
                        bargedInThisUtterance.compareAndSet(false, true)
                    ) {
                        val newEpoch = turnEpoch.incrementAndGet()
                        listener.onBargeInTriggered(newEpoch, text)
                    }
                    listener.onPartialTranscript(text, turnEpoch.get())
                }
            }

            "speech.final", "transcript.final", "final" -> {
                val text = extractTranscript(obj)
                bargedInThisUtterance.set(false)
                if (text.isNotEmpty()) {
                    listener.onFinalTranscript(text, turnEpoch.get())
                }
            }

            "error" -> {
                val errorObj = obj.optJSONObject("error")
                val status = parseOptionalInt(
                    obj.opt("status_code"),
                    errorObj?.opt("status_code"),
                    errorObj?.opt("status")
                )
                val code = errorObj?.optString("code")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("code").takeIf { it.isNotBlank() }
                val message = errorObj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("message").takeIf { it.isNotBlank() }
                    ?: "STT server error"

                if (status != null) lastErrorStatusCode = status
                if (code != null) lastErrorCode = code

                val retryable = VoiceDsp.shouldRetryWsClose(
                    closeCode = 1003,
                    errorStatusCode = lastErrorStatusCode,
                    errorCode = lastErrorCode
                )
                if (!retryable) {
                    fatalErrorEmitted.set(true)
                }
                listener.onError(message, retryable)
            }

            "pong" -> Unit
            else -> Unit
        }
    }

    private fun extractTranscript(obj: JSONObject): String {
        val direct = obj.optString("transcript").ifBlank { obj.optString("text") }.trim()
        if (direct.isNotEmpty()) return direct
        val data = obj.optJSONObject("data") ?: return ""
        return data.optString("transcript").ifBlank { data.optString("text") }.trim()
    }

    private fun parseOptionalInt(vararg candidates: Any?): Int? {
        for (c in candidates) {
            when (c) {
                is Number -> return c.toInt()
                is String -> c.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun handleDisconnect(ws: WebSocket, closeCode: Int, reason: String, httpStatus: Int?) {
        val owned: Boolean
        synchronized(connectionLock) {
            owned = (ws === webSocket)
            if (owned) {
                webSocket = null
            }
        }
        if (!owned) return

        if (connected.compareAndSet(true, false)) {
            listener.onStateChanged(false)
        }

        if (!running.get() || released.get()) return

        val effectiveStatus = httpStatus ?: lastErrorStatusCode
        val isNormalIdleCloseWhileRunning =
            closeCode == 1000 && effectiveStatus !in setOf(401, 402, 403)
        val retryable = isNormalIdleCloseWhileRunning || VoiceDsp.shouldRetryWsClose(
            closeCode = closeCode,
            errorStatusCode = effectiveStatus,
            errorCode = lastErrorCode
        )

        if (!retryable) {
            val detail = if (effectiveStatus != null) "HTTP $effectiveStatus / WS $closeCode" else "WS $closeCode"
            if (fatalErrorEmitted.compareAndSet(false, true)) {
                listener.onError("STT disconnected ($detail): $reason", false)
            }
            stop()
            return
        }

        val attempt = consecutiveRetries.incrementAndGet()
        if (attempt > MAX_CONSECUTIVE_RETRIES) {
            listener.onError(
                "STT failed after $MAX_CONSECUTIVE_RETRIES retries (WS $closeCode): $reason",
                false
            )
            stop()
            return
        }

        val backoffMs = (INITIAL_BACKOFF_MS shl (attempt - 1)).coerceAtMost(MAX_BACKOFF_MS)
        Log.w(TAG, "STT disconnected (WS $closeCode); retry $attempt/$MAX_CONSECUTIVE_RETRIES in ${backoffMs}ms")
        scheduleOpenWebSocket(backoffMs)
    }

    private fun startPingKeepalive() {
        pingFuture?.cancel(false)
        if (released.get()) return
        try {
            pingFuture = scheduler.scheduleAtFixedRate({
                val ws = webSocket
                if (running.get() && connected.get() && ws != null) {
                    val idleMs = System.currentTimeMillis() - lastActivityAtMs
                    if (idleMs >= PING_INTERVAL_SECONDS * 1000L) {
                        try {
                            ws.send(PING_PAYLOAD)
                            lastActivityAtMs = System.currentTimeMillis()
                        } catch (_: Exception) {
                        }
                    }
                }
            }, PING_INTERVAL_SECONDS, PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start ping keepalive: ${e.message}")
        }
    }

    private fun cancelScheduledTasks() {
        pingFuture?.cancel(false)
        pingFuture = null
        retryFuture?.cancel(false)
        retryFuture = null
    }

    private fun enterCommunicationAudioMode() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (previousAudioMode == null) {
                previousAudioMode = audioManager.mode
            }
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = audioManager.availableCommunicationDevices
                val hasExternalHeadset = devices.any { dev ->
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (!hasExternalHeadset) {
                    val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null && audioManager.setCommunicationDevice(speaker)) {
                        communicationDeviceSetByUs = true
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val hasHeadset = audioManager.isWiredHeadsetOn || audioManager.isBluetoothScoOn
                if (!hasHeadset) {
                    if (previousSpeakerphoneOn == null) {
                        @Suppress("DEPRECATION")
                        previousSpeakerphoneOn = audioManager.isSpeakerphoneOn
                    }
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to set MODE_IN_COMMUNICATION: ${e.message}")
        }
    }

    private fun restoreAudioMode() {
        val prev = previousAudioMode
        val prevSpeaker = previousSpeakerphoneOn
        val clearCommDevice = communicationDeviceSetByUs
        previousAudioMode = null
        previousSpeakerphoneOn = null
        communicationDeviceSetByUs = false
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (clearCommDevice) {
                    audioManager.clearCommunicationDevice()
                }
            } else if (prevSpeaker != null) {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = prevSpeaker
            }
            if (prev != null) {
                audioManager.mode = prev
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to restore audio mode: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceDsp.SAMPLE_RATE_STT,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            listener.onError("AudioRecord buffer size query failed ($minBuf).", false)
            return false
        }

        val bufferSize = maxOf(minBuf, VoiceDsp.STT_CHUNK_BYTES * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                VoiceDsp.SAMPLE_RATE_STT,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: SecurityException) {
            listener.onError("Microphone permission denied.", false)
            return false
        } catch (e: Exception) {
            listener.onError("AudioRecord init failed: ${e.message}", false)
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            listener.onError("AudioRecord failed to initialize.", false)
            return false
        }

        attachHardwareAudioEffects(record.audioSessionId)
        audioRecord = record

        try {
            record.startRecording()
        } catch (e: Exception) {
            stopAudioCapture()
            listener.onError("AudioRecord startRecording failed: ${e.message}", false)
            return false
        }

        val thread = Thread({
            val chunk = ByteArray(VoiceDsp.STT_CHUNK_BYTES)
            var filled = 0
            var consecutiveReadErrors = 0
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val read = try {
                    record.read(chunk, filled, VoiceDsp.STT_CHUNK_BYTES - filled)
                } catch (_: Exception) {
                    break
                }
                if (read > 0) {
                    consecutiveReadErrors = 0
                    filled += read
                    if (filled >= VoiceDsp.STT_CHUNK_BYTES) {
                        val ws = webSocket
                        if (connected.get() && ws != null) {
                            try {
                                ws.send(chunk.toByteString(0, VoiceDsp.STT_CHUNK_BYTES))
                                lastActivityAtMs = System.currentTimeMillis()
                            } catch (_: Exception) {
                            }
                        }
                        filled = 0
                    }
                } else if (read == 0) {
                    continue
                } else {
                    consecutiveReadErrors++
                    Log.w(TAG, "AudioRecord.read error: $read ($consecutiveReadErrors/10)")
                    if (consecutiveReadErrors >= 10) {
                        if (fatalErrorEmitted.compareAndSet(false, true)) {
                            listener.onError("AudioRecord read error: $read", false)
                        }
                        try {
                            scheduler.execute { stop() }
                        } catch (_: Exception) {
                        }
                        break
                    }
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "SaarasSttCapture").apply {
            isDaemon = true
        }
        captureThread = thread
        thread.start()
        return true
    }

    private fun attachHardwareAudioEffects(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "AcousticEchoCanceler attach failed: ${e.message}")
        }

        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "NoiseSuppressor attach failed: ${e.message}")
        }
    }

    private fun stopAudioCapture() {
        val thread = captureThread
        captureThread = null
        thread?.interrupt()

        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }

        if (thread != null) {
            try {
                thread.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        try {
            aec?.release()
        } catch (_: Exception) {
        }
        aec = null

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        noiseSuppressor = null
    }
}
