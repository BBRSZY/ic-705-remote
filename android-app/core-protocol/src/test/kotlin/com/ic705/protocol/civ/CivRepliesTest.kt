package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CivRepliesTest {

    private fun frame(command: Int, sub: Int?, vararg data: Int) =
        CivFrame(0xE0, 0xA4, command, sub, data.map { it.toByte() }.toByteArray())

    @Test
    fun `frequency reply`() {
        val f = frame(0x03, null, 0x00, 0x40, 0x07, 0x14, 0x00)
        assertEquals(14_074_000L, CivReplies.frequency(f))
        assertNull(CivReplies.frequency(frame(0x03, null, 0x00)))
        assertNull(CivReplies.frequency(frame(0x04, null, 0x00)))
    }

    @Test
    fun `vfo frequency reply`() {
        val f = frame(0x25, 0x00, 0x00, 0x40, 0x07, 0x14, 0x00)
        assertEquals(14_074_000L, CivReplies.vfoFrequency(f))
        assertNull(CivReplies.vfoFrequency(frame(0x25, null, 0x00, 0x40, 0x07, 0x14, 0x00)))
    }

    @Test
    fun `vfo mode reply`() {
        val parsed = CivReplies.vfoMode(frame(0x26, 0x00, 0x01, 0x00, 0x02))!!
        assertEquals(Mode.USB, parsed.mode)
        assertFalse(parsed.data)
        assertEquals(FilterSlot.FIL2, parsed.filter)

        assertNull(CivReplies.vfoMode(frame(0x26, 0x00, 0x09, 0x00, 0x02)))
        assertNull(CivReplies.vfoMode(frame(0x26, 0x00, 0x01, 0x00, 0x05)))
        assertNull(CivReplies.vfoMode(frame(0x26, 0x00, 0x01, 0x00)))
    }

    @Test
    fun `data flag is decoded`() {
        val parsed = CivReplies.vfoMode(frame(0x26, 0x01, 0x01, 0x01, 0x03))!!
        assertTrue(parsed.data)
        assertEquals(FilterSlot.FIL3, parsed.filter)
    }

    @Test
    fun `level reply`() {
        val parsed = CivReplies.level(frame(0x14, 0x0A, 0x01, 0x00))!!
        assertEquals(0x0A, parsed.subCommand)
        assertEquals(100, parsed.raw)
        assertNull(CivReplies.level(frame(0x14, 0x0A, 0x0F, 0x00)))
    }

    @Test
    fun `meter reply`() {
        val parsed = CivReplies.meter(frame(0x15, 0x12, 0x00, 0x99))!!
        assertEquals(0x12, parsed.subCommand)
        assertEquals(99, parsed.raw)
    }

    @Test
    fun `function and attenuator replies`() {
        val (sub, value) = CivReplies.function(frame(0x16, 0x02, 0x01))!!
        assertEquals(0x02, sub)
        assertEquals(1, value)
        assertEquals(20, CivReplies.attenuator(frame(0x11, null, 0x20)))
        assertNull(CivReplies.attenuator(frame(0x11, null)))
    }

    @Test
    fun `filter width reply`() {
        assertEquals(40, CivReplies.filterWidth(frame(0x1A, 0x03, 0x40)))
        assertNull(CivReplies.filterWidth(frame(0x1A, 0x02, 0x40)))
    }

    @Test
    fun `ack and ng`() {
        assertTrue(CivReplies.isAck(frame(0xFB, null)))
        assertFalse(CivReplies.isAck(frame(0xFA, null)))
        assertTrue(CivReplies.isNg(frame(0xFA, null)))
        assertFalse(CivReplies.isAck(frame(0xFB, null, 0x00)))
    }

    @Test
    fun `data off mod reply validates menu 118 and range strictly`() {
        assertEquals(DataOffModInput.MIC, CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x00)))
        assertEquals(DataOffModInput.USB, CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x01)))
        assertEquals(DataOffModInput.MIC_USB, CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x02)))
        assertEquals(DataOffModInput.WLAN, CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x03)))

        // 负向校验：错菜单 01 19、缺值回显、多余字节、越界值 04 必须返回 null
        assertNull(CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x19, 0x03)))
        assertNull(CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18)))
        assertNull(CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x03, 0x00)))
        assertNull(CivReplies.dataOffMod(frame(0x1A, 0x05, 0x01, 0x18, 0x04)))
    }
}
