package com.mobilerun.portal.aagna.service

import android.Manifest
import android.app.Notification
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
        const val ACTION_START = "com.mobilerun.portal.aagna.START_VOICE"
        const val ACTION_STOP = "com.mobilerun.portal.aagna.STOP_VOICE"
        const val ACTION_WAKE_WORD = "com.mobilerun.portal.aagna.WAKE_WORD"
        const val EXTRA_COMMAND = "command"
        const val CHANNEL_ID = "aagna_voice_fgs_channel"
        const val NOTIFICATION_ID = 4101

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
            stopSelf()
            return START_NOT_STICKY
        }

        startWakeWordGuard()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeWordGuard?.release() }
        wakeWordGuard = null
        super.onDestroy()
    }

    private fun startWakeWordGuard() {
        if (wakeWordGuard != null) return
        runCatching {
            val guard = WakeWordAndPocketGuard(
                context = applicationContext,
                onWakeWordDetected = { _, trailingCommand ->
                    handleWakeWord(trailingCommand)
                }
            )
            wakeWordGuard = guard
            guard.start()
        }
    }

    private fun handleWakeWord(trailingCommand: String) {
        val broadcast = Intent(ACTION_WAKE_WORD).apply {
            setPackage(packageName)
            putExtra(EXTRA_COMMAND, trailingCommand)
        }
        runCatching { sendBroadcast(broadcast) }

        val launch = Intent(this, AagnaAgentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (trailingCommand.isNotBlank()) {
                putExtra(EXTRA_COMMAND, trailingCommand)
            }
        }
        runCatching { startActivity(launch) }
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
            .setContentText("Say the wake word to start a voice command.")
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
