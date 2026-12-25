package com.mobilerun.portal.aagna

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import com.mobilerun.portal.aagna.bridge.ActionResult
import com.mobilerun.portal.aagna.bridge.AgentAction
import com.mobilerun.portal.aagna.bridge.PortalBridge
import com.mobilerun.portal.aagna.memory.EncryptedMemoryStore
import com.mobilerun.portal.aagna.memory.MemoryCategory
import com.mobilerun.portal.aagna.mobilerun.AppCardRepository
import com.mobilerun.portal.aagna.mobilerun.FastRoute
import com.mobilerun.portal.aagna.mobilerun.LocalFastRouter
import com.mobilerun.portal.aagna.mobilerun.LoopCallbacks
import com.mobilerun.portal.aagna.mobilerun.MobileRunLoop
import com.mobilerun.portal.aagna.mobilerun.PortalBridgeDriver
import com.mobilerun.portal.aagna.mobilerun.PrismSafetyGate
import com.mobilerun.portal.aagna.mobilerun.SafetyDecision
import com.mobilerun.portal.aagna.mobilerun.SarvamApiClient
import com.mobilerun.portal.aagna.mobilerun.SarvamCompanionClient
import com.mobilerun.portal.aagna.mobilerun.SarvamExecutorClient
import com.mobilerun.portal.aagna.mobilerun.SarvamManagerClient
import com.mobilerun.portal.aagna.service.AagnaVoiceService
import com.mobilerun.portal.aagna.ui.OemSurvivalHelper
import com.mobilerun.portal.aagna.voice.BulbulTtsClient
import com.mobilerun.portal.aagna.voice.SaarasSttClient
import com.mobilerun.portal.ui.MainActivity
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 1-screen Aagna Unified OS Command Center living directly inside `androidrun-portal`.
 */
class AagnaAgentActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aagna-agent-runner").apply { isDaemon = true }
    }
    private val activeCancelled = AtomicBoolean(false)
    private val isListening = AtomicBoolean(false)
    private val isRunningGoal = AtomicBoolean(false)
    private val uiTurnEpoch = AtomicLong(0L)

    private lateinit var memoryStore: EncryptedMemoryStore
    private lateinit var portalBridge: PortalBridge
    private lateinit var apiClient: SarvamApiClient
    private lateinit var companionClient: SarvamCompanionClient
    private lateinit var ttsClient: BulbulTtsClient
    private lateinit var sttClient: SaarasSttClient
    private lateinit var appCards: AppCardRepository

    private lateinit var pillApiKey: TextView
    private lateinit var pillA11y: TextView
    private lateinit var pillKb: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var customTtsInput: EditText
    private lateinit var pocketModeSwitch: Switch
    private lateinit var incognitoSwitch: Switch
    private lateinit var micBtn: Button
    private lateinit var commandInput: EditText
    private lateinit var runBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var safetyHoldCard: LinearLayout
    private lateinit var safetyHoldMessage: TextView
    private lateinit var safetyConfirmBtn: Button
    private lateinit var safetyCancelBtn: Button
    private lateinit var logView: TextView

    @Volatile
    private var pendingSafetyLatch: CountDownLatch? = null

    @Volatile
    private var pendingSafetyApproved: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        memoryStore = EncryptedMemoryStore(this)
        if (memoryStore.getSarvamApiKey().isBlank() && BuildConfig.DEFAULT_SARVAM_API_KEY.isNotBlank()) {
            memoryStore.setSarvamApiKey(BuildConfig.DEFAULT_SARVAM_API_KEY)
        }

        portalBridge = PortalBridge(this)
        appCards = AppCardRepository.loadFromAssets(this)
        apiClient = SarvamApiClient(apiKeyProvider = { resolveApiKey() })
        companionClient = SarvamCompanionClient(apiClient)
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
                    activeCancelled.set(true)
                    runOnUiThread {
                        appendLog("  [Barge-in] Interrupting playback: $partialText")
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
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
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

        // Header
        col.addView(TextView(this).apply {
            text = "Aagna Unified OS"
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        })
        col.addView(TextView(this).apply {
            text = "Single-APK Sarvam AI + Mobilerun Accessibility + Payment Shield"
            setTextColor(Color.parseColor(TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, px(4), 0, px(14))
        })

        // Status Pills Card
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
            text = "Pocket Mode & Wake-Word Service"
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setPadding(0, px(2), 0, px(8))
            setOnCheckedChangeListener { _, isChecked ->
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
            activeCancelled.set(true)
            ttsClient.bargeInCancel()
            pendingSafetyApproved = false
            pendingSafetyLatch?.countDown()
            appendLog("Stop requested.")
        }
        actionRow.addView(runBtn, LinearLayout.LayoutParams(0, px(44), 2f).apply { marginEnd = px(8) })
        actionRow.addView(stopBtn, LinearLayout.LayoutParams(0, px(44), 1f))
        cmdCard.addView(actionRow)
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
                pendingSafetyApproved = true
                safetyHoldCard.visibility = View.GONE
                pendingSafetyLatch?.countDown()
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
                pendingSafetyApproved = false
                safetyHoldCard.visibility = View.GONE
                pendingSafetyLatch?.countDown()
            }
        }
        confirmRow.addView(safetyConfirmBtn, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginEnd = px(8) })
        confirmRow.addView(safetyCancelBtn, LinearLayout.LayoutParams(0, px(44), 1f))
        safetyHoldCard.addView(safetyHoldMessage)
        safetyHoldCard.addView(confirmRow)
        col.addView(safetyHoldCard, matchWrapBottom(px(12)))

        // Live Trace Log Card
        val traceCard = card(px(14))
        traceCard.addView(sectionLabel("Live Step & Thought Trace"))
        logView = TextView(this).apply {
            text = "Ready. Payment Shield protects PhonePe, GPay, Paytm, HDFC, SBI, ICICI & more."
            setTextColor(Color.parseColor("#D4CDC6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, px(6), 0, 0)
        }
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
        if (!hasAudioPermission()) {
            pocketModeSwitch.isChecked = false
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        runCatching {
            val intent = Intent(this, AagnaVoiceService::class.java)
            ContextCompat.startForegroundService(this, intent)
            appendLog("Pocket Mode & Wake-Word service started.")
        }.onFailure { e ->
            pocketModeSwitch.isChecked = false
            appendLog("Could not start Pocket Mode service: ${e.message}")
        }
    }

    private fun stopPocketModeService() {
        runCatching {
            stopService(Intent(this, AagnaVoiceService::class.java))
            appendLog("Pocket Mode service stopped.")
        }
    }

    private fun runGoal(goal: String) {
        if (!isRunningGoal.compareAndSet(false, true)) {
            appendLog("Already running a goal — tap Stop first.")
            return
        }
        activeCancelled.set(false)
        ttsClient.bargeInCancel()
        val key = apiKeyInput.text.toString().trim()
        if (key.isNotEmpty()) {
            memoryStore.setSarvamApiKey(key)
        }
        refreshStatus()
        appendLog("\n> $goal")

        executor.execute {
            try {
                // 1. Sub-50ms local fast-path router (0 LLM calls).
                val fastRoute = LocalFastRouter.tryRoute(this, goal)
                if (fastRoute is FastRoute.Handled) {
                    runOnUiThread { appendLog("  [FastRouter] ${fastRoute.message}") }
                    speakReply(fastRoute.message)
                    distillMemory(goal, fastRoute.message)
                    return@execute
                }

                // 2. Full MobileRun Manager/Executor loop with Prism safety gate.
                val loop = MobileRunLoop(
                    driver = PortalBridgeDriver(portalBridge),
                    manager = SarvamManagerClient(apiClient),
                    executor = SarvamExecutorClient(apiClient),
                    safetyGate = PrismSafetyGate(apiClient),
                    appCards = appCards,
                    callbacks = object : LoopCallbacks {
                        override fun onStep(step: Int, subgoal: String, action: AgentAction, result: ActionResult) {
                            runOnUiThread {
                                appendLog("  [$step] ${action.name}: ${result.message}")
                            }
                        }

                        override fun onStatus(status: String) {
                            runOnUiThread { appendLog("  • $status") }
                        }

                        override fun requestUserConfirmation(decision: SafetyDecision, actionSummary: String): Boolean {
                            return awaitInlineConfirmation(decision, actionSummary)
                        }
                    },
                    cancelled = activeCancelled
                )

                val result = loop.run(goal)
                runOnUiThread {
                    appendLog("=> (${result.stopReason}, ${result.stepsExecuted} steps) ${result.message}")
                }
                speakReply(result.message)
                distillMemory(goal, result.message)
            } catch (e: Exception) {
                runOnUiThread { appendLog("=> Error: ${e.message ?: "unknown failure"}") }
            } finally {
                isRunningGoal.set(false)
            }
        }
    }

    private fun awaitInlineConfirmation(decision: SafetyDecision, actionSummary: String): Boolean {
        val latch = CountDownLatch(1)
        pendingSafetyApproved = false
        pendingSafetyLatch = latch

        runOnUiThread {
            val riskText = String.format(Locale.US, "%.2f", decision.riskScore)
            safetyHoldMessage.text =
                "$actionSummary\n${decision.reason}\nCategory: ${decision.category} (risk $riskText)"
            safetyHoldCard.visibility = View.VISIBLE
        }

        val answered = try {
            latch.await(SAFETY_CONFIRM_TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }

        pendingSafetyLatch = null
        runOnUiThread { safetyHoldCard.visibility = View.GONE }
        // Fail-closed: timeout or interruption always denies the action.
        return answered && pendingSafetyApproved
    }

    private fun speakReply(text: String) {
        if (text.isBlank() || resolveApiKey().isEmpty()) return
        val epoch = uiTurnEpoch.incrementAndGet()
        ttsClient.speak(text = text, turnEpoch = epoch)
    }

    private fun distillMemory(userTurn: String, assistantTurn: String) {
        if (memoryStore.isIncognito() || resolveApiKey().isEmpty()) return
        companionClient.distillMemoryAsync(userTurn, assistantTurn) { categoryRaw, fact ->
            val cat = when (categoryRaw.lowercase(Locale.ROOT)) {
                "identity" -> MemoryCategory.IDENTITY
                "contact", "people" -> MemoryCategory.PEOPLE
                "goal", "goals" -> MemoryCategory.GOALS
                "preference", "preferences", "routine" -> MemoryCategory.PREFERENCES
                else -> MemoryCategory.EPISODIC
            }
            memoryStore.addFact(cat, fact)
        }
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

    private fun appendLog(line: String) {
        logView.text = "${logView.text}\n$line".takeLast(3200)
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
        activeCancelled.set(true)
        pendingSafetyApproved = false
        pendingSafetyLatch?.countDown()
        sttClient.release()
        ttsClient.release()
        companionClient.shutdown()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQ_RECORD_AUDIO = 101
        private const val SAFETY_CONFIRM_TIMEOUT_SEC = 25L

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
