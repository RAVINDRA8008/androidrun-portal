package com.mobilerun.portal.aagna.mobilerun

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class SarvamApiException(
    val statusCode: Int,
    message: String,
    val retryable: Boolean
) : RuntimeException(message)

/**
 * Low-level HTTP client for Sarvam v2 APIs (`chat/completions` and `systemone`).
 *
 * Never logs raw API keys. Never retries fatal auth/quota errors (401/402/403).
 */
open class SarvamApiClient(
    private val apiKeyProvider: () -> String,
    private val chatUrl: String = DEFAULT_CHAT_URL,
    private val systemOneUrl: String = DEFAULT_SYSTEM_ONE_URL,
    private val client: OkHttpClient = defaultHttpClient(),
    private val sleeper: (Long) -> Unit = Thread::sleep
) {

    companion object {
        const val DEFAULT_CHAT_URL = "https://api.sarvam.ai/v2/chat/completions"
        const val DEFAULT_SYSTEM_ONE_URL = "https://api.sarvam.ai/v2/systemone"
        const val MAX_RETRIES = 3

        private const val BASE_BACKOFF_MS = 500L
        private const val MAX_JITTER_MS = 250L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val RETRYABLE_CODES = setOf(429, 502, 503)
        private val FATAL_AUTH_OR_QUOTA_CODES = setOf(401, 402, 403)

        fun isRetryableStatus(statusCode: Int): Boolean = statusCode in RETRYABLE_CODES

        fun isFatalAuthOrQuota(statusCode: Int): Boolean = statusCode in FATAL_AUTH_OR_QUOTA_CODES

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    open fun chatCompletions(payload: JSONObject, readTimeoutMs: Long = 25000L): JSONObject {
        val apiKey = requireApiKey()
        val request = Request.Builder()
            .url(chatUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val callClient = client.newBuilder()
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

        var lastException: SarvamApiException? = null
        for (attempt in 0..MAX_RETRIES) {
            try {
                callClient.newCall(request).execute().use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    val code = response.code
                    if (response.isSuccessful) {
                        return try {
                            JSONObject(bodyText)
                        } catch (e: Exception) {
                            throw SarvamApiException(code, "Invalid JSON response from Sarvam chat API.", false)
                        }
                    }

                    val retryable = !isFatalAuthOrQuota(code) && isRetryableStatus(code)
                    val err = SarvamApiException(code, formatHttpError(code, bodyText), retryable)
                    if (!retryable || attempt >= MAX_RETRIES) {
                        throw err
                    }
                    lastException = err
                }
            } catch (e: SarvamApiException) {
                throw e
            } catch (e: IOException) {
                val err = SarvamApiException(-1, "Network error: ${e.message ?: "IO failure"}", true)
                if (attempt >= MAX_RETRIES) {
                    throw err
                }
                lastException = err
            }

            sleeper(computeBackoffMs(attempt))
        }

        throw lastException ?: SarvamApiException(-1, "Sarvam chat request failed.", true)
    }

    open fun chatCompletionsStream(
        payload: JSONObject,
        onToken: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (SarvamApiException) -> Unit
    ): Call {
        val apiKey = try {
            requireApiKey()
        } catch (e: SarvamApiException) {
            onError(e)
            return client.newCall(Request.Builder().url(chatUrl).build())
        }

        val streamPayload = JSONObject(payload.toString()).apply {
            put("stream", true)
        }

        val request = Request.Builder()
            .url(chatUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(streamPayload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) return
                onError(SarvamApiException(-1, "Stream network error: ${e.message ?: "IO failure"}", true))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val code = resp.code
                    if (!resp.isSuccessful) {
                        val bodyText = resp.body?.string().orEmpty()
                        val retryable = !isFatalAuthOrQuota(code) && isRetryableStatus(code)
                        onError(SarvamApiException(code, formatHttpError(code, bodyText), retryable))
                        return
                    }

                    val body = resp.body
                    if (body == null) {
                        onComplete("")
                        return
                    }

                    val source = body.source()
                    val accumulated = StringBuilder()
                    try {
                        while (!call.isCanceled()) {
                            val line = source.readUtf8Line() ?: break
                            val trimmed = line.trim()
                            if (!trimmed.startsWith("data:")) continue
                            val data = trimmed.removePrefix("data:").trim()
                            if (data.isEmpty()) continue
                            if (data == "[DONE]") break

                            val delta = extractStreamDelta(data)
                            if (delta.isNotEmpty()) {
                                accumulated.append(delta)
                                onToken(delta)
                            }
                        }
                        if (!call.isCanceled()) {
                            onComplete(accumulated.toString())
                        }
                    } catch (e: IOException) {
                        if (!call.isCanceled()) {
                            onError(SarvamApiException(-1, "Stream read error: ${e.message ?: "IO failure"}", true))
                        }
                    }
                }
            }
        })
        return call
    }

    open fun postSystemOne(payload: JSONObject, timeoutMs: Long = 800L): JSONObject {
        val apiKey = requireApiKey()
        val request = Request.Builder()
            .url(systemOneUrl)
            .header("Api-Subscription-Key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val callClient = client.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        return try {
            callClient.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                val code = response.code
                if (!response.isSuccessful) {
                    throw SarvamApiException(code, formatHttpError(code, bodyText), false)
                }
                try {
                    JSONObject(bodyText)
                } catch (_: Exception) {
                    throw SarvamApiException(code, "Invalid JSON response from Sarvam SystemOne API.", false)
                }
            }
        } catch (e: SarvamApiException) {
            throw e
        } catch (e: IOException) {
            throw SarvamApiException(-1, "SystemOne timeout or network error: ${e.message ?: "IO failure"}", false)
        }
    }

    private fun requireApiKey(): String {
        val key = apiKeyProvider().trim()
        if (key.isEmpty()) {
            throw SarvamApiException(401, "Sarvam API key is missing.", false)
        }
        return key
    }

    private fun computeBackoffMs(attempt: Int): Long {
        val exponential = BASE_BACKOFF_MS * (1L shl attempt)
        val jitter = Random.nextLong(0L, MAX_JITTER_MS + 1L)
        return exponential + jitter
    }

    private fun formatHttpError(statusCode: Int, bodyText: String): String {
        val snippet = bodyText.replace('\n', ' ').trim().take(180)
        return if (snippet.isNotEmpty()) {
            "HTTP $statusCode: $snippet"
        } else {
            "HTTP $statusCode"
        }
    }

    private fun extractStreamDelta(dataJson: String): String {
        return try {
            val obj = JSONObject(dataJson)
            val choices = obj.optJSONArray("choices") ?: return ""
            val first = choices.optJSONObject(0) ?: return ""
            val delta = first.optJSONObject("delta") ?: return ""
            if (delta.isNull("content")) "" else delta.optString("content", "")
        } catch (_: Exception) {
            ""
        }
    }
}
