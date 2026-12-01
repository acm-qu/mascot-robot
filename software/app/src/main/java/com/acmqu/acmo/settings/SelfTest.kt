package com.acmqu.acmo.settings

import android.content.Context
import android.util.Log
import com.acmqu.acmo.BuildConfig
import com.acmqu.acmo.claude.Claude
import com.acmqu.acmo.gemini.Personality
import com.acmqu.acmo.remote.RobotLink
import com.acmqu.acmo.voice.ElevenLabs
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The settings card's Test button. It runs the board's "test" routine over the USB
 * cable and waits for its reply, then asks each service ACMO needs one cheap question
 * with the key it was built with. [run] blocks for about ten seconds, so call it off
 * the main thread. It returns every failure, one line each; an empty list is a pass.
 */
class SelfTest(private val context: Context, private val robot: RobotLink) {

    fun run(): List<String> {
        val failures = listOfNotNull(
            board(),
            wakeModel(),
            get("Gemini", BuildConfig.GEMINI_API_KEY,
                "https://generativelanguage.googleapis.com/v1beta/models/${Personality.MODEL.removePrefix("models/")}") {
                header("x-goog-api-key", it)
            },
            get("Claude", BuildConfig.CLAUDE_API_KEY, "https://api.anthropic.com/v1/models/${Claude.MODEL}") {
                header("x-api-key", it).header("anthropic-version", "2023-06-01")
            },
            // The voice MainActivity speaks with, not /v1/user: this key lacks user_read, so that answers 401 even when TTS works.
            get("ElevenLabs", BuildConfig.ELEVENLABS_API_KEY, "${ElevenLabs.BASE_URL}/v1/voices/${ElevenLabs.DEFAULT_VOICE_ID}") {
                header("xi-api-key", it)
            },
        )
        failures.forEach { Log.e(TAG, it) }
        return failures
    }

    private fun board(): String? {
        if (!robot.isOpen) return "Board: USB link not open"
        return boardFailure(robot.ask("test", REPLY_PREFIX, BOARD_TIMEOUT_MS))
    }

    // Bundled by the downloadVoskModel task; ModelInstaller unpacks it from here.
    private fun wakeModel(): String? = try {
        context.assets.open("model-en-us/uuid").close()
        null
    } catch (_: IOException) {
        "Wake word: Vosk model missing from the APK"
    }

    // Keys go in headers, never the URL, so neither the failure line nor the log can show one.
    private fun get(name: String, key: String, url: String, auth: Request.Builder.(String) -> Request.Builder): String? {
        if (key.isBlank()) return "$name: no API key in local.properties"
        return try {
            http.newCall(Request.Builder().url(url).auth(key).build()).execute().use { r ->
                if (r.isSuccessful) null else "$name: HTTP ${r.code}"
            }
        } catch (e: IOException) {
            "$name: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    companion object {
        private const val TAG = "SelfTest"
        const val REPLY_PREFIX = "test:"

        // The firmware's test is about 7.5 s with config.h as shipped: the 0.5 s start
        // pause, 3 x 0.5 s of head, 4 s of spins and a ramp-down after each. Raise this
        // with TEST_WHEEL_STEPS.
        const val BOARD_TIMEOUT_MS = 12_000L

        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
        }

        /** What the board's reply line says went wrong, or null for `test: ok`. Pure, for the JVM tests. */
        fun boardFailure(reply: String?): String? {
            if (reply == null) return "Board: no test reply in ${BOARD_TIMEOUT_MS / 1000} s (firmware without \"test\"?)"
            val result = reply.removePrefix(REPLY_PREFIX).trim()
            return if (result == "ok") null else "Board: $result"
        }
    }
}
