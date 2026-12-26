package com.mobilerun.portal.aagna.mobilerun

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import com.mobilerun.portal.aagna.bridge.*
import java.util.concurrent.atomic.AtomicBoolean

/** Small nearest-neighbour intent model. Only reversible navigation is eligible for fuzzy matching. */
object NavigationModel {
    private fun features(s: String) = " ${s.lowercase().trim()} ".windowed(3).toSet()
    private val examples = mapOf(
        "home" to listOf("home", "go home", "go to home screen", "show my home screen", "take me home"),
        "back" to listOf("back", "go back", "go back one screen", "previous screen"),
        "recents" to listOf("recents", "recent apps", "show recent apps", "open recent apps")
    ).flatMap { (label, samples) -> samples.map { features(it) to label } }

    fun predict(input: String): String? {
        val text = input.trim().removePrefix("please ")
        if (Regex("""(?i)\b(no|not|never|don't|and|then|without|except|after|before|stop|cancel)\b""").containsMatchIn(text)) return null
        val query = features(text)
        val best = examples.map { (sample, label) ->
            (2.0 * sample.intersect(query).size / (sample.size + query.size)) to label
        }.maxByOrNull { it.first }
        return best?.takeIf { it.first >= 0.88 }?.second
    }
}

class LocalAgent(private val context: Context, private val driver: DeviceDriver,
    private val cancelled: AtomicBoolean, private val callbacks: LoopCallbacks) {
    private val chain = Regex("""(?i)\s+(?:and then|then|and)\s+""")

    /** Resolve the entire command before doing anything. Never replay a partial run via the cloud. */
    fun run(goal: String): LoopResult? {
        val cmd = LocalFastRouter.parseCommand(goal)
        if (cmd is FastCommand.Volume || cmd is FastCommand.Torch) return deviceSetting(goal, cmd)
        if (cmd != null && cmd !is FastCommand.OpenApp && !chain.containsMatchIn(goal)) {
            return localIntent(goal, cmd)
        }
        val actions = run {
            val parts = goal.split(chain)
            if (parts.size > 10) return null
            parts.map { part ->
                val key = NavigationModel.predict(part)
                if (key != null) AgentAction.Key(key) else {
                    val open = LocalFastRouter.parseCommand(part) as? FastCommand.OpenApp ?: return null
                    AgentAction.StartApp(LocalFastRouter.exactPackage(context, open.appQuery) ?: return null)
                }
            }
        }
        return execute(goal, actions)
    }

    fun execute(goal: String, actions: List<AgentAction>): LoopResult {
        callbacks.onStatus("Local • ${actions.size} steps")
        for ((i, action) in actions.withIndex()) {
            val before = driver.observeScreen() ?: return LoopResult(false, "Enable Portal accessibility first", i, "no_screen")
            if (before.blockedBySecureScreen) return LoopResult(false, "Protected screen", i, "secure_screen")
            if (cancelled.get()) return LoopResult(false, "Stopped", i, "cancelled")
            if (action is AgentAction.StartApp && before.packageName == action.appId) continue
            val home = if (action is AgentAction.Key && action.nameOrCode == "home") {
                context.packageManager.resolveActivity(
                    android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            } else null
            if (home != null && before.packageName == home && !before.keyboardVisible) continue
            val dispatch = driver.execute(action)
            val after = ActionVerification.observe(driver, action, dispatch, before, cancelled, Thread::sleep)
            var ok = after != null && ActionVerification.matches(action, dispatch, before, after)
            if (home != null && ok) ok = after?.packageName == home
            val message = when {
                !dispatch.success -> dispatch.message
                !ok -> "Could not verify ${action.name}. Stopped without repeating it."
                else -> "Verified ${after?.appName} • ${action.name}"
            }
            callbacks.onStep(i + 1, goal, action, dispatch.copy(success = ok, message = message))
            if (!ok) return LoopResult(false, message, i + 1, "unverified")
        }
        return LoopResult(true, "Completed ${actions.size} local steps", actions.size, "completed")
    }

    private fun localIntent(goal: String, cmd: FastCommand): LoopResult {
        val before = driver.observeScreen() ?: return LoopResult(false, "Enable Portal accessibility first", 0, "no_screen")
        if (before.blockedBySecureScreen) return LoopResult(false, "Protected screen", 0, "secure_screen")
        if (cancelled.get()) return LoopResult(false, "Stopped", 0, "cancelled")
        // ACTION_DIAL only prepares the number. It cannot place a call.
        val sent = LocalFastRouter.tryRoute(context, goal)
        if (sent !is FastRoute.Handled) return LoopResult(false, "No handler for this command", 0, "unavailable")
        repeat(12) {
            Thread.sleep(250)
            if (cancelled.get()) return LoopResult(false, "Stopped", 1, "cancelled")
            val screen = driver.observeScreen() ?: return@repeat
            if (screen.blockedBySecureScreen) return LoopResult(false, "Protected screen", 1, "secure_screen")
            val labels = screen.elements.map { it.displayLabel }
            val seen = when (cmd) {
                is FastCommand.Alarm -> {
                    val next = context.getSystemService(android.app.AlarmManager::class.java).nextAlarmClock
                    next != null && java.util.Calendar.getInstance().apply { timeInMillis = next.triggerTime }.let {
                        it.get(java.util.Calendar.HOUR_OF_DAY) == cmd.hour && it.get(java.util.Calendar.MINUTE) == cmd.minute
                    }
                }
                is FastCommand.Timer -> screen.packageName.contains("clock", true) && labels.any { label ->
                    val numbers = label.split(':').mapNotNull { it.trim().toIntOrNull() }
                    numbers.size in 2..3 && numbers.fold(0) { total, n -> total * 60 + n } in (cmd.seconds - 5)..cmd.seconds
                }
                is FastCommand.Navigate -> screen.packageName == "com.google.android.apps.maps" &&
                    labels.any { it.contains(cmd.destination, true) }
                is FastCommand.Dial -> labels.any { it.filter(Char::isDigit) == cmd.target.filter(Char::isDigit) }
                else -> false
            }
            if (seen) return LoopResult(true, sent.message, 1, "completed")
        }
        return LoopResult(false, "Request sent but outcome unverified. Check before retrying.", 1, "unverified")
    }

    private fun deviceSetting(goal: String, cmd: FastCommand): LoopResult {
        val audio = context.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val old = audio.getStreamVolume(stream)
        if (cancelled.get()) return LoopResult(false, "Stopped", 0, "cancelled")
        val result = LocalFastRouter.tryRoute(context, goal)
        val volume = audio.getStreamVolume(stream)
        val ok = result is FastRoute.Handled && when ((cmd as? FastCommand.Volume)?.direction) {
            "up" -> volume > old || volume == audio.getStreamMaxVolume(stream)
            "down" -> volume < old || volume == 0
            "max" -> volume == audio.getStreamMaxVolume(stream)
            "mute" -> audio.isStreamMute(stream)
            "unmute" -> !audio.isStreamMute(stream)
            else -> cmd is FastCommand.Torch
        }
        return if (ok) LoopResult(true, (result as FastRoute.Handled).message, 1, "completed")
            else LoopResult(false, "Could not verify device setting", 1, "unverified")
    }
}
