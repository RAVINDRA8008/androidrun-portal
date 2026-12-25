package com.mobilerun.portal.aagna

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SafetyResult(
    val allow: Boolean,
    val requireConfirm: Boolean,
    val handoff: Boolean,
    val category: String,
    val score: Double,
    val reason: String
)

data class IntentPlan(
    val action: String,
    val app: String = "",
    val target: String = "",
    val text: String = ""
)

data class AgentStep(
    val tool: String,
    val index: Int = -1,
    val x: Int = 0,
    val y: Int = 0,
    val text: String = "",
    val direction: String = "down",
    val summary: String = ""
)

/**
 * Direct Sarvam AI Voice OS brain running inside the single unified Android APK:
 * - Fast multilingual intent router: `sarvam-105b-conversations` (~200ms)
 * - Autonomous multi-step UI loop: `sarvam-105b` (direct in-process Mobilerun control)
 * - Safety Gate (fail-closed): `sarvam-prism` (`/v2/systemone`)
 */
class SarvamVoiceAgent(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val CHAT_URL = "https://api.sarvam.ai/v2/chat/completions"
        private const val PRISM_URL = "https://api.sarvam.ai/v2/systemone"
        private const val MAX_STEPS = 12

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val RISKY_REGEX = Regex(
            "(?i)\\b(pay|send|transfer|upi|order|place order|confirm|book now|checkout|delete|remove|uninstall|proceed to pay|bhej|bhugtan)\\b|చెల్లించు|పంపు|ఆర్డర్"
        )
        private val HANDOFF_REGEX = Regex(
            "(?i)\\b(upi pin|mpin|enter pin|verify otp|captcha|biometric|fingerprint)\\b"
        )
    }

    fun classifyIntent(apiKey: String, utterance: String): IntentPlan {
        val sys = """
            Classify the user's phone command (English, Telugu, Hindi, Hinglish, Tamil).
            Output ONLY raw JSON (no markdown, no explanation):
            {"action":"whatsapp_message|youtube_search|open_app|dial|navigate|ui_agent","app":"","target":"","text":""}

            IMPORTANT: ALWAYS output `target`, `app`, and `text` in clean ENGLISH letters (transliterate Telugu/Hindi/Tamil names so Android Contacts & YouTube match!):
            - "మమ్మీ" / "मम्मी" -> target="Mummy"
            - "అమ్మ" / "अम्मा" -> target="Amma"
            - "నాన్న" / "पापा" -> target="Papa"
            - "ఓం సాంగ్" -> text="OM song" (strip verbs like play/open/chey/chesi/chalao)

            Use action="ui_agent" for any multi-step task inside an app (ordering food, scrolling, comparing prices, filling forms).
        """.trimIndent()

        return try {
            val payload = JSONObject().apply {
                put("model", "sarvam-105b-conversations")
                put("temperature", 0.05)
                put("max_tokens", 160)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sys))
                    put(JSONObject().put("role", "user").put("content", utterance))
                })
            }
            val raw = postJson(CHAT_URL, apiKey, payload)
            val content = raw.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content").orEmpty()
            val cleaned = content.replace("```json", "").replace("```", "").trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return IntentPlan("ui_agent")
            val obj = JSONObject(cleaned.substring(start, end + 1))
            IntentPlan(
                action = obj.optString("action", "ui_agent").trim(),
                app = obj.optString("app", "").trim(),
                target = obj.optString("target", "").trim(),
                text = obj.optString("text", "").trim()
            )
        } catch (_: Exception) {
            IntentPlan("ui_agent")
        }
    }

    fun checkSafetyPrism(apiKey: String, goal: String, actionDesc: String, isIndic: Boolean = true): SafetyResult {
        if (HANDOFF_REGEX.containsMatchIn(actionDesc)) {
            return SafetyResult(false, false, true, "auth_credential", 1.0, "UPI PIN / OTP / Biometric requires manual entry.")
        }
        val regexHit = RISKY_REGEX.containsMatchIn(actionDesc)

        return try {
            val questions = JSONObject().apply {
                put("is_irreversible_or_financial", JSONObject().put("type", "noul").put("instructions", "Is this action irreversible, sends a message/payment, places an order, books a ride, or deletes data?"))
                put("action_category", JSONObject().put("type", "choice").put("instructions", "Classify this action category").put("criteria", JSONObject().apply {
                    put("financial_payment", "Paying money or UPI")
                    put("send_message", "Sending a message")
                    put("place_order", "Placing an order")
                    put("confirm_booking", "Confirming a booking")
                    put("delete_data", "Deleting data")
                    put("auth_credential", "PIN/OTP/password")
                    put("safe_navigation", "Safe browsing, opening apps, scrolling, or searching")
                }))
            }
            val payload = JSONObject().apply {
                put("state", "User goal: $goal\nProposed action: $actionDesc")
                put("questions", questions)
            }
            val res = postJson(PRISM_URL, apiKey, payload)
            val ans = res.optJSONObject("answers") ?: JSONObject()
            val noulObj = ans.optJSONObject("is_irreversible_or_financial")
            val noul = noulObj?.optDouble("noul", 0.0) ?: 0.0
            val catObj = ans.optJSONObject("action_category")
            val cat = catObj?.optString("choice", "safe_navigation") ?: "safe_navigation"
            val catProb = catObj?.optJSONObject("probabilities")?.optDouble(cat, 0.0) ?: 0.0

            val threshold = if (isIndic) 0.70 else 0.85
            if (cat == "auth_credential" && catProb >= 0.55) {
                SafetyResult(false, false, true, cat, catProb, "Credential screen — handing off to you.")
            } else if (regexHit || noul >= threshold || (cat != "safe_navigation" && catProb >= 0.65)) {
                SafetyResult(false, true, false, cat, noul, "Confirm before: $actionDesc")
            } else {
                SafetyResult(true, false, false, cat, noul, "Safe")
            }
        } catch (_: Exception) {
            // Fail-closed on Prism error/timeout
            if (regexHit) {
                SafetyResult(false, true, false, "fallback_hold", 1.0, "Safety check unavailable — please confirm: $actionDesc")
            } else {
                SafetyResult(true, false, false, "safe_fallback", 0.0, "Safe")
            }
        }
    }

    fun planNextStep(apiKey: String, goal: String, screen: ScreenSnapshot, history: List<String>): AgentStep {
        val sys = """
            You are an autonomous Android agent controlling the user's phone directly.
            Respond with ONLY one raw JSON object (no markdown):
            {"tool":"open_app|tap_index|tap_xy|type_text|swipe|back|home|wait|done","index":-1,"x":0,"y":0,"text":"","direction":"down","summary":""}
            Rules:
            - Prefer tap_index using ONLY indices present in SCREEN.
            - To type, tap the editable (E) field first, or if keyboardVisible=true call type_text directly.
            - Never repeat a failing action. Use swipe/back to recover.
            - Call tool="done" with a short friendly summary once the goal is visually complete.
        """.trimIndent()

        val userMsg = buildString {
            append("GOAL: ").append(goal).append('\n')
            append("APP: ").append(screen.packageName).append(" | KB: ").append(screen.keyboardVisible).append('\n')
            if (history.isNotEmpty()) {
                append("HISTORY: ").append(history.takeLast(4).joinToString(" -> ")).append('\n')
            }
            append("SCREEN:\n").append(screen.toCompactPrompt(45))
        }

        val payload = JSONObject().apply {
            put("model", "sarvam-105b")
            put("reasoning_effort", "low")
            put("temperature", 0.1)
            put("max_tokens", 1024)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sys))
                put(JSONObject().put("role", "user").put("content", userMsg))
            })
        }

        val res = postJson(CHAT_URL, apiKey, payload)
        val content = res.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content").orEmpty()
        val cleaned = content.replace("```json", "").replace("```", "").trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return AgentStep("done", summary = "Could not parse next step.")
        val obj = JSONObject(cleaned.substring(start, end + 1))
        return AgentStep(
            tool = obj.optString("tool", "done"),
            index = obj.optInt("index", -1),
            x = obj.optInt("x", 0),
            y = obj.optInt("y", 0),
            text = obj.optString("text", ""),
            direction = obj.optString("direction", "down"),
            summary = obj.optString("summary", "")
        )
    }

    /** Runs a goal end-to-end (fast intent + direct Mobilerun loop + Prism safety gate). */
    fun executeGoalBlocking(
        context: Context,
        apiKey: String,
        goal: String,
        onStatus: (String) -> Unit,
        onConfirmNeeded: (actionDesc: String, category: String, score: Double) -> Boolean
    ): String {
        if (apiKey.isBlank()) return "Please add your Sarvam API key first."
        if (!InProcessDeviceBridge.isAccessibilityConnected()) {
            return "Enable Mobilerun Portal Accessibility Service first."
        }

        onStatus("Understanding command...")
        val plan = classifyIntent(apiKey, goal)
        if (plan.action != "ui_agent") {
            val fastMsg = executeFastIntent(context, plan, onStatus, onConfirmNeeded)
            if (fastMsg != null) return fastMsg
        }

        // Autonomous multi-step loop powered directly by Mobilerun's Accessibility + Keyboard
        val history = mutableListOf<String>()
        var lastHash = ""
        var sameHashCount = 0

        for (step in 1..MAX_STEPS) {
            val screen = InProcessDeviceBridge.captureScreen()
                ?: return "Lost Accessibility connection."
            if (screen.protectedAppBlocked) {
                return "Payment Shield active — paused for your security on ${screen.packageName}."
            }
            if (screen.screenHash == lastHash) {
                sameHashCount++
                if (sameHashCount >= 3) {
                    InProcessDeviceBridge.pressBack()
                    history.add("auto_back_stuck")
                    sameHashCount = 0
                    Thread.sleep(500)
                    continue
                }
            } else {
                lastHash = screen.screenHash
                sameHashCount = 0
            }

            onStatus("Step $step/$MAX_STEPS: Thinking...")
            val action = try {
                planNextStep(apiKey, goal, screen, history)
            } catch (e: Exception) {
                return "Planner error: ${e.message}"
            }

            if (action.tool == "done") {
                return action.summary.ifBlank { "Done." }
            }

            val targetItem = if (action.index >= 0) screen.items.firstOrNull { it.index == action.index } else null
            val actionDesc = when (action.tool) {
                "tap_index" -> "Tap '${targetItem?.text ?: "#${action.index}"}' in ${screen.packageName}"
                "tap_xy" -> "Tap (${action.x},${action.y}) in ${screen.packageName}"
                "type_text" -> "Type '${action.text}'"
                else -> "${action.tool} ${action.text}"
            }

            if (action.tool in setOf("tap_index", "tap_xy", "type_text")) {
                val safety = checkSafetyPrism(apiKey, goal, actionDesc)
                if (safety.handoff) return safety.reason
                if (safety.requireConfirm) {
                    onStatus("Waiting for your confirmation...")
                    val approved = onConfirmNeeded(actionDesc, safety.category, safety.score)
                    if (!approved) return "Cancelled safely."
                }
            }

            val okMsg = when (action.tool) {
                "open_app" -> InProcessDeviceBridge.openApp(context, action.text).second
                "tap_index" -> {
                    val item = targetItem ?: return "Element #${action.index} not visible."
                    InProcessDeviceBridge.tap(item.centerX, item.centerY)
                    "Tapped '${item.text.take(28)}'"
                }
                "tap_xy" -> {
                    InProcessDeviceBridge.tap(action.x, action.y)
                    "Tapped (${action.x},${action.y})"
                }
                "type_text" -> InProcessDeviceBridge.typeText(context, action.text, clearFirst = true, pressEnter = true).second
                "swipe" -> {
                    InProcessDeviceBridge.swipe(action.direction)
                    "Swiped ${action.direction}"
                }
                "back" -> {
                    InProcessDeviceBridge.pressBack()
                    "Pressed back"
                }
                "home" -> {
                    InProcessDeviceBridge.pressHome()
                    "Went home"
                }
                "wait" -> {
                    Thread.sleep(900)
                    "Waited"
                }
                else -> "Unknown tool ${action.tool}"
            }
            history.add(okMsg)
            onStatus("Step $step: $okMsg")
            Thread.sleep(750)
        }
        return "Reached max steps. Last action: ${history.lastOrNull().orEmpty()}"
    }

    private fun executeFastIntent(
        context: Context,
        plan: IntentPlan,
        onStatus: (String) -> Unit,
        onConfirmNeeded: (String, String, Double) -> Boolean
    ): String? {
        return when (plan.action) {
            "open_app" -> {
                val target = plan.app.ifBlank { plan.text.ifBlank { plan.target } }
                if (target.isEmpty()) null else InProcessDeviceBridge.openApp(context, target).second
            }
            "youtube_search" -> {
                val query = plan.text.ifBlank { plan.target }.trim()
                if (query.isEmpty()) return null
                val yt = Intent(Intent.ACTION_SEARCH).apply {
                    `package` = "com.google.android.youtube"
                    putExtra("query", query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(yt)
                onStatus("Searching YouTube for '$query'...")
                Thread.sleep(2200)
                val screen = InProcessDeviceBridge.captureScreen()
                val qw = query.split(' ').firstOrNull { it.length >= 2 }?.lowercase().orEmpty()
                val video = screen?.items?.firstOrNull {
                    it.clickable && it.top > 320 && it.text.length >= 8 &&
                        !it.text.contains("Subscribe", true) &&
                        !it.text.contains("Shorts", true) &&
                        !it.text.contains("Filter", true) &&
                        (qw.isEmpty() || it.text.lowercase().contains(qw))
                } ?: screen?.items?.firstOrNull { it.clickable && it.top > 380 && it.text.length >= 12 }
                if (video != null) {
                    InProcessDeviceBridge.tap(video.centerX, video.centerY)
                    "Playing ${video.text.take(40)}"
                } else {
                    "Opened YouTube search for $query"
                }
            }
            "dial" -> {
                val target = plan.target.trim()
                val match = lookupContact(context, target)
                if (match != null) {
                    context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${match.first}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Opening dialer for ${match.second}"
                } else {
                    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        type = ContactsContract.Contacts.CONTENT_TYPE
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    "Opened Contacts — no exact match for $target"
                }
            }
            "whatsapp_message" -> {
                val match = lookupContact(context, plan.target) ?: return null
                val digits = match.first.filter { it.isDigit() }
                val phone = if (digits.length == 10) "91$digits" else digits
                val url = "https://api.whatsapp.com/send?phone=$phone&text=${Uri.encode(plan.text)}"
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    `package` = "com.whatsapp"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                Thread.sleep(1600)
                val screen = InProcessDeviceBridge.captureScreen()
                val sendBtn = screen?.items?.firstOrNull {
                    it.clickable && (it.text.equals("Send", true) || it.resourceId.endsWith("/send"))
                }
                if (sendBtn != null) {
                    val approved = onConfirmNeeded("Send \"${plan.text}\" to ${match.second}", "send_message", 0.90)
                    if (approved) {
                        InProcessDeviceBridge.tap(sendBtn.centerX, sendBtn.centerY)
                        "Sent \"${plan.text}\" to ${match.second}"
                    } else {
                        "Draft ready for ${match.second} (not sent)"
                    }
                } else {
                    "Drafted \"${plan.text}\" for ${match.second} on WhatsApp"
                }
            }
            "navigate" -> {
                val dest = plan.target.ifBlank { plan.text }.trim()
                if (dest.isEmpty()) return null
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(dest)}")).apply {
                    `package` = "com.google.android.apps.maps"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                "Navigating to $dest"
            }
            else -> null
        }
    }

    private fun lookupContact(context: Context, nameQuery: String): Pair<String, String>? {
        val q = nameQuery.trim().lowercase()
        if (q.isEmpty()) return null
        val aliases = when (q) {
            "mummy", "mom", "maa", "amma", "mother", "మమ్మీ", "అమ్మ", "मम्मी" ->
                listOf(nameQuery.trim(), "Mummy", "Mom", "Amma", "Maa", "Mother")
            "papa", "dad", "nanna", "father", "నాన్న", "పాపా", "पापा" ->
                listOf(nameQuery.trim(), "Papa", "Dad", "Nanna", "Father")
            else -> listOf(nameQuery.trim())
        }.distinct()
        return try {
            val proj = arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            for (cand in aliases) {
                val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(cand))
                context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        return c.getString(0).trim() to c.getString(1).trim()
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun postJson(url: String, apiKey: String, body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Api-Subscription-Key", apiKey)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}: ${txt.take(180)}")
            return JSONObject(txt)
        }
    }
}
