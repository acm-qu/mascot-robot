package com.acmqu.acmo

import com.acmqu.acmo.remote.LineSplitter
import com.acmqu.acmo.settings.SelfTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Test button's board half: lines out of USB packets, and what the firmware's reply line means. */
class SelfTestTest {

    @Test
    fun `lines survive being cut across packets, CR LF included`() {
        val lines = mutableListOf<String>()
        val split = LineSplitter()
        for (packet in listOf("move: spin_le", "ft for 1000 ms\r\n\r\ntes", "t: ok\n")) {
            val bytes = packet.toByteArray()
            split.feed(bytes, bytes.size) { lines += it }
        }
        assertEquals(listOf("move: spin_left for 1000 ms", "test: ok"), lines)
    }

    @Test
    fun `a runaway line is cut rather than grown`() {
        val lines = mutableListOf<String>()
        val bytes = ("x".repeat(1000) + "\n").toByteArray()
        LineSplitter().feed(bytes, bytes.size) { lines += it }
        assertEquals(256, lines.single().length)
    }

    @Test
    fun `the board's reply line becomes a pass or the reason`() {
        assertNull(SelfTest.boardFailure("test: ok"))
        assertEquals("Board: refused wheels disarmed", SelfTest.boardFailure("test: refused wheels disarmed"))
        assertEquals("Board: refused joystick priority", SelfTest.boardFailure("test: refused joystick priority"))
        assertEquals("Board: failed stopped", SelfTest.boardFailure("test: failed stopped"))
        assertTrue(SelfTest.boardFailure(null)!!.startsWith("Board: no test reply"))
    }
}
