package com.mobilerun.portal.aagna.voice

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Bulbul Pro accepts tagged text over HTTP. Flash stays on the realtime socket. */
class ExpressiveSpeaker(private val context: Context, private val key: () -> String) {
    private val main = Handler(Looper.getMainLooper())
    private val flash = BulbulTtsClient(key)
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private var player: MediaPlayer? = null
    private var generation = 0L
    private var proAvailable = true

    fun speak(raw: String, expressive: Boolean, done: () -> Unit) {
        val id = ++generation
        flash.bargeInCancel()
        player?.release()
        player = null
        http.dispatcher.cancelAll()
        val text = raw.replace(Regex("""[<>\[\]]"""), "").take(470)
        fun finish() {
            if (id != generation) return
            generation++
            player?.release()
            player = null
            done()
        }
        fun realtime() {
            if (id != generation) return
            runCatching { flash.speak(text, android.os.SystemClock.elapsedRealtime()) {
                main.postDelayed({ finish() }, 300)
            } }.onFailure { finish() }
        }
        main.postDelayed({ if (id == generation) { flash.bargeInCancel(); finish() } }, 35000)
        if (!expressive || !proAvailable || key().isBlank()) return realtime()
        val body = JSONObject().put("model","bulbul:v4-pro").put("language_code","en-IN")
            .put("speaker", BulbulTtsClient.DEFAULT_SPEAKER).put("text","<happy>$text")
        val request = Request.Builder().url("https://api.sarvam.ai/text-to-speech")
            .header("api-subscription-key",key()).post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { main.post { realtime() } }
            override fun onResponse(call: Call, response: Response) {
                val audio = response.use {
                    if (!it.isSuccessful) null else runCatching {
                        Base64.decode(JSONObject(it.body!!.string()).getJSONArray("audios").getString(0), Base64.DEFAULT)
                    }.getOrNull()
                }
                main.post {
                    if (id != generation) return@post
                    if (audio == null) {
                        if (response.code in listOf(401,403,422)) proAvailable = false
                        realtime()
                        return@post
                    }
                    val file = File.createTempFile("reply", ".wav", context.cacheDir)
                    try {
                        file.writeBytes(audio)
                        val p = MediaPlayer()
                        player = p
                        p.setDataSource(file.path)
                        p.setOnCompletionListener { finish() }
                        p.setOnErrorListener { _,_,_ -> realtime(); true }
                        p.setOnPreparedListener { if (generation == id) it.start() }
                        p.prepareAsync()
                    } catch (_: Exception) { realtime() } finally { file.delete() }
                }
            }
        })
    }

    fun release() {
        generation++
        http.dispatcher.cancelAll()
        main.removeCallbacksAndMessages(null)
        player?.release()
        flash.release()
    }
}
