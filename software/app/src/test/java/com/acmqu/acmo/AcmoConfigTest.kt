package com.acmqu.acmo

import com.acmqu.acmo.claude.Claude
import com.acmqu.acmo.gemini.Personality
import com.acmqu.acmo.settings.Settings
import com.acmqu.acmo.voice.AudioOut
import com.acmqu.acmo.voice.ElevenLabs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AcmoConfigTest {
    @Test
    fun `comments, key = value and a heredoc kept raw`() {
        val text = """
            # a comment
            a.b = hello world
            url = http://x/?q=1
            p = <<<
            line one
              # not a comment = still text

            >>>
            after = 1
        """.trimIndent()
        val m = AcmoConfig.parse(text)
        assertEquals("hello world", m["a.b"])
        assertEquals("http://x/?q=1", m["url"])
        assertEquals("line one\n  # not a comment = still text\n", m["p"])
        assertEquals("1", m["after"])
        assertEquals(4, m.size)
    }

    @Test
    fun `bad files fail with the line or key`() {
        assertThrows(IllegalArgumentException::class.java) { AcmoConfig.parse("p = <<<\nno end") }
        assertThrows(IllegalArgumentException::class.java) { AcmoConfig.parse("just words") }
        assertThrows(IllegalArgumentException::class.java) { AcmoConfig.parse("a = 1\na = 2") }
    }

    @Test
    fun `a missing key names itself`() {
        val e = assertThrows(IllegalStateException::class.java) { AcmoConfig.string("no.such.key") }
        assertTrue(e.message!!.contains("no.such.key"))
    }

    /** Reads every config-backed value from the real acmo.conf, so a typo there fails here and not on the tablet. */
    @Test
    fun `the real acmo conf has every key the app reads`() {
        listOf(Personality.MODEL, Personality.VOICE, Claude.MODEL, Claude.THINKING, ElevenLabs.FAST_MODEL, ElevenLabs.EXPRESSIVE_MODEL, ElevenLabs.DEFAULT_VOICE_ID)
            .forEach { assertTrue(it.isNotBlank()) }
        assertTrue(Personality.END_OF_SPEECH_MS > 0 && Claude.MAX_TOKENS > 0)
        assertTrue(Brain.MEMORY_MS > 0 && Brain.MAX_LISTEN_MS > 0 && Brain.REPLY_TIMEOUT_MS > 0)
        assertTrue(AudioOut.ROBOT_MIX in 0.0..1.0 && AudioOut.ROBOT_CARRIER_HZ > 0)
        Claude.EFFORT.known()   // throws on an effort the SDK does not know
        Settings.DEFAULT_SWATCH
        Settings.DEFAULT_BRIGHTNESS
        listOf("dark", "conversation", "dev_mode", "remote").forEach { AcmoConfig.boolean("defaults.$it") }
        for (p in listOf(Personality.SYSTEM, Personality.REPLY_SYSTEM, Personality.EARS_SYSTEM)) {
            assertFalse(p, Regex("\\{[a-z_]+}").containsMatchIn(p))   // every placeholder filled
        }
    }
}
