package com.acmqu.acmo.gemini

import com.acmqu.acmo.AcmoConfig
import com.acmqu.acmo.face.Expression
import org.json.JSONArray
import org.json.JSONObject

/**
 * Who ACMO is, and how its Live session is set up. The prompts, model and voice come from
 * acmo.conf at the monorepo root ([AcmoConfig]); the feelings come from [Expression] so the face
 * can always show what the model picks.
 */
object Personality {
    val MODEL: String = AcmoConfig.string("gemini.model")

    /** A prebuilt Live voice, used only when Gemini answers in its own voice. */
    val VOICE: String = AcmoConfig.string("gemini.voice")

    /** The tool the model calls once before it speaks: one feeling per sentence, in order. */
    const val FACES_TOOL = "set_faces"

    /**
     * The tool a [setup] with `says` gives the model instead: the whole answer, as text, with one feeling per
     * sentence. Its call is never answered, and a Live model waits for its tool's answer before it goes on,
     * so it never speaks -- gemini-3.8-live is audio-only (TEXT output closes the setup with 1007), and this is
     * how its answer comes back as text with no audio made: ~0.9 s for the whole answer, against ~2 s for the
     * first sentence of the audio's transcript (measured 2026-12-01).
     */
    const val SAY_TOOL = "say"

    /**
     * How much quiet ends what the person is saying, on the server's voice
     * activity detector. Shorter answers sooner and cuts off slow talkers.
     */
    val END_OF_SPEECH_MS: Int = AcmoConfig.int("gemini.end_of_speech_ms")

    val FEELINGS: List<String> = Expression.entries.map { it.label }

    /** A prompt from acmo.conf with its placeholders filled in: the character, the faces there are, the tools' names. */
    private fun prompt(key: String): String = AcmoConfig.string(key)
        .replace("{character}", AcmoConfig.string("prompt.character"))
        .replace("{feeling_rule}", AcmoConfig.string("prompt.feeling_rule"))
        .replace("{feelings}", FEELINGS.joinToString(", "))
        .replace("{faces_tool}", FACES_TOOL)
        .replace("{say_tool}", SAY_TOOL)

    /** Gemini speaking for itself: it plans the faces through [FACES_TOOL]. */
    val SYSTEM: String = prompt("prompt.gemini")

    /** Gemini writing for the ElevenLabs voice: it hands its answer over through [SAY_TOOL] and never speaks. */
    val SAY_SYSTEM: String = prompt("prompt.say")

    /**
     * The `setup` message that opens a Live session: audio in and out, the face tool, both
     * transcriptions for the log, and a resumption [handle] to pick up an
     * earlier conversation after the socket was closed. A [says] session answers through [SAY_TOOL]
     * instead: no voice, no output transcript and no resumption, because it is closed after every exchange.
     */
    fun setup(handle: String?, says: Boolean = false): JSONObject {
        val tool = if (says) {
            JSONObject()
                .put("name", SAY_TOOL)
                .put("description", "Your whole answer, which ACMO's voice reads out. Call it exactly once, when the person has finished.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "feelings",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put("items", JSONObject().put("type", "STRING").put("enum", JSONArray(FEELINGS))),
                                )
                                .put("text", JSONObject().put("type", "STRING")),
                        )
                        .put("required", JSONArray().put("feelings").put("text")),
                )
        } else JSONObject()
            .put("name", FACES_TOOL)
            .put(
                "description",
                "Plans the expressions on ACMO's face for the answer you are about to speak: " +
                    "one feeling per sentence, in order. Call it exactly once, before you speak.",
            )
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject().put(
                            "feelings",
                            JSONObject()
                                .put("type", "ARRAY")
                                .put("items", JSONObject().put("type", "STRING").put("enum", JSONArray(FEELINGS))),
                        ),
                    )
                    .put("required", JSONArray().put("feelings")),
            )
        // No thinkingConfig: gemini-3.8-live rejects any, even a budget of 0 (setup closes with 1007).
        // AUDIO even for a [says] session: TEXT is refused. No audio is made there, as its one tool call is never answered.
        val generation = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        if (!says) {
            generation.put(
                "speechConfig",
                JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", VOICE))),
            )
        }
        val setup = JSONObject()
            .put("model", MODEL)
            .put("generationConfig", generation)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", if (says) SAY_SYSTEM else SYSTEM))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().put(tool))))
            .put(
                "realtimeInputConfig",
                JSONObject().put("automaticActivityDetection", JSONObject().put("silenceDurationMs", END_OF_SPEECH_MS)),
            )
            .put("inputAudioTranscription", JSONObject())
        if (!says) {
            setup.put("outputAudioTranscription", JSONObject())
                .put("sessionResumption", JSONObject().apply { if (handle != null) put("handle", handle) })
        }
        return JSONObject().put("setup", setup)
    }
}
