package com.mobilerun.portal.aagna

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.aagna.bridge.PortalBridge
import com.mobilerun.portal.aagna.memory.EncryptedMemoryStore
import com.mobilerun.portal.aagna.service.AgentRunService
import com.mobilerun.portal.aagna.service.AagnaVoiceService
import com.mobilerun.portal.aagna.ui.OemSurvivalHelper
import com.mobilerun.portal.aagna.voice.BulbulTtsClient
import com.mobilerun.portal.aagna.voice.SaarasSttClient
import com.mobilerun.portal.ui.MainActivity
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1-screen Aagna Unified OS Command Center living directly inside `androidrun-portal`.
 */
class AagnaAgentActivity : AppCompatActivity() {

    private val isListening = AtomicBoolean(false)

    private lateinit var memoryStore: EncryptedMemoryStore
    private lateinit var portalBridge: PortalBridge
    private lateinit var ttsClient: BulbulTtsClient
    private lateinit var sttClient: SaarasSttClient

    private lateinit var pillApiKey: TextView
    private lateinit var pillA11y: TextView
    private lateinit var pillKb: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var customTtsInput: EditText
    private lateinit var pocketModeSwitch: Switch
    private lateinit var incognitoSwitch: Switch
    private lateinit var mascot: com.mobilerun.portal.aagna.ui.AagnaMascot
    private lateinit var caption: TextView
    private lateinit var micBtn: Button
    private lateinit var commandInput: EditText
    private lateinit var runBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var safetyHoldCard: LinearLayout
    private lateinit var safetyHoldMessage: TextView
    private lateinit var safetyConfirmBtn: Button
    private lateinit var safetyCancelBtn: Button
    private lateinit var logView: TextView

    private var displayedToken: String? = null
    private var suppressPocketSwitchListener = false
    private var isActionReceiverRegistered = false

    private val aagnaActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AagnaVoiceService.VOICE_STATE -> { syncPocketModeSwitch(); renderAgentStatus() }
                AgentRunService.UPDATE -> renderAgentStatus()
                AagnaVoiceService.ACTION_WAKE_WORD -> handleIncomingCommandIntent(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        memoryStore = EncryptedMemoryStore(this)
        if (memoryStore.getSarvamApiKey().isBlank() && BuildConfig.DEFAULT_SARVAM_API_KEY.isNotBlank()) {
            runCatching { memoryStore.setSarvamApiKey(BuildConfig.DEFAULT_SARVAM_API_KEY) }
        }

        portalBridge = PortalBridge(this)
        ttsClient = BulbulTtsClient(
            apiKeyProvider = { resolveApiKey() },
            customModelProvider = { memoryStore.getCustomTtsModel() }
        )
        sttClient = SaarasSttClient(
            context = this,
            apiKeyProvider = { resolveApiKey() },
            isTtsPlaying = { ttsClient.isSpeaking() },
            listener = object : SaarasSttClient.Listener {
                override fun onPartialTranscript(text: String, turnEpoch: Long) {
                    runOnUiThread {
                        if (text.isNotBlank()) {
                            commandInput.setText(text)
                        }
                    }
                }

                override fun onFinalTranscript(text: String, turnEpoch: Long) {
                    runOnUiThread {
                        if (text.isNotBlank()) {
                            commandInput.setText(text)
                            stopVoiceListening()
                            runGoal(text)
                        }
                    }
                }

                override fun onBargeInTriggered(newTurnEpoch: Long, partialText: String) {
                    ttsClient.bargeInCancel()
                    val normalized = partialText.lowercase(Locale.ROOT)
                    val isExplicitStop = STOP_WORDS.any { normalized.contains(it) }
                    if (isExplicitStop) {
                        AgentRunService.stop(this@AagnaAgentActivity)
                    }
                    runOnUiThread {
                        val suffix = if (isExplicitStop) " (stopping goal)" else ""
                        appendLog("  [Barge-in] Interrupting playback$suffix: $partialText")
                    }
                }

                override fun onStateChanged(connected: Boolean) {
                    runOnUiThread {
                        micBtn.text = if (connected && isListening.get()) {
                            "Listening... (Tap to Stop)"
                        } else if (!isListening.get()) {
                            "Tap to Speak (saaras:v4)"
                        } else {
                            "Connecting mic..."
                        }
                    }
                }

                override fun onError(message: String, retryable: Boolean) {
                    runOnUiThread {
                        appendLog("STT: $message")
                        if (!retryable) {
                            stopVoiceListening()
                        }
                    }
                }
            }
        )

        buildUi()
        restoreLogBuffer()
        registerAagnaReceiver()
        refreshStatus()
        handleIncomingCommandIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingCommandIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        syncPocketModeSwitch()
        renderAgentStatus()
    }

    private fun handleIncomingCommandIntent(intent: Intent?) {
        val cmd = AagnaVoiceService.consumeCommand(this, intent ?: return) ?: return
        commandInput.setText(cmd)
        runGoal(cmd)
    }

    private fun syncPocketModeSwitch() {
        suppressPocketSwitchListener = true
        pocketModeSwitch.isChecked = AagnaVoiceService.isRunning
        suppressPocketSwitchListener = false
    }

    private fun registerAagnaReceiver() {
        if (isActionReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(AgentRunService.UPDATE)
            addAction(AagnaVoiceService.VOICE_STATE)
            addAction(AagnaVoiceService.ACTION_WAKE_WORD)
        }
        ContextCompat.registerReceiver(
            this,
            aagnaActionReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isActionReceiverRegistered = true
    }

    private fun buildUi() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(BG_DARK))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(40), px(18), px(32))
        }
        root.addView(col)

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        mascot = com.mobilerun.portal.aagna.ui.AagnaMascot(this)
        header.addView(mascot, LinearLayout.LayoutParams(px(94),px(94)))
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(10),0,0,0) }
        copy.addView(TextView(this).apply {
            text = "Aagna"
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            textSize = 28f
        })
        caption = TextView(this).apply { setTextColor(Color.parseColor(AMBER)); textSize = 14f }
        copy.addView(caption)
        header.addView(copy, LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
        col.addView(header, matchWrapBottom(px(12)))

        val statusCard = card(px(14))
        val pillsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pillApiKey = statusPill(px(6))
        pillA11y = statusPill(px(6))
        pillKb = statusPill(px(6))
        pillsRow.addView(pillApiKey, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(6) })
        pillsRow.addView(pillA11y, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(6) })
        pillsRow.addView(pillKb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statusCard.addView(pillsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(10) })

        val setupBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        setupBtns.addView(
            pillBtn("Enable Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            LinearLayout.LayoutParams(0, px(42), 1f).apply { marginEnd = px(8) }
        )
        setupBtns.addView(
            pillBtn("Enable Keyboard") { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
            LinearLayout.LayoutParams(0, px(42), 1f)
        )
        statusCard.addView(setupBtns)
        col.addView(statusCard, matchWrapBottom(px(12)))

        // API Key & TTS Model Card
        val keyCard = card(px(14))
        keyCard.addView(sectionLabel("Sarvam API Key (Encrypted)"))
        apiKeyInput = EditText(this).apply {
            hint = "sk_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHintTextColor(Color.parseColor(TEXT_HINT))
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setText(memoryStore.getSarvamApiKey())
            setPadding(0, px(6), 0, px(8))
        }
        keyCard.addView(apiKeyInput)

        keyCard.addView(sectionLabel("Custom TTS Model (optional — Sarvam's latest TTS model)").apply {
            setPadding(0, px(6), 0, 0)
        })
        customTtsInput = EditText(this).apply {
            hint = "Default: ${BulbulTtsClient.DEFAULT_MODEL}"
            setHintTextColor(Color.parseColor(TEXT_HINT))
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setText(memoryStore.getCustomTtsModel().orEmpty())
            setPadding(0, px(6), 0, px(10))
        }
        keyCard.addView(customTtsInput)
        keyCard.addView(pillBtn("Save Settings") {
            memoryStore.setSarvamApiKey(apiKeyInput.text.toString().trim())
            memoryStore.setCustomTtsModel(customTtsInput.text.toString().trim().takeIf { it.isNotEmpty() })
            refreshStatus()
            appendLog("Settings saved to encrypted storage.")
        })
        col.addView(keyCard, matchWrapBottom(px(12)))

        // Pocket Mode & Memory Controls Card
        val controlsCard = card(px(14))
        pocketModeSwitch = Switch(this).apply {
            text = "Hands-free • Say “Hey Aagna”"
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setPadding(0, px(2), 0, px(8))
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressPocketSwitchListener) return@setOnCheckedChangeListener
                if (isChecked) startPocketModeService() else stopPocketModeService()
            }
        }
        incognitoSwitch = Switch(this).apply {
            text = "Incognito Mode (skip memory saving)"
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            isChecked = memoryStore.isIncognito()
            setPadding(0, px(2), 0, px(10))
            setOnCheckedChangeListener { _, isChecked ->
                memoryStore.setIncognito(isChecked)
                appendLog(if (isChecked) "Incognito ON — memory paused." else "Incognito OFF — memory active.")
            }
        }
        val forgetBtn = pillBtn("Forget Memory") {
            memoryStore.forgetAll()
            appendLog("All encrypted memories deleted.")
        }
        controlsCard.addView(pocketModeSwitch)
        controlsCard.addView(incognitoSwitch)
        controlsCard.addView(forgetBtn)
        col.addView(controlsCard, matchWrapBottom(px(12)))

        // Voice & Command Card
        val cmdCard = card(px(14))
        micBtn = Button(this).apply {
            text = "Tap to Speak (saaras:v4)"
            setTextColor(Color.parseColor(BG_DARK))
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            background = GradientDrawable().apply {
                cornerRadius = px(26).toFloat()
                setColor(Color.parseColor(AMBER))
            }
            setOnClickListener {
                if (isListening.get()) stopVoiceListening() else startVoiceListening()
            }
        }
        cmdCard.addView(micBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(52)).apply { bottomMargin = px(10) })

        commandInput = EditText(this).apply {
            hint = "Type or speak: YouTube open chesi OM song play chey"
            setHintTextColor(Color.parseColor(TEXT_HINT))
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setPadding(0, px(4), 0, px(10))
        }
        cmdCard.addView(commandInput)

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runBtn = pillBtn("Run Autonomous Agent") {
            val txt = commandInput.text.toString().trim()
            if (txt.isNotEmpty()) runGoal(txt)
        }
        stopBtn = pillBtn("Stop") {
            AgentRunService.stop(this@AagnaAgentActivity)
            ttsClient.bargeInCancel()
            pendingNotificationGoal = null
            appendLog("Stop requested.")
        }
        actionRow.addView(runBtn, LinearLayout.LayoutParams(0, px(44), 2f).apply { marginEnd = px(8) })
        actionRow.addView(stopBtn, LinearLayout.LayoutParams(0, px(44), 1f))
        cmdCard.addView(actionRow)
        cmdCard.addView(pillBtn("Deep Task • Run typed goal") {
            val goal = commandInput.text.toString().trim()
            if (goal.isNotEmpty()) runGoal("deep task $goal") else appendLog("Enter a goal first.")
        })
        cmdCard.addView(pillBtn("Test FunctionGemma CPU") {
            runGoal("deep task open Wi-Fi settings")
        })
        col.addView(cmdCard, matchWrapBottom(px(12)))

        // Inline Safety Hold Confirm/Cancel Bar (initially hidden)
        safetyHoldCard = card(px(14)).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = px(14).toFloat()
                setColor(Color.parseColor("#241911"))
                setStroke(2, Color.parseColor(AMBER))
            }
        }
        safetyHoldCard.addView(sectionLabel("SAFETY GATE — CONFIRMATION REQUIRED"))
        safetyHoldMessage = TextView(this).apply {
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, px(6), 0, px(10))
        }
        val confirmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        safetyConfirmBtn = Button(this).apply {
            text = "Confirm"
            isAllCaps = false
            setTextColor(Color.parseColor(BG_DARK))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(Color.parseColor(GREEN))
            }
            setOnClickListener {
                displayedToken?.let { AgentRunService.answer(this@AagnaAgentActivity, it, true) }
            }
        }
        safetyCancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(Color.parseColor(RED))
            }
            setOnClickListener {
                displayedToken?.let { AgentRunService.answer(this@AagnaAgentActivity, it, false) }
            }
        }
        confirmRow.addView(safetyConfirmBtn, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(8) })
        confirmRow.addView(safetyCancelBtn, LinearLayout.LayoutParams(0, px(44), 1f))
        safetyHoldCard.addView(safetyHoldMessage)
        safetyHoldCard.addView(confirmRow)
        col.addView(safetyHoldCard, matchWrapBottom(px(12)))

        // Live Trace Log Card
        val traceCard = card(px(14))
        traceCard.addView(sectionLabel("Live task progress"))
        logView = TextView(this).apply {
            text = "Ready. Payment Shield protects PhonePe, GPay, Paytm, HDFC, SBI, ICICI & more."
            setTextColor(Color.parseColor("#D4CDC6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, px(6), 0, 0)
        }
        traceCard.addView(pillBtn("View last Deep Task report") {
            val report = java.io.File(filesDir, "deep-task.log")
            val view = TextView(this).apply {
                setPadding(36,24,36,24)
                text = if (report.exists()) report.readText() else "No deep tasks yet."
                setTextIsSelectable(true)
            }
            AlertDialog.Builder(this).setTitle("MobileRun • Task report")
                .setView(ScrollView(this).apply { addView(view) }).setPositiveButton("Close",null).show()
        })
        traceCard.addView(logView)
        col.addView(traceCard, matchWrapBottom(px(12)))

        // Footer Buttons
        val footerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        footerRow.addView(
            pillBtn("Open Portal Settings") {
                startActivity(Intent(this, MainActivity::class.java))
            },
            LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(8) }
        )
        footerRow.addView(
            pillBtn("OEM Setup Guide") { showOemGuideDialog() },
            LinearLayout.LayoutParams(0, px(44), 1f)
        )
        col.addView(footerRow)

        setContentView(root)
    }

    private fun refreshStatus() {
        val hasKey = resolveApiKey().isNotEmpty()
        val a11yOk = portalBridge.isAccessibilityConnected()
        val kbOk = portalBridge.isKeyboardSelected()

        updatePill(pillApiKey, if (hasKey) "KEY: OK" else "KEY: OFF", hasKey)
        updatePill(pillA11y, if (a11yOk) "A11Y: OK" else "A11Y: OFF", a11yOk)
        updatePill(pillKb, if (kbOk) "IME: OK" else "IME: OFF", kbOk)
    }

    private fun resolveApiKey(): String {
        return memoryStore.getSarvamApiKey().trim()
            .ifEmpty { apiKeyInput.text?.toString()?.trim().orEmpty() }
    }

    private fun startVoiceListening() {
        if (AagnaVoiceService.isRunning) { appendLog("Hands-free is on. Say Hey Aagna."); return }
        if (!hasAudioPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        if (resolveApiKey().isEmpty()) {
            appendLog("Enter and save your Sarvam API key first.")
            return
        }
        isListening.set(true)
        micBtn.text = "Connecting mic..."
        sttClient.start()
    }

    private fun stopVoiceListening() {
        isListening.set(false)
        micBtn.text = "Tap to Speak (saaras:v4)"
        sttClient.stop()
    }

    private fun startPocketModeService() {
        if (isListening.get()) stopVoiceListening()
        val needed = mutableListOf<String>()
        if (!hasAudioPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            if (!hasAudioPermission()) {
                syncPocketModeSwitch()
                ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_RECORD_AUDIO)
                return
            } else {
                ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_POST_NOTIFICATIONS)
            }
        }
        runCatching {
            val intent = Intent(this, AagnaVoiceService::class.java)
            ContextCompat.startForegroundService(this, intent)
            appendLog("Hands-free started. Say Hey Aagna, or stop listening to exit.")
        }.onFailure { e ->
            syncPocketModeSwitch()
            appendLog("Could not start Pocket Mode service: ${e.message}")
        }
    }

    private fun stopPocketModeService() {
        runCatching {
            stopService(Intent(this, AagnaVoiceService::class.java))
            appendLog("Pocket Mode service stopped.")
        }
    }

    private var pendingNotificationGoal: String? = null
    private val notificationPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) {
        val goal = pendingNotificationGoal
        pendingNotificationGoal = null
        if (goal != null) runGoal(goal)
    }

    private fun runGoal(goal: String) {
        if (pendingNotificationGoal != null || AgentRunService.running) {
            appendLog("Already running a goal — tap Stop first.")
            return
        }
        if (!hasNotificationPermission()) appendLog("Allow notifications for cross-app approvals and Stop.")
        val prefs = getPreferences(Context.MODE_PRIVATE)
        if (!hasNotificationPermission() && !prefs.getBoolean("askedForGoalNotifications", false)) {
            prefs.edit().putBoolean("askedForGoalNotifications", true).apply()
            pendingNotificationGoal = goal
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        ttsClient.bargeInCancel()
        apiKeyInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let(memoryStore::setSarvamApiKey)
        appendLog("> $goal")
        runCatching { AgentRunService.start(this, goal) }.onFailure {
            appendLog("Could not start agent: ${it.message}")
        }
    }

    private fun renderAgentStatus() {
        val pending = AgentRunService.question
        mascot.mood = when {
            pending != null -> "Approval"
            AgentRunService.running -> "Working"
            else -> AagnaVoiceService.mood
        }
        caption.text = if (AagnaVoiceService.isRunning) "${mascot.mood} • Say Hey Aagna"
            else if (AgentRunService.running) mascot.mood else "Turn on hands-free to talk"
        displayedToken = pending?.first
        safetyHoldMessage.text = pending?.second.orEmpty()
        safetyHoldCard.visibility = if (pending == null) View.GONE else View.VISIBLE
        AgentRunService.lastStatus.takeIf { it.isNotBlank() && it != logBuffer.lastOrNull() }?.let(::appendLog)
    }

    private fun showOemGuideDialog() {
        val guide = OemSurvivalHelper.getGuide()
        val body = buildString {
            append(guide.title).append("\n\n")
            guide.steps.forEachIndexed { idx, step ->
                append(idx + 1).append(". ").append(step).append('\n')
            }
            append("\nAndroid 13–15: Allow Restricted Settings\n")
            guide.restrictedSettingsSteps.forEach { step ->
                append(step).append('\n')
            }
        }
        AlertDialog.Builder(this)
            .setTitle("OEM Background Setup Guide")
            .setMessage(body)
            .setPositiveButton("Open App Details") { _, _ ->
                OemSurvivalHelper.openAppDetailsSettings(this)
            }
            .setNeutralButton("Battery Settings") { _, _ ->
                OemSurvivalHelper.openBatteryOptimizationSettings(this)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun appendLog(line: String) {
        synchronized(logBuffer) {
            logBuffer.addLast(line)
            while (logBuffer.size > MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            if (::logView.isInitialized) {
                logView.text = logBuffer.joinToString("\n").takeLast(3200)
            }
        }
    }

    private fun restoreLogBuffer() {
        synchronized(logBuffer) {
            if (logBuffer.isEmpty()) {
                logBuffer.addLast("Ready. Payment Shield protects PhonePe, GPay, Paytm, HDFC, SBI, ICICI & more.")
            }
            logView.text = logBuffer.joinToString("\n").takeLast(3200)
        }
    }

    private fun sectionLabel(label: String) = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(AMBER))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    }

    private fun statusPill(pad: Int) = TextView(this).apply {
        gravity = Gravity.CENTER
        setPadding(pad, pad, pad, pad)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    }

    private fun updatePill(view: TextView, label: String, ok: Boolean) {
        view.text = label
        val color = Color.parseColor(if (ok) GREEN else RED)
        view.setTextColor(color)
        view.background = GradientDrawable().apply {
            cornerRadius = 18f
            setColor(Color.parseColor(if (ok) "#13261C" else "#2A1515"))
            setStroke(1, color)
        }
    }

    private fun card(pad: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            cornerRadius = pad.toFloat()
            setColor(Color.parseColor(CARD_BG))
            setStroke(1, Color.parseColor(CARD_BORDER))
        }
    }

    private fun pillBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor(TEXT_PRIMARY))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        background = GradientDrawable().apply {
            cornerRadius = 22f
            setColor(Color.parseColor("#25221E"))
            setStroke(1, Color.parseColor("#3D3730"))
        }
        setOnClickListener { onClick() }
    }

    private fun matchWrapBottom(bottomMarginPx: Int) =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = bottomMarginPx }

    override fun onDestroy() {
        if (isActionReceiverRegistered) {
            runCatching { unregisterReceiver(aagnaActionReceiver) }
            isActionReceiverRegistered = false
        }
        sttClient.release()
        ttsClient.release()
        super.onDestroy()
    }

    companion object {
        private const val REQ_RECORD_AUDIO = 101
        private const val REQ_POST_NOTIFICATIONS = 102
        private const val MAX_LOG_LINES = 80
        private val STOP_WORDS = setOf("stop", "cancel", "ruk", "aapu")
        private val logBuffer = ArrayDeque<String>()

        private const val BG_DARK = "#0C0B0A"
        private const val CARD_BG = "#161412"
        private const val CARD_BORDER = "#2A2622"
        private const val AMBER = "#E8A849"
        private const val GREEN = "#34C77B"
        private const val RED = "#E05252"
        private const val TEXT_PRIMARY = "#F4EFEA"
        private const val TEXT_MUTED = "#A8A098"
        private const val TEXT_HINT = "#6E6760"
    }
}
