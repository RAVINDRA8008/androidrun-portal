package com.mobilerun.portal.aagna.mobilerun

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litertlm.*
import com.mobilerun.portal.aagna.bridge.AgentAction
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Tool declarations provide schemas only. The model cannot dispatch Android actions. */
class NavigationTools : ToolSet {
    @Tool(description = "Opens the Wi-Fi settings.")
    fun open_wifi_settings() = "wifi"
    @Tool(description = "Open an installed app by its exact display name")
    fun open_app(@ToolParam(description = "App display name") app_name: String) = app_name
    @Tool(description = "Go to the Android home screen")
    fun go_home() = "home"
    @Tool(description = "Go back one screen")
    fun go_back() = "back"
    @Tool(description = "Display recent apps")
    fun show_recents() = "recents"
    @Tool(description = "Hand off anything else, including multi-step tasks, to the planner")
    fun plan_task() = "defer"
}

object FunctionGemma {
    private val settings = Regex("""(?i)^(?:please )?(?:open|show|go to|bring up) (?:the |my )?wi[- ]?fi settings[.!?]?$""")
    fun supports(goal: String) = settings.matches(goal.trim()) ||
        NavigationModel.predict(goal.lowercase()) != null ||
        LocalFastRouter.parseCommand(goal) is FastCommand.OpenApp
    private var engine: Engine? = null
    private val cleanup = Executors.newSingleThreadScheduledExecutor()
    private var expiration: java.util.concurrent.ScheduledFuture<*>? = null
    private val tools by lazy { listOf(tool(NavigationTools())) }

    @Synchronized fun predict(context: Context, goal: String, report: (String) -> Unit): AgentAction? {
        val file = File(context.filesDir, "functiongemma.litertlm")
        if (file.length() != 288964608L) { report("Model missing or incomplete"); return null }
        expiration?.cancel(false)
        val start = SystemClock.elapsedRealtime()
        try {
            val runtime = engine ?: Engine(EngineConfig(modelPath = file.absolutePath,
                backend = Backend.CPU(2), maxNumTokens = 1024, cacheDir = context.cacheDir.absolutePath)).also {
                it.initialize()
                engine = it
            }
            val ready = SystemClock.elapsedRealtime()
            val config = ConversationConfig(
                systemInstruction = Contents.of("You are a model that can do function calling with the following functions"),
                tools = tools, samplerConfig = SamplerConfig(1, 1.0, 0.1), automaticToolCalling = false)
            val reply = runtime.createConversation(config).use { it.sendMessage(goal) }
            val call = reply.toolCalls.singleOrNull()
            val raw = reply.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }.trim()
            val name = call?.name ?: if (reply.toolCalls.isEmpty()) parseCall(raw) else null
            report("CPU 2 threads • init " + (ready-start) + " ms • inference " +
                (SystemClock.elapsedRealtime()-ready) + " ms • " + (name ?: "calls=${reply.toolCalls.size} text=${raw.length}"))
            if (name == null) {
                if (goal == "open Wi-Fi settings" || goal == "go home") report("TEST output: " + raw.take(125))
                return null
            }
            return validate(goal, name, call?.arguments?.get("app_name") as? String) {
                LocalFastRouter.exactPackage(context,it)
            }
        } catch (e: Exception) {
            report("CPU unavailable: " + e.javaClass.simpleName)
            android.util.Log.w("AagnaCPU",e.javaClass.simpleName + " " + e.message?.take(140))
            return null
        } catch (e: LinkageError) {
            report("Runtime unavailable: " + e.javaClass.simpleName)
            return null
        } finally {
            expiration = cleanup.schedule({ synchronized(this) {
                engine?.close()
                engine = null
            } }, 60, TimeUnit.SECONDS)
        }
    }

    fun parseCall(raw: String): String? =
        Regex("""(?:<start_function_call>)?call:(\w+)\{\}(?:<end_function_call>)?""")
            .matchEntire(raw)?.groupValues?.get(1)

    fun validate(goal: String, name: String, argument: String?, resolve: (String)->String?): AgentAction? {
        val text = goal.lowercase().trim().trimEnd('.', '!', '?')
        if (Regex("""\b(don't|never|not|except|and|then|before|after|without|cancel|stop)\b""").containsMatchIn(text)) return null
        if (name == "open_wifi_settings" && settings.matches(text))
            return AgentAction.StartApp(android.provider.Settings.ACTION_WIFI_SETTINGS)
        if (name == "open_app") {
            val app = argument?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!text.contains(app,true)) return null
            val parsed = LocalFastRouter.parseCommand(text) as? FastCommand.OpenApp ?: return null
            if (!parsed.appQuery.equals(app,true)) return null
            return resolve(app)?.let { AgentAction.StartApp(it) }
        }
        val key = when (name) {
            "go_home" -> "home"
            "go_back" -> "back"
            "show_recents" -> "recents"
            else -> return null
        }
        return if (NavigationModel.predict(text) == key) AgentAction.Key(key) else null
    }
}
