package com.acmqu.acmo

import com.acmqu.acmo.face.Expression
import com.acmqu.acmo.gemini.Personality
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalityTest {

    private fun setup(handle: String?) = Personality.setup(handle).getJSONObject("setup")

    @Test
    fun `the face tool enumerates exactly the faces, in order`() {
        val tool = setup(null).getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0)
        assertEquals(Personality.FACES_TOOL, tool.getString("name"))
        val enum = tool.getJSONObject("parameters").getJSONObject("properties").getJSONObject("feelings")
            .getJSONObject("items").getJSONArray("enum")
        assertEquals(Expression.entries.size, enum.length())
        for (i in 0 until enum.length()) assertEquals(Expression.entries[i].label, enum.getString(i))
    }

    @Test
    fun `audio out, no thinking config, both transcriptions`() {
        val s = setup(null)
        assertEquals(Personality.MODEL, s.getString("model"))
        val gen = s.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertFalse(gen.has("thinkingConfig"))   // the Live model rejects any
        assertEquals(
            Personality.VOICE,
            gen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
        assertTrue(s.has("inputAudioTranscription"))
        assertTrue(s.has("outputAudioTranscription"))
        assertEquals(
            Personality.END_OF_SPEECH_MS,
            s.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection").getInt("silenceDurationMs"),
        )
    }

    @Test
    fun `a resumption handle is passed only when there is one`() {
        assertFalse(setup(null).getJSONObject("sessionResumption").has("handle"))
        assertEquals("abc", setup("abc").getJSONObject("sessionResumption").getString("handle"))
    }

    @Test
    fun `the system prompt names the tool and every feeling`() {
        assertTrue(Personality.SYSTEM.contains(Personality.FACES_TOOL))
        for (e in Expression.entries) assertTrue(e.label, Personality.SYSTEM.contains(e.label))
    }

    @Test
    fun `a say session answers through the say tool - no voice, no output transcript, no resumption`() {
        val s = Personality.setup("abc", says = true).getJSONObject("setup")
        val tool = s.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0)
        assertEquals(Personality.SAY_TOOL, tool.getString("name"))
        assertEquals(Personality.SAY_SYSTEM, s.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("AUDIO", s.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        assertFalse(s.getJSONObject("generationConfig").has("speechConfig"))
        assertFalse(s.has("outputAudioTranscription"))
        assertFalse(s.has("sessionResumption"))
        assertTrue(s.has("inputAudioTranscription"))
        for (e in Expression.entries) assertTrue(e.label, Personality.SAY_SYSTEM.contains(e.label))
    }

    @Test
    fun `the say tool makes Gemini tag its answer with one of ACMO's language codes`() {
        val params = Personality.setup(null, says = true).getJSONObject("setup").getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations").getJSONObject(0).getJSONObject("parameters")
        val enum = params.getJSONObject("properties").getJSONObject("language").getJSONArray("enum")
        assertEquals(Personality.LANGUAGES.keys.toList(), (0 until enum.length()).map { enum.getString(it) })
        val required = params.getJSONArray("required")
        assertTrue((0 until required.length()).any { required.getString(it) == "language" })
        // Both prompts name every language, so what the prompt allows and what the tool offers agree.
        for (name in Personality.LANGUAGES.values) {
            assertTrue(name, Personality.SYSTEM.contains(name))
            assertTrue(name, Personality.SAY_SYSTEM.contains(name))
        }
    }

    @Test
    fun `the real conf speaks the four languages, with Arabic and Urdu told apart by code`() {
        assertEquals(listOf("en", "ar", "bn", "ur"), Personality.LANGUAGES.keys.toList())
        assertTrue(Personality.SAY_SYSTEM.contains("English, Arabic, Bangla (Bengali) or Urdu"))
    }

    @Test
    fun `the language Gemini sends is one of ACMO's codes, tidied, or none`() {
        assertEquals("ur", Personality.languageOf(JSONObject("""{"language":"ur"}""")))
        assertEquals("ur", Personality.languageOf(JSONObject("""{"language":" UR-pk "}""")))
        assertEquals("bn", Personality.languageOf(JSONObject("""{"language":"bn_BD"}""")))
        assertNull(Personality.languageOf(JSONObject("""{"language":"xx"}""")))   // not one of ACMO's
        assertNull(Personality.languageOf(JSONObject("""{"language":"urd"}""")))   // ISO 639-2, not 639-1
        assertNull(Personality.languageOf(JSONObject("{}")))
    }

    @Test
    fun `the languages line is a two-letter code and a name per entry`() {
        assertEquals(
            mapOf("en" to "English", "bn" to "Bangla (Bengali)"),
            Personality.languages(" en English ,BN Bangla (Bengali),"),
        )
        assertThrows(IllegalArgumentException::class.java) { Personality.languages("English") }   // no name after it
        assertThrows(IllegalArgumentException::class.java) { Personality.languages("eng English") }   // ElevenLabs refuses three letters
        assertThrows(IllegalArgumentException::class.java) { Personality.languages("en English, en Englisch") }
        assertThrows(IllegalArgumentException::class.java) { Personality.languages(" , ") }
    }

    @Test
    fun `names are listed the way a sentence lists them`() {
        assertEquals("English", Personality.spoken(listOf("English")))
        assertEquals("English or Urdu", Personality.spoken(listOf("English", "Urdu")))
        assertEquals("English, Arabic or Urdu", Personality.spoken(listOf("English", "Arabic", "Urdu")))
    }
}
