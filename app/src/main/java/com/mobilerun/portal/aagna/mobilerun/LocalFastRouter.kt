package com.mobilerun.portal.aagna.mobilerun

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import java.util.Locale

sealed class FastCommand {
    data class OpenApp(val appQuery: String) : FastCommand()
    data class Torch(val enabled: Boolean) : FastCommand()
    data class Volume(val direction: String) : FastCommand()
    data class Alarm(val hour: Int, val minute: Int, val label: String?) : FastCommand()
    data class Timer(val seconds: Int, val label: String?) : FastCommand()
    data class Navigate(val destination: String) : FastCommand()
    data class Dial(val target: String) : FastCommand()
}

sealed class FastRoute {
    data class Handled(val message: String) : FastRoute()
    data object NotMatched : FastRoute()
}

object LocalFastRouter {

    private val OPEN_APP_REGEX = Regex(
        "^(?:please\\s+)?(?:open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$",
        RegexOption.IGNORE_CASE
    )
    private val TORCH_ON_REGEX = Regex(
        "^(?:please\\s+)?(?:turn\\s+on|enable|switch\\s+on)\\s+(?:the\\s+)?(?:flashlight|torch|flash)(?:\\s+light)?$|" +
            "^(?:flashlight|torch)\\s+on$",
        RegexOption.IGNORE_CASE
    )
    private val TORCH_OFF_REGEX = Regex(
        "^(?:please\\s+)?(?:turn\\s+off|disable|switch\\s+off)\\s+(?:the\\s+)?(?:flashlight|torch|flash)(?:\\s+light)?$|" +
            "^(?:flashlight|torch)\\s+off$",
        RegexOption.IGNORE_CASE
    )
    private val VOLUME_REGEX = Regex(
        "^(?:please\\s+)?(?:volume\\s+(up|down|mute|unmute|max)|" +
            "(increase|raise|turn\\s+up)\\s+(?:the\\s+)?volume|" +
            "(decrease|lower|turn\\s+down)\\s+(?:the\\s+)?volume|" +
            "(mute|unmute)(?:\\s+(?:the\\s+)?(?:volume|phone|sound))?)$",
        RegexOption.IGNORE_CASE
    )
    private val ALARM_REGEX = Regex(
        "^(?:please\\s+)?set\\s+(?:an?\\s+)?alarm\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?(?:\\s+(?:called|labeled|for)\\s+(.+))?$",
        RegexOption.IGNORE_CASE
    )
    private val TIMER_REGEX = Regex(
        "^(?:please\\s+)?set\\s+(?:a\\s+)?timer\\s+for\\s+(\\d+)\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)(?:\\s+(?:called|labeled|for)\\s+(.+))?$",
        RegexOption.IGNORE_CASE
    )
    private val NAVIGATE_REGEX = Regex(
        "^(?:please\\s+)?(?:navigate\\s+to|directions\\s+to|take\\s+me\\s+to|route\\s+to)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val DIAL_REGEX = Regex(
        "^(?:please\\s+)?(?:call|dial)\\s+([+\\d][\\d\\s\\-()]{2,})$",
        RegexOption.IGNORE_CASE
    )

    private val COMPLEX_TASK_MARKERS = listOf(
        " and ",
        " then ",
        " to ",
        " for ",
        " message ",
        " send ",
        " search ",
        " find ",
        " watch ",
        " order ",
        " play ",
        " book ",
        " buy ",
        " reply ",
        " call ",
        " dial ",
        " check ",
        " get ",
        " look ",
        " type ",
        " put ",
        " ask ",
        " show ",
        " tell "
    )

    private val APP_ALIASES = linkedMapOf(
        "whatsapp" to "com.whatsapp",
        "youtube" to "com.google.android.youtube",
        "yt" to "com.google.android.youtube",
        "district" to "com.application.zomato.district",
        "zomato" to "com.application.zomato",
        "swiggy" to "in.swiggy.android",
        "blinkit" to "com.grofers.customerapp",
        "zepto" to "com.zeptoconsumerapp",
        "uber" to "com.ubercab",
        "ola" to "com.olacabs.customer",
        "rapido" to "com.rapido.passenger",
        "maps" to "com.google.android.apps.maps",
        "spotify" to "com.spotify.music",
        "instagram" to "com.instagram.android",
        "chrome" to "com.android.chrome",
        "settings" to "com.android.settings",
        "gmail" to "com.google.android.gm"
    )

    fun parseCommand(utterance: String): FastCommand? {
        val clean = utterance.trim().replace(Regex("[.!?]+$"), "").trim()
        if (clean.isEmpty()) return null

        TORCH_ON_REGEX.matchEntire(clean)?.let { return FastCommand.Torch(true) }
        TORCH_OFF_REGEX.matchEntire(clean)?.let { return FastCommand.Torch(false) }

        VOLUME_REGEX.matchEntire(clean)?.let { m ->
            val token = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.lowercase(Locale.ROOT)
            val direction = when (token) {
                "up", "increase", "raise", "turn up" -> "up"
                "down", "decrease", "lower", "turn down" -> "down"
                "mute" -> "mute"
                "unmute" -> "unmute"
                "max" -> "max"
                else -> return@let
            }
            return FastCommand.Volume(direction)
        }

        ALARM_REGEX.matchEntire(clean)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = if (m.groupValues[2].isNotEmpty()) {
                m.groupValues[2].toIntOrNull() ?: return null
            } else {
                0
            }
            val meridiem = m.groupValues[3].lowercase(Locale.ROOT).replace(".", "")
            if (minute !in 0..59) return null
            val hour24 = when (meridiem) {
                "am" -> {
                    if (rawHour !in 1..12) return null
                    if (rawHour == 12) 0 else rawHour
                }
                "pm" -> {
                    if (rawHour !in 1..12) return null
                    if (rawHour == 12) 12 else rawHour + 12
                }
                else -> {
                    if (rawHour !in 0..23) return null
                    rawHour
                }
            }
            val label = m.groupValues[4].trim().takeIf { it.isNotEmpty() }
            return FastCommand.Alarm(hour = hour24, minute = minute, label = label)
        }

        TIMER_REGEX.matchEntire(clean)?.let { m ->
            val amount = m.groupValues[1].toIntOrNull() ?: return null
            if (amount <= 0) return null
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            val seconds = when {
                unit.startsWith("h") -> amount * 3600
                unit.startsWith("m") -> amount * 60
                else -> amount
            }
            val label = m.groupValues[3].trim().takeIf { it.isNotEmpty() }
            return FastCommand.Timer(seconds = seconds, label = label)
        }

        DIAL_REGEX.matchEntire(clean)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.count { it.isDigit() } >= 3) {
                return FastCommand.Dial(target)
            }
        }

        NAVIGATE_REGEX.matchEntire(clean)?.let { m ->
            val destination = m.groupValues[1].trim()
            if (destination.isNotEmpty()) {
                return FastCommand.Navigate(destination)
            }
        }

        OPEN_APP_REGEX.matchEntire(clean)?.let { m ->
            val lower = " ${clean.lowercase(Locale.ROOT)} "
            if (COMPLEX_TASK_MARKERS.any { lower.contains(it) }) {
                return null
            }
            val appQuery = m.groupValues[1].trim()
            if (appQuery.isEmpty() || appQuery.contains(',')) {
                return null
            }
            if (appQuery.split(Regex("\\s+")).size > 3) {
                return null
            }
            return FastCommand.OpenApp(appQuery)
        }

        return null
    }

    fun tryRoute(context: Context, utterance: String): FastRoute {
        val cmd = parseCommand(utterance) ?: return FastRoute.NotMatched
        return when (cmd) {
            is FastCommand.OpenApp -> openAppExact(context, cmd.appQuery)
            is FastCommand.Torch -> setTorch(context, cmd.enabled)
            is FastCommand.Volume -> adjustVolume(context, cmd.direction)
            is FastCommand.Alarm -> setAlarm(context, cmd)
            is FastCommand.Timer -> setTimer(context, cmd)
            is FastCommand.Navigate -> navigate(context, cmd.destination)
            is FastCommand.Dial -> dial(context, cmd.target)
        }
    }

    private fun openAppExact(context: Context, appQuery: String): FastRoute {
        val pm = context.packageManager
        val q = appQuery.trim()
        val ql = q.lowercase(Locale.ROOT)
        val targetPkg = when {
            q.contains('.') && pm.getLaunchIntentForPackage(q) != null -> q
            APP_ALIASES.containsKey(ql) -> APP_ALIASES[ql]
            else -> findExactInstalledPackageByLabel(context, ql)
        } ?: return FastRoute.NotMatched

        val launch = pm.getLaunchIntentForPackage(targetPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return FastRoute.NotMatched

        return runCatching {
            context.startActivity(launch)
            FastRoute.Handled("Opened $targetPkg")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun findExactInstalledPackageByLabel(context: Context, queryLower: String): String? {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(intent, 0) }.getOrElse { emptyList() }
        for (ri in apps) {
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty() }
                .getOrDefault("")
                .trim()
                .lowercase(Locale.ROOT)
            if (label == queryLower) {
                return ri.activityInfo?.packageName
            }
        }
        return null
    }

    private fun setTorch(context: Context, enabled: Boolean): FastRoute {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return FastRoute.NotMatched
            cm.setTorchMode(cameraId, enabled)
            FastRoute.Handled(if (enabled) "Flashlight turned on" else "Flashlight turned off")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun adjustVolume(context: Context, direction: String): FastRoute {
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when (direction) {
                "up" -> am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_SHOW_UI
                )
                "down" -> am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                "mute" -> am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_MUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                "unmute" -> am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                "max" -> {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                }
                else -> return FastRoute.NotMatched
            }
            FastRoute.Handled("Volume updated: $direction")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun setAlarm(context: Context, cmd: FastCommand.Alarm): FastRoute {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, cmd.hour)
                putExtra(AlarmClock.EXTRA_MINUTES, cmd.minute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                cmd.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val timeStr = String.format(Locale.US, "%02d:%02d", cmd.hour, cmd.minute)
            FastRoute.Handled("Alarm set for $timeStr")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun setTimer(context: Context, cmd: FastCommand.Timer): FastRoute {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, cmd.seconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                cmd.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastRoute.Handled("Timer set for ${cmd.seconds} seconds")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun navigate(context: Context, destination: String): FastRoute {
        return runCatching {
            val uri = Uri.parse("google.navigation:q=${Uri.encode(destination)}")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastRoute.Handled("Opening navigation to $destination")
        }.getOrElse { FastRoute.NotMatched }
    }

    private fun dial(context: Context, target: String): FastRoute {
        return runCatching {
            val cleaned = target.replace(Regex("[^+\\d]"), "")
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleaned")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastRoute.Handled("Opening dialer for $cleaned")
        }.getOrElse { FastRoute.NotMatched }
    }
}
