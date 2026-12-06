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

    /**
     * The languages ACMO speaks, from acmo.conf's `languages`: an ISO 639-1 code to the name the prompts use,
     * in the file's order. The codes are what the say tool lets Gemini pick and what ElevenLabs is told
     * (its language_code takes ISO 639-1); the names fill `{languages}` in the prompts. Both come from the one
     * line, so the languages the prompt names and the codes Gemini can tag them with cannot drift apart --
     * a drift would have ElevenLabs force a wrong language onto the text.
     */
    val LANGUAGES: Map<String, String> = languages(AcmoConfig.string("languages"))

    /**
     * Parses `en English, ar Arabic, ...`: comma-separated entries, each a two-letter code, a space, then the
     * language's name. Anything else fails loudly, the way a missing key does: a three-letter code such as
     * `eng` is one ElevenLabs refuses, and a nameless one would leave a gap in the prompt.
     */
    fun languages(value: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (entry in value.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val code = entry.substringBefore(' ').lowercase()
            val name = entry.substringAfter(' ', "").trim()
            require(code.length == 2 && code.all { it in 'a'..'z' } && name.isNotEmpty()) {
                "acmo.conf: '$entry' in languages is not a two-letter ISO 639-1 code followed by a name"
            }
            require(out.put(code, name) == null) { "acmo.conf: '$code' is in languages twice" }
        }
        require(out.isNotEmpty()) { "acmo.conf: languages names no language" }
        return out
    }

    /** Names the way a sentence lists them: "English", "English or Arabic", "English, Arabic or Urdu". */
    fun spoken(names: List<String>): String =
        if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " or " + names.last()

    /**
     * The say tool's `language` as one of [LANGUAGES]' codes, tidied (" UR-pk " is ur); null when it is
     * missing or not one of them, and ElevenLabs then tells the language from the text, as it did before
     * there was a choice.
     */
    fun languageOf(args: JSONObject): String? =
        args.optString("language").trim().lowercase().substringBefore('-').substringBefore('_')
            .takeIf { it in LANGUAGES }

    /** A prompt from acmo.conf with its placeholders filled in: the character, the faces there are, the tools' names. */
    private fun prompt(key: String): String = AcmoConfig.string(key)
        .replace("{character}", AcmoConfig.string("prompt.character"))
        .replace("{languages}", spoken(LANGUAGES.values.toList()))   // after {character}, which holds it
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
                                .put("text", JSONObject().put("type", "STRING"))
                                .put(
                                    "language",
                                    JSONObject()
                                        .put("type", "STRING")
                                        .put("enum", JSONArray(LANGUAGES.keys.toList()))
                                        .put(
                                            "description",
                                            "The language of text: " + LANGUAGES.entries.joinToString(", ") { "${it.key} = ${it.value}" } + ".",
                                        ),
                                ),
                        )
                        .put("required", JSONArray().put("feelings").put("text").put("language")),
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
