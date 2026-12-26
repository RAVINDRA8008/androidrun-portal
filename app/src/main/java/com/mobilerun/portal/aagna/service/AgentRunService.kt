package com.mobilerun.portal.aagna.service

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.aagna.AagnaAgentActivity
import com.mobilerun.portal.aagna.bridge.*
import com.mobilerun.portal.aagna.memory.EncryptedMemoryStore
import com.mobilerun.portal.aagna.mobilerun.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A user-started task owns one worker. Never replay a command after process death. */
class AgentRunService : Service(), LoopCallbacks {
    companion object {
        const val UPDATE = "com.mobilerun.portal.aagna.UPDATE"
        private const val CONTROL = "com.mobilerun.portal.aagna.CONTROL"
        private const val RUN = "aagna_run"
        private const val ASK = "aagna_safety_channel"
        private const val RUN_ID = 4200
        private const val ASK_ID = 4201
        @Volatile var running = false
            private set
        @Volatile var lastStatus = ""
            private set
        @Volatile var question: Pair<String, String>? = null
            private set

        fun start(context: Context, goal: String) {
            ContextCompat.startForegroundService(context,
                Intent(context, AgentRunService::class.java).putExtra("goal", goal))
        }

        private fun control(context: Context, token: String, choice: String) =
            Intent(CONTROL).setPackage(context.packageName).putExtra("token", token).putExtra("choice", choice)

        fun answer(context: Context, token: String, approved: Boolean) {
            context.sendBroadcast(control(context, token, if (approved) "approve" else "deny"))
        }

        fun stop(context: Context) {
            context.sendBroadcast(control(context, "", "stop"))
        }
    }

    private var deep = false
    private var started = 0L
    private fun trace(event: String) {
        if (!deep) return
        val line = "+${android.os.SystemClock.elapsedRealtime()-started}ms  $event"
        android.util.Log.i("AagnaDeep", line)
        runCatching { java.io.File(filesDir, "deep-task.log").appendText(line + "\n") }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val cancelled = AtomicBoolean()
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val http by lazy { SarvamApiClient.defaultHttpClient() }
    @Volatile private var remoteActive = false
    private var latestStart = 0
    private var runToken = ""
    private var latch: CountDownLatch? = null
    private var accepted = false
    private var destroyed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val token = intent.getStringExtra("token") ?: return
            when (intent.getStringExtra("choice")) {
                "stop" -> if (token.isEmpty() || token == runToken) {
                    cancelled.set(true)
                    if (remoteActive) http.dispatcher.cancelAll()
                    resolve(false)
                    onStatus("Stopping…")
                }
                "approve", "deny" -> if (token == question?.first) {
                    resolve(intent.getStringExtra("choice") == "approve" &&
                        !getSystemService(KeyguardManager::class.java).isDeviceLocked)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(RUN, "Agent activity", NotificationManager.IMPORTANCE_LOW))
        notifications.createNotificationChannel(NotificationChannel(ASK, "Aagna Safety Confirmations", NotificationManager.IMPORTANCE_HIGH))
        ContextCompat.registerReceiver(this, receiver, IntentFilter(CONTROL), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun button(token: String, choice: String) = PendingIntent.getBroadcast(
        this, (token + choice).hashCode(), control(this, token, choice),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun notice(channel: String, title: String, text: String) =
        NotificationCompat.Builder(this, channel).setSmallIcon(R.mipmap.ic_launcher)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentTitle(title)
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, AagnaAgentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)

    private fun progress(text: String) = notice(RUN, "Aagna is working", text)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setOngoing(true).addAction(0, "Stop", button(runToken, "stop")).build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        if (running) return START_NOT_STICKY
        val goal = intent?.getStringExtra("goal")?.trim().orEmpty()
        if (goal.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runToken = UUID.randomUUID().toString()
        cancelled.set(false)
        ServiceCompat.startForeground(this, RUN_ID, progress("Starting…"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        running = true
        notifications.cancel(4202)
        worker.execute {
            val result = try {
                deep = goal.startsWith("deep task ", true)
                if (deep) {
                    started = android.os.SystemClock.elapsedRealtime()
                    java.io.File(filesDir, "deep-task.log").writeText("")
                    trace("START MobileRun")
                }
                runGoal(if (deep) goal.drop(10).trim() else goal)
            } catch (e: Exception) {
                LoopResult(false, e.message?.take(180) ?: "Agent interrupted", 0, "error")
            }
            trace("END ${result.stopReason} success=${result.success && !cancelled.get()}")
            main.post {
                if (destroyed) return@post
                val message = if (cancelled.get()) "Stopped" else result.message
                running = false
                update(message)
                stopForeground(STOP_FOREGROUND_REMOVE)
                notifications.notify(4202, notice(RUN,
                    if (result.success && !cancelled.get()) "Aagna finished" else "Aagna stopped",
                    message).setAutoCancel(true).build())
                stopSelf(latestStart)
            }
        }
        return START_NOT_STICKY
    }

    private fun runGoal(goal: String): LoopResult {
        val bridge = PortalBridge(this)
        val driver = PortalBridgeDriver(bridge)
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            return LoopResult(false, "Unlock the phone before starting a task.", 0, "locked")
        }
        val local = LocalAgent(this, driver, cancelled, this)
        val simple = FunctionGemma.supports(goal)
        if (simple) {
            onStatus("FunctionGemma • CPU")
            val prediction = FunctionGemma.predict(this, goal) { trace(it); onStatus(it) }
            if (prediction != null) {
                trace("Validated ${prediction.name}")
                return local.execute(goal, listOf(prediction))
            }
            if (deep && goal == "open Wi-Fi settings") return LoopResult(false, "No validated CPU prediction", 0, "no_prediction")
        }
        if (!deep) local.run(goal)?.let { return it }
        if (cancelled.get()) return LoopResult(false, "Stopped", 0, "cancelled")
        val key = EncryptedMemoryStore(this).getSarvamApiKey()
        if (key.isBlank()) return LoopResult(false, "This task needs a Sarvam key.", 0, "missing_key")
        onStatus("Complex task • Sarvam planning")
        remoteActive = true
        val api = SarvamApiClient(apiKeyProvider = { key }, client = http, sleeper = { delay ->
            if (cancelled.get()) throw InterruptedException("Stopped")
            Thread.sleep(delay)
            if (cancelled.get()) throw InterruptedException("Stopped")
        })
        val audit = DeepTrace(driver, ::trace)
        val outcome = MobileRunLoop(if (deep) audit else driver, SarvamManagerClient(api), SarvamExecutorClient(api),
            PrismSafetyGate(api), AppCardRepository.loadFromAssets(this), callbacks = this,
            cancelled = cancelled).run(goal)
        return outcome
    }

    private fun update(text: String) {
        lastStatus = text
        sendBroadcast(Intent(UPDATE).setPackage(packageName))
    }

    override fun onStatus(status: String) {
        if (status.startsWith("Returned to earlier")) trace("CYCLE previous route excluded")
        main.post {
            if (!destroyed && running) {
                update(status)
                notifications.notify(RUN_ID, progress(status))
            }
        }
    }

    override fun onStep(step: Int, subgoal: String, action: AgentAction, result: ActionResult) {
        trace("STEP $step ${action.name} " + if (result.success) "PASS" else "FAIL")
        onStatus("Step $step • ${action.name} • ${result.message.take(120)}")
    }

    private fun resolve(allow: Boolean) {
        val waiting = latch ?: return
        latch = null
        accepted = allow
        question = null
        notifications.cancel(ASK_ID)
        update(if (allow) "Approved. Checking screen…" else "Action declined")
        waiting.countDown()
    }

    override fun requestUserConfirmation(decision: SafetyDecision, actionSummary: String): Boolean {
        if (cancelled.get()) return false
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled() ||
            notifications.getNotificationChannel(ASK).importance == NotificationManager.IMPORTANCE_NONE) {
            error("Enable Aagna Safety Confirmations in Android settings to approve this step.")
        }
        trace("APPROVAL ${decision.category}")
        val waiting = CountDownLatch(1)
        val id = UUID.randomUUID().toString()
        val text = "$actionSummary\n${decision.reason}"
        main.post {
            if (destroyed || cancelled.get()) {
                waiting.countDown()
                return@post
            }
            accepted = false
            latch = waiting
            question = id to text
            update("Approval needed • $text")
            notifications.notify(ASK_ID, notice(ASK, "Approve this action?", text)
                .setOngoing(true).setTimeoutAfter(60000).setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(0, "Confirm", button(id, "approve"))
                .addAction(0, "Cancel", button(id, "deny")).build())
        }
        if (!waiting.await(60, TimeUnit.SECONDS)) {
            main.post { if (latch === waiting) resolve(false) }
            return false
        }
        trace("DECISION accepted=$accepted")
        return accepted && !cancelled.get()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        destroyed = true
        cancelled.set(true)
        resolve(false)
        unregisterReceiver(receiver)
        if (remoteActive) http.dispatcher.cancelAll()
        worker.shutdownNow()
        running = false
        super.onDestroy()
    }
}
