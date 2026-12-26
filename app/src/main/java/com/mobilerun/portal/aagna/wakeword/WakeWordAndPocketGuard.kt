package com.mobilerun.portal.aagna.wakeword

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import java.util.Locale

class WakeWordAndPocketGuard(
    private val context: Context,
    private val onWakeWordDetected: (fullTranscript: String, trailingCommand: String) -> Unit,
    private val onUtterance: (String) -> Boolean = { false },
    private val onSuppressionChanged: ((suppressed: Boolean) -> Unit)? = null
) {

    companion object {
        private val BACKOFF_DELAYS_MS = longArrayOf(500L, 1000L, 2000L, 5000L, 15000L)
        private const val SUPPRESSION_POLL_MS = 500L
        private const val WAKE_DEBOUNCE_MS = 1500L
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pocketEvaluator = PocketModeEvaluator()

    private val audioManager by lazy {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val powerManager by lazy {
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    private val sensorManager by lazy {
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }
    private val telephonyManager by lazy {
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    }

    private var proximitySensor: Sensor? = null
    private var lightSensor: Sensor? = null
    private var hasProximitySensor = false

    @Volatile
    private var running = false

    @Volatile
    private var suppressed = false

    @Volatile
    private var telephonyCallActive = false

    @Volatile
    private var proximityNear = false

    @Volatile
    private var lightLux: Float? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var speaking = false

    fun setSpeaking(value: Boolean) {
        speaking = value
        if (value) stopRecognizerInternal() else scheduleRestart()
    }
    private var errorBackoffIndex = 0
    private var lastWakeWordAtMs = 0L

    private var telephonyCallbackApi31: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_PROXIMITY -> {
                    val distance = event.values.firstOrNull() ?: return
                    val maxRange = event.sensor.maximumRange
                    proximityNear = distance < minOf(maxRange, 5f)
                    evaluatePocketState()
                }
                Sensor.TYPE_LIGHT -> {
                    lightLux = event.values.firstOrNull()
                    evaluatePocketState()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val restartRunnable = Runnable {
        if (running && !suppressed) {
            startRecognizerInternal()
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            evaluatePocketState()
            mainHandler.postDelayed(this, SUPPRESSION_POLL_MS)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            errorBackoffIndex = 0
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            isListening = false
        }

        override fun onError(error: Int) {
            isListening = false
            if (
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
            ) {
                running = false
                mainHandler.removeCallbacks(restartRunnable)
                mainHandler.removeCallbacks(pollRunnable)
                return
            }
            scheduleRestartWithBackoff()
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            errorBackoffIndex = 0
            handleMatches(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
            scheduleRestart()
        }

        // A partial match can consume the debounce window before the full goal arrives.
        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    fun start() {
        mainHandler.post {
            if (running) return@post
            running = true
            pocketEvaluator.reset()
            registerSensors()
            registerTelephonyListener()
            evaluatePocketState()
            if (!suppressed) {
                startRecognizerInternal()
            }
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.postDelayed(pollRunnable, SUPPRESSION_POLL_MS)
        }
    }

    fun stop() {
        mainHandler.post {
            if (!running) return@post
            running = false
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(pollRunnable)
            stopRecognizerInternal()
            unregisterSensors()
            unregisterTelephonyListener()
            pocketEvaluator.reset()
            if (suppressed) {
                suppressed = false
                onSuppressionChanged?.invoke(false)
            }
        }
    }

    fun release() {
        mainHandler.post {
            running = false
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(pollRunnable)
            stopRecognizerInternal()
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            unregisterSensors()
            unregisterTelephonyListener()
            pocketEvaluator.reset()
        }
    }

    fun isPocketModeSuppressed(): Boolean = suppressed

    fun isRunning(): Boolean = running

    private fun handleMatches(candidates: ArrayList<String>?) {
        if (!running || suppressed || speaking || candidates.isNullOrEmpty()) return
        if (onUtterance(candidates.first())) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeWordAtMs < WAKE_DEBOUNCE_MS) return
        for (candidate in candidates) {
            if (WakeWordMatcher.isWakeWordMatch(candidate)) {
                lastWakeWordAtMs = now
                val trailing = WakeWordMatcher.stripWakeWord(candidate)
                onWakeWordDetected(candidate, trailing)
                return
            }
        }
    }

    private fun evaluatePocketState() {
        val audioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
            .getOrDefault(AudioManager.MODE_NORMAL)
        val interactive = runCatching { powerManager?.isInteractive ?: true }
            .getOrDefault(true)
        val nextSuppressed = pocketEvaluator.shouldSuppressWakeWord(
            PocketInputs(
                isTelephonyCallActive = telephonyCallActive,
                audioMode = audioMode,
                hasProximitySensor = hasProximitySensor,
                isProximityNear = proximityNear,
                isScreenInteractive = interactive,
                lightLux = lightLux,
                nowMs = SystemClock.elapsedRealtime()
            )
        )
        if (nextSuppressed != suppressed) {
            suppressed = nextSuppressed
            onSuppressionChanged?.invoke(nextSuppressed)
            if (nextSuppressed) {
                mainHandler.removeCallbacks(restartRunnable)
                stopRecognizerInternal()
            } else if (running) {
                startRecognizerInternal()
            }
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        speechRecognizer?.let { return it }
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) return null
        val created = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            } else {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }
        }.getOrNull() ?: return null
        created.setRecognitionListener(recognitionListener)
        speechRecognizer = created
        return created
    }

    private fun startRecognizerInternal() {
        if (!running || suppressed || speaking || isListening) return
        val recognizer = ensureRecognizer() ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        runCatching {
            recognizer.startListening(intent)
            isListening = true
        }.onFailure {
            isListening = false
            scheduleRestart()
        }
    }

    private fun stopRecognizerInternal() {
        isListening = false
        runCatching { speechRecognizer?.stopListening() }
        runCatching { speechRecognizer?.cancel() }
    }

    private fun scheduleRestart() {
        if (!running || suppressed) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, BACKOFF_DELAYS_MS[0])
    }

    private fun scheduleRestartWithBackoff() {
        if (!running || suppressed) return
        val delay = BACKOFF_DELAYS_MS[errorBackoffIndex.coerceAtMost(BACKOFF_DELAYS_MS.lastIndex)]
        if (errorBackoffIndex < BACKOFF_DELAYS_MS.lastIndex) {
            errorBackoffIndex++
        }
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delay)
    }

    private fun registerSensors() {
        val sm = sensorManager ?: run {
            hasProximitySensor = false
            return
        }
        proximitySensor = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        lightSensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
        hasProximitySensor = proximitySensor != null
        proximitySensor?.let {
            runCatching { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        lightSensor?.let {
            runCatching { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
    }

    private fun unregisterSensors() {
        runCatching { sensorManager?.unregisterListener(sensorListener) }
    }

    private fun registerTelephonyListener() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerTelephonyCallbackApi31(tm)
        } else {
            registerLegacyPhoneStateListener(tm)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbackApi31(tm: TelephonyManager) {
        runCatching {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    telephonyCallActive = state != TelephonyManager.CALL_STATE_IDLE
                    mainHandler.post { evaluatePocketState() }
                }
            }
            tm.registerTelephonyCallback(appContext.mainExecutor, callback)
            telephonyCallbackApi31 = callback
        }
    }

    @Suppress("DEPRECATION")
    private fun registerLegacyPhoneStateListener(tm: TelephonyManager) {
        runCatching {
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    telephonyCallActive = state != TelephonyManager.CALL_STATE_IDLE
                    mainHandler.post { evaluatePocketState() }
                }
            }
            tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            legacyPhoneStateListener = listener
        }
    }

    private fun unregisterTelephonyListener() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callback = telephonyCallbackApi31 as? TelephonyCallback
            if (callback != null) {
                runCatching { tm.unregisterTelephonyCallback(callback) }
                telephonyCallbackApi31 = null
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = legacyPhoneStateListener
            if (listener != null) {
                runCatching {
                    @Suppress("DEPRECATION")
                    tm.listen(listener, PhoneStateListener.LISTEN_NONE)
                }
                legacyPhoneStateListener = null
            }
        }
    }
}
