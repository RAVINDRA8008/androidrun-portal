package com.mobilerun.portal.aagna.mobilerun

import okhttp3.Call
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Conversational companion client using `sarvam-105b-conversations` for low-latency
 * voice replies, warm status updates during device automation, and background memory distillation.
 */
class SarvamCompanionClient(
    private val apiClient: SarvamApiClient,
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
) {

    companion object {
        const val MODEL = "sarvam-105b-conversations"
        const val CHAT_TEMPERATURE = 0.55
        const val CHAT_MAX_TOKENS = 180
        private const val STATUS_TEMPERATURE = 0.4
        private const val STATUS_MAX_TOKENS = 60
        private const val MEMORY_TEMPERATURE = 0.1
        private const val MEMORY_MAX_TOKENS = 200
    }

    fun streamChatReply(
        userMessage: String,
        memoryContext: String,
        history: List<Pair<String, String>>,
        onToken: (String) -> Unit,
        onDone: (String) -> Unit,
        onError: (SarvamApiException) -> Unit
    ): Call {
        val sysPrompt = buildString {
            append("You are Aagna, a warm, concise voice assistant for an Android phone. ")
            append("Reply naturally in the user's language (English, Telugu, Hindi, Tamil, or code-mixed) in 1-2 short spoken sentences.")
            if (memoryContext.isNotBlank()) {
                append("\nRelevant user memory:\n").append(memoryContext.trim())
            }
        }

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", sysPrompt))
            for ((role, content) in history) {
                if (content.isNotBlank()) {
                    put(JSONObject().put("role", role).put("content", content))
                }
            }
            put(JSONObject().put("role", "user").put("content", userMessage))
        }

        val payload = JSONObject().apply {
            put("model", MODEL)
            put("temperature", CHAT_TEMPERATURE)
            put("max_tokens", CHAT_MAX_TOKENS)
            put("messages", messages)
        }

        return apiClient.chatCompletionsStream(payload, onToken, onDone, onError)
    }

    fun generateWarmStatusUpdate(
        goal: String,
        currentStep: String,
        onUpdate: (String) -> Unit
    ) {
        ioExecutor.execute {
            val sysPrompt = "Rewrite the current phone automation step into one short, warm, natural spoken update (max 12 words). No quotes or markdown."
            val userPrompt = "Goal: $goal\nCurrent step: $currentStep"
            val payload = JSONObject().apply {
                put("model", MODEL)
                put("temperature", STATUS_TEMPERATURE)
                put("max_tokens", STATUS_MAX_TOKENS)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sysPrompt))
                    put(JSONObject().put("role", "user").put("content", userPrompt))
                })
            }

            val text = try {
                val res = apiClient.chatCompletions(payload, readTimeoutMs = 8000L)
                extractMessageContent(res).trim()
            } catch (_: Exception) {
                currentStep.trim()
            }
            if (text.isNotEmpty()) {
                onUpdate(text)
            }
        }
    }

    fun distillMemoryAsync(
        userTurn: String,
        assistantTurn: String,
        onFactExtracted: (category: String, fact: String) -> Unit
    ) {
        ioExecutor.execute {
            val sysPrompt = """
                Extract durable user preferences or facts from this conversation turn.
                Output ONLY a raw JSON array of objects: [{"category":"preference|contact|routine|other","fact":"..."}]
                Return [] if there is nothing worth remembering.
            """.trimIndent()
            val userPrompt = "User: $userTurn\nAssistant: $assistantTurn"
            val payload = JSONObject().apply {
                put("model", MODEL)
                put("temperature", MEMORY_TEMPERATURE)
                put("max_tokens", MEMORY_MAX_TOKENS)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sysPrompt))
                    put(JSONObject().put("role", "user").put("content", userPrompt))
                })
            }

            try {
                val res = apiClient.chatCompletions(payload, readTimeoutMs = 12000L)
                val content = extractMessageContent(res)
                val cleaned = content.replace("```json", "").replace("```", "").trim()
                val start = cleaned.indexOf('[')
                val end = cleaned.lastIndexOf(']')
                if (start < 0 || end <= start) return@execute
                val array = JSONArray(cleaned.substring(start, end + 1))
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val category = item.optString("category", "other").trim().ifEmpty { "other" }
                    val fact = item.optString("fact", "").trim()
                    if (fact.isNotEmpty()) {
                        onFactExtracted(category, fact)
                    }
                }
            } catch (_: Exception) {
                // Best-effort background memory distillation; ignore failures safely.
            }
        }
    }

    fun shutdown() {
        ioExecutor.shutdownNow()
    }

    private fun extractMessageContent(response: JSONObject): String {
        val choices = response.optJSONArray("choices") ?: return ""
        val first = choices.optJSONObject(0) ?: return ""
        val message = first.optJSONObject("message") ?: return ""
        return if (message.isNull("content")) "" else message.optString("content", "")
    }
}
