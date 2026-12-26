package com.mobilerun.portal.aagna.service

import android.Manifest
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.KeyguardManager
import android.os.Handler
import android.os.SystemClock
import com.mobilerun.portal.aagna.memory.EncryptedMemoryStore
import com.mobilerun.portal.aagna.mobilerun.SarvamApiClient
import com.mobilerun.portal.aagna.mobilerun.SarvamCompanionClient
import com.mobilerun.portal.aagna.voice.ExpressiveSpeaker
import com.mobilerun.portal.aagna.voice.VoiceTurns
import com.mobilerun.portal.aagna.wakeword.WakeWordMatcher
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.aagna.AagnaAgentActivity
import com.mobilerun.portal.aagna.wakeword.WakeWordAndPocketGuard

/**
 * Foreground voice service hosting wake-word detection and pocket-mode suppression.
 *
 * Hard safety rules:
 * - Never started from BOOT_COMPLETED.
 * - Never calls startForeground unless RECORD_AUDIO permission is granted.
 * - Uses START_NOT_STICKY and wraps startForeground in runCatching for API 34+ safety.
 */
class AagnaVoiceService : Service() {

    companion object {
        const val VOICE_STATE = "com.mobilerun.portal.aagna.VOICE_STATE"
        @Volatile var mood = "Ready"
            private set
        const val ACTION_START = "com.mobilerun.portal.aagna.START_VOICE"
        const val ACTION_STOP = "com.mobilerun.portal.aagna.STOP_VOICE"
        const val ACTION_WAKE_WORD = "com.mobilerun.portal.aagna.WAKE_WORD"
        const val EXTRA_COMMAND = "command"
        private const val EXTRA_WAKE_ID = "wake_id"

        // Broadcast, direct launch and notification all deliver the same utterance.
        // Both issuance and consumption run on the main thread.
        fun consumeCommand(context: Context, intent: Intent): String? {
            val id = intent.getStringExtra(EXTRA_WAKE_ID) ?: return null
            val prefs = context.getSharedPreferences("aagna_wake", Context.MODE_PRIVATE)
            if (prefs.getString(EXTRA_WAKE_ID, null) != id) return null
            prefs.edit().remove(EXTRA_WAKE_ID).apply()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(WAKE_NOTIFICATION_ID)
            return intent.getStringExtra(EXTRA_COMMAND)?.trim()?.takeIf { it.isNotEmpty() }
        }
        const val CHANNEL_ID = "aagna_voice_fgs_channel"
        const val NOTIFICATION_ID = 4101
        const val WAKE_CHANNEL_ID = "aagna_wake_channel"
        const val WAKE_NOTIFICATION_ID = 4102

        @Volatile
        var isRunning: Boolean = false

        fun startIfPermitted(context: Context): Boolean {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false

            val intent = Intent(context, AagnaVoiceService::class.java).apply {
                action = ACTION_START
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AagnaVoiceService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }
        }
    }

    private val main = Handler(android.os.Looper.getMainLooper())
    private val store by lazy { EncryptedMemoryStore(this) }
    private val speaker by lazy { ExpressiveSpeaker(this) { store.getSarvamApiKey() } }
    private val chat by lazy { SarvamCompanionClient(SarvamApiClient({ store.getSarvamApiKey() })) }
    private val history = mutableListOf<Pair<String,String>>()
    private var chatCall: okhttp3.Call? = null
    private var until = 0L
    private var questionToken: String? = null
    private var challenge = 0
    private var listeningForCode = false
    private var wasRunning = false
    private var registered = false
    private var wakeWordGuard: WakeWordAndPocketGuard? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPermission) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildNotification()

        val fgsType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            else -> 0
        }

        val started = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        }.getOrDefault(false)

        if (!started) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        if (!registered) {
            registered = true
            ContextCompat.registerReceiver(this, updates, IntentFilter(AgentRunService.UPDATE), ContextCompat.RECEIVER_NOT_EXPORTED)
            startWakeWordGuard()
            say("Hi, I'm Aagna! What shall we do?", true)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        if (registered) unregisterReceiver(updates)
        chatCall?.cancel()
        chat.shutdown()
        speaker.release()
        showMood("Ready")
        runCatching { wakeWordGuard?.release() }
        wakeWordGuard = null
        super.onDestroy()
    }

    private fun startWakeWordGuard() {
        if (wakeWordGuard != null) return
        runCatching {
            val guard = WakeWordAndPocketGuard(
                context = applicationContext,
                onWakeWordDetected = { _, cmd -> respond(cmd) },
                onUtterance = ::hear
            )
            wakeWordGuard = guard
            guard.start()
        }
    }

    private fun showMood(value: String) {
        mood = value
        sendBroadcast(Intent(VOICE_STATE).setPackage(packageName))
    }

    private fun say(text: String, expressive: Boolean = false, after: () -> Unit = {}) {
        if (!isRunning || getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        showMood(if (questionToken == null) "Speaking" else "Approval")
        wakeWordGuard?.setSpeaking(true)
        speaker.speak(text, expressive) {
            if (isRunning) {
                wakeWordGuard?.setSpeaking(false)
                until = SystemClock.elapsedRealtime() + 20000
                showMood("Listening")
                after()
            }
        }
    }

    private val updates = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val q = AgentRunService.question
            if (q != null && q.first != questionToken) {
                questionToken = q.first
                listeningForCode = false
                challenge = java.security.SecureRandom().nextInt(90) + 10
                val summary = q.second.substringBeforeLast('\n').take(225)
                say("May I do this? $summary. The number is $challenge. Say approve followed by the number, or say cancel.") {
                    listeningForCode = AgentRunService.question?.first == q.first
                }
            } else if (q == null) {
                listeningForCode = false
                questionToken = null
                if (!AgentRunService.running && wasRunning) {
                    say(AgentRunService.lastStatus.take(240).ifBlank { "Task finished." },
                        AgentRunService.lastStatus.startsWith("Completed"))
                } else if (AgentRunService.running) showMood("Working")
            }
            wasRunning = AgentRunService.running
        }
    }

    private fun hear(raw: String): Boolean {
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked) return true
        val text = VoiceTurns.clean(raw)
        val q = AgentRunService.question
        if (q != null) {
            if (q.first == questionToken && listeningForCode) {
                VoiceTurns.approval(text, challenge)?.let {
                    listeningForCode = false
                    AgentRunService.answer(this, q.first, it)
                }
            }
            return true
        }
        if (text in setOf("stop listening", "goodbye aagna")) { stopSelf(); return true }
        if (AgentRunService.running) {
            if (text in setOf("cancel", "stop", "stop task", "cancel task")) AgentRunService.stop(this)
            return true
        }
        if (SystemClock.elapsedRealtime() > until) return false
        respond(if (WakeWordMatcher.isWakeWordMatch(raw)) WakeWordMatcher.stripWakeWord(raw) else raw)
        return true
    }

    private fun respond(raw: String) {
        if (!isRunning || getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val cmd = raw.trim()
        val text = VoiceTurns.clean(cmd)
        if (text.isBlank() || text in setOf("hi","hello","hey")) return say("I'm here. What can I help with?", true)
        if (text in setOf("cancel","stop","no","yes","thanks","thank you")) {
            until = 0
            showMood("Ready")
            return
        }
        chatCall?.cancel()
        showMood("Thinking")
        if (VoiceTurns.isChat(text)) {
            chatCall = runCatching {
                chat.streamChatReply(cmd, "", history.takeLast(8), {}, { reply ->
                    main.post {
                        if (isRunning && !AgentRunService.running && AgentRunService.question == null) {
                            history.add("user" to cmd)
                            history.add("assistant" to reply)
                            while (history.size > 8) history.removeAt(0)
                            say(reply)
                        }
                    }
                }, { main.post { if (!AgentRunService.running) say("I couldn't reach the conversation service.") } })
            }.getOrElse { say("I couldn't connect."); null }
        } else {
            until = 0
            runCatching { AgentRunService.start(this, cmd) }.onFailure { handleWakeWord(cmd) }
        }
    }

    private fun handleWakeWord(trailingCommand: String) {
        val id = java.util.UUID.randomUUID().toString()
        getSharedPreferences("aagna_wake", Context.MODE_PRIVATE).edit()
            .putString(EXTRA_WAKE_ID, id).apply()
        val broadcast = Intent(ACTION_WAKE_WORD).apply {
            setPackage(packageName)
            putExtra(EXTRA_WAKE_ID, id)
            putExtra(EXTRA_COMMAND, trailingCommand)
        }

        // Post a high-priority heads-up notification carrying EXTRA_COMMAND so
        // Android 10-16 Background Activity Launch restrictions never silently drop it.
        ensureWakeNotificationChannel()
        val openIntent = Intent(this, AagnaAgentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (trailingCommand.isNotBlank()) {
                putExtra(EXTRA_WAKE_ID, id)
                putExtra(EXTRA_COMMAND, trailingCommand)
            }
        }
        val openPending = PendingIntent.getActivity(
            this,
            WAKE_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val contentText = if (trailingCommand.isNotBlank()) {
            "Tap to run: $trailingCommand"
        } else {
            "Tap to open Aagna and speak your command."
        }
        val wakeNotification = NotificationCompat.Builder(this, WAKE_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Hey Aagna detected")
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()

        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(WAKE_NOTIFICATION_ID, wakeNotification)
        }

        // Give an existing runner first chance without pulling it over the target app.
        if (trailingCommand.isNotBlank()) sendBroadcast(broadcast)
        android.os.Handler(mainLooper).postDelayed({
            if (getSharedPreferences("aagna_wake", Context.MODE_PRIVATE)
                    .getString(EXTRA_WAKE_ID, null) == id) {
                runCatching { startActivity(openIntent) }
            }
        }, 350L)
    }

    private fun ensureWakeNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (manager.getNotificationChannel(WAKE_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    WAKE_CHANNEL_ID,
                    "Aagna Wake Word Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when the Aagna wake word is detected."
                    setShowBadge(true)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Aagna Voice Assistant",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Hands-free wake-word listening for Aagna."
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, AagnaAgentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AagnaVoiceService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Aagna listening")
            .setContentText("Say Hey Aagna. Say stop listening to exit.")
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
