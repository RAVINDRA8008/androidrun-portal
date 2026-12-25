package com.mobilerun.portal.aagna

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mobilerun.portal.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-screen Aagna Voice Agent living DIRECTLY inside `RAVINDRA8008/androidrun-portal`.
 * Zero second app, zero HTTP/WS ports, zero auth token pairing.
 */
class AagnaAgentActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val agent = SarvamVoiceAgent()
    private val isRecording = AtomicBoolean(false)
    private var sttWs: WebSocket? = null
    private var audioRecord: AudioRecord? = null

    private lateinit var statusA11y: TextView
    private lateinit var statusKb: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var commandInput: EditText
    private lateinit var micBtn: Button
    private lateinit var logView: TextView

    private val prefs by lazy { getSharedPreferences("aagna_unified_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0C0B0A")) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(48), px(20), px(32))
        }
        root.addView(col)

        val title = TextView(this).apply {
            text = "Aagna × Mobilerun"
            setTextColor(Color.parseColor("#F4EFEA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        }
        val subtitle = TextView(this).apply {
            text = "Single unified APK — in-process Accessibility + Keyboard + Payment Shield + Sarvam AI"
            setTextColor(Color.parseColor("#A8A098"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, px(4), 0, px(16))
        }
        col.addView(title)
        col.addView(subtitle)

        // Status row
        val statusCard = card(px(14))
        statusA11y = TextView(this).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }
        statusKb = TextView(this).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setPadding(0, px(6), 0, px(10)) }
        val setupBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val a11yBtn = pillBtn("Enable Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        val kbBtn = pillBtn("Enable Keyboard") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        setupBtns.addView(a11yBtn, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(8) })
        setupBtns.addView(kbBtn, LinearLayout.LayoutParams(0, px(44), 1f))
        statusCard.addView(statusA11y)
        statusCard.addView(statusKb)
        statusCard.addView(setupBtns)
        col.addView(statusCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(14) })

        // API Key card
        val keyCard = card(px(14))
        val keyLbl = TextView(this).apply {
            text = "Sarvam API Key"
            setTextColor(Color.parseColor("#E8A849"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        apiKeyInput = EditText(this).apply {
            hint = "sk_..."
            setHintTextColor(Color.parseColor("#6E6760"))
            setTextColor(Color.parseColor("#F4EFEA"))
            setText(prefs.getString("sarvam_key", BuildConfig.DEFAULT_SARVAM_API_KEY) ?: "")
            setPadding(0, px(8), 0, px(8))
        }
        val saveKeyBtn = pillBtn("Save Key") {
            prefs.edit().putString("sarvam_key", apiKeyInput.text.toString().trim()).apply()
            appendLog("API key saved locally.")
        }
        keyCard.addView(keyLbl)
        keyCard.addView(apiKeyInput)
        keyCard.addView(saveKeyBtn)
        col.addView(keyCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(14) })

        // Command input + Mic button
        micBtn = Button(this).apply {
            text = "Tap to Speak (saaras:v4)"
            setTextColor(Color.parseColor("#0C0B0A"))
            setAllCaps(false)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = GradientDrawable().apply {
                cornerRadius = px(28).toFloat()
                setColor(Color.parseColor("#E8A849"))
            }
            setOnClickListener {
                if (isRecording.get()) stopVoiceCapture() else startVoiceCapture()
            }
        }
        col.addView(micBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(56)).apply { bottomMargin = px(12) })

        val cmdCard = card(px(14))
        commandInput = EditText(this).apply {
            hint = "Or type: YouTube open chesi OM song play chey"
            setHintTextColor(Color.parseColor("#6E6760"))
            setTextColor(Color.parseColor("#F4EFEA"))
        }
        val runBtn = pillBtn("Run Autonomous Agent") {
            val txt = commandInput.text.toString().trim()
            if (txt.isNotEmpty()) runGoal(txt)
        }
        cmdCard.addView(commandInput)
        cmdCard.addView(runBtn)
        col.addView(cmdCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(14) })

        // Live trace log
        logView = TextView(this).apply {
            text = "Ready. Payment Shield protects PhonePe, GPay, Paytm, HDFC, SBI, ICICI & more."
            setTextColor(Color.parseColor("#D4CDC6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(px(14), px(14), px(14), px(14))
            background = GradientDrawable().apply {
                cornerRadius = px(14).toFloat()
                setColor(Color.parseColor("#161412"))
                setStroke(1, Color.parseColor("#2A2622"))
            }
        }
        col.addView(logView)

        setContentView(root)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val a11yOk = InProcessDeviceBridge.isAccessibilityConnected()
        val kbOk = InProcessDeviceBridge.isKeyboardSelected(this)
        statusA11y.text = if (a11yOk) "Accessibility: CONNECTED (In-Process)" else "Accessibility: OFF — tap Enable below"
        statusA11y.setTextColor(Color.parseColor(if (a11yOk) "#34C77B" else "#E05252"))
        statusKb.text = if (kbOk) "Mobilerun Keyboard: READY" else "Mobilerun Keyboard: OFF (recommended for typing)"
        statusKb.setTextColor(Color.parseColor(if (kbOk) "#34C77B" else "#E8A849"))
    }

    private fun runGoal(goal: String) {
        val key = apiKeyInput.text.toString().trim()
        if (key.isNotEmpty()) prefs.edit().putString("sarvam_key", key).apply()
        appendLog("\n> $goal")
        executor.execute {
            val result = agent.executeGoalBlocking(
                context = this,
                apiKey = key,
                goal = goal,
                onStatus = { s -> runOnUiThread { appendLog("  • $s") } },
                onConfirmNeeded = { desc, cat, score -> askUserConfirmation(desc, cat, score) }
            )
            runOnUiThread { appendLog("=> $result") }
        }
    }

    private fun askUserConfirmation(desc: String, cat: String, score: Double): Boolean {
        val latch = CountDownLatch(1)
        var approved = false
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("Safety Gate: Hold")
                .setMessage("$desc\n\nCategory: $cat (risk %.2f)".format(score))
                .setCancelable(false)
                .setPositiveButton("Confirm") { _, _ -> approved = true; latch.countDown() }
                .setNegativeButton("Cancel") { _, _ -> approved = false; latch.countDown() }
                .show()
        }
        latch.await(25, TimeUnit.SECONDS)
        return approved
    }

    @SuppressLint("MissingPermission")
    private fun startVoiceCapture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        val key = apiKeyInput.text.toString().trim()
        if (key.isEmpty()) {
            appendLog("Enter your Sarvam API key first.")
            return
        }
        isRecording.set(true)
        micBtn.text = "Listening... (Tap to Stop)"
        val keyterms = URLEncoder.encode("""["YouTube","WhatsApp","Swiggy","Blinkit","Zomato","District","Uber","Ola","Mummy","Amma","Papa","OM"]""", "UTF-8")
        val url = "wss://api.sarvam.ai/speech-to-text-realtime/ws?model=saaras:v4&language_code=auto&mode=codemix&stream_type=fast&endpointing=vad&silence_duration_ms=700&encoding=linear16&sample_rate=16000&keyterms=$keyterms"
        val req = Request.Builder().url(url).header("Api-Subscription-Key", key).build()
        val wsClient = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val sb = StringBuilder()

        sttWs = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    val t = obj.optString("text", "")
                    if (t.isNotBlank()) {
                        sb.clear().append(t)
                        runOnUiThread { commandInput.setText(t) }
                    }
                    if (obj.optString("type") == "speech.final" || obj.optString("event") == "session.end") {
                        val finalCmd = sb.toString().trim()
                        if (finalCmd.isNotEmpty() && isRecording.getAndSet(false)) {
                            runOnUiThread {
                                micBtn.text = "Tap to Speak (saaras:v4)"
                                runGoal(finalCmd)
                            }
                            stopAudioOnly()
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runOnUiThread {
                    appendLog("STT error: ${t.message}")
                    isRecording.set(false)
                    micBtn.text = "Tap to Speak (saaras:v4)"
                }
                stopAudioOnly()
            }
        })

        executor.execute {
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 6400))
            audioRecord = rec
            rec.startRecording()
            val buf = ByteArray(3200)
            while (isRecording.get()) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    sttWs?.send(buf.copyOf(n).toByteString())
                }
            }
        }
    }

    private fun stopVoiceCapture() {
        isRecording.set(false)
        micBtn.text = "Tap to Speak (saaras:v4)"
        try { sttWs?.send("""{"event":"end"}""") } catch (_: Exception) {}
        stopAudioOnly()
    }

    private fun stopAudioOnly() {
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
    }

    private fun appendLog(line: String) {
        logView.text = "${logView.text}\n$line".takeLast(2200)
    }

    private fun card(pad: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            cornerRadius = pad.toFloat()
            setColor(Color.parseColor("#161412"))
            setStroke(1, Color.parseColor("#2A2622"))
        }
    }

    private fun pillBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setAllCaps(false)
        setTextColor(Color.parseColor("#F4EFEA"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        background = GradientDrawable().apply {
            cornerRadius = 24f
            setColor(Color.parseColor("#25221E"))
            setStroke(1, Color.parseColor("#3D3730"))
        }
        setOnClickListener { onClick() }
    }

    override fun onDestroy() {
        stopVoiceCapture()
        sttWs?.close(1000, "destroy")
        executor.shutdownNow()
        super.onDestroy()
    }
}
