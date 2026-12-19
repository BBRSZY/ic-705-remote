package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SquelchCivTest {

    @Test
    fun `readSquelchStatus builds 0x15 0x01 frame`() {
        val frame = CivCommands.readSquelchStatus()
        assertEquals(0x15, frame.command)
        assertEquals(0x01, frame.subCommand)
        assertTrue(frame.data.isEmpty())
    }

    @Test
    fun `squelchOpen decodes 1-byte and 2-byte BCD replies`() {
        val closed1 = CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00))
        val open1 = CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x01))
        val closed2 = CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00, 0x00))
        val open2 = CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00, 0x01))

        assertFalse(CivReplies.squelchOpen(closed1)!!)
        assertTrue(CivReplies.squelchOpen(open1)!!)
        assertFalse(CivReplies.squelchOpen(closed2)!!)
        assertTrue(CivReplies.squelchOpen(open2)!!)
    }

    @Test
    fun `squelchOpen rejects wrong command, subcommand, empty or out-of-range payload`() {
        assertNull(CivReplies.squelchOpen(CivFrame(0xE0, 0xA4, 0x15, 0x02, byteArrayOf(0x00, 0x01))))
        assertNull(CivReplies.squelchOpen(CivFrame(0xE0, 0xA4, 0x14, 0x01, byteArrayOf(0x01))))
        assertNull(CivReplies.squelchOpen(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf())))
        assertNull(CivReplies.squelchOpen(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x02))))
        assertNull(CivReplies.squelchOpen(CivFrame(0xE0, 0xA4, 0x15, 0x01, byteArrayOf(0x00, 0x02))))
    }
}
