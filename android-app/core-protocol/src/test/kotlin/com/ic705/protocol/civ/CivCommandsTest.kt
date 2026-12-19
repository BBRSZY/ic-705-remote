package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class CivCommandsTest {

    private fun bytes(f: CivFrame) = f.encode().map { it.toInt() and 0xFF }

    @Test
    fun `set frequency frame is exact`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x05, 0x00, 0x40, 0x07, 0x14, 0x00, 0xFD),
            bytes(CivCommands.setFrequency(14_074_000))
        )
    }

    @Test
    fun `set frequency is not mistaken for subcommand`() {
        // 0x05 首字节是频率最低位；若被当成子命令，频率会整体错位。
        val frame = CivCommands.setFrequency(14_074_000)
        assertNull(frame.subCommand)
        assertEquals(5, frame.data.size)
        assertEquals(0x00, frame.data[0].toInt())
        assertEquals(0x40, frame.data[1].toInt())
    }

    @Test
    fun `ptt frames`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1C, 0x00, 0x01, 0xFD),
            bytes(CivCommands.setPtt(true))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1C, 0x00, 0x00, 0xFD),
            bytes(CivCommands.setPtt(false))
        )
    }

    @Test
    fun `filter width frame`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1A, 0x03, 0x40, 0xFD),
            bytes(CivCommands.setFilterWidth(40))
        )
    }

    @Test
    fun `attenuator has no subcommand`() {
        val frame = CivCommands.setAttenuator(20)
        assertNull(frame.subCommand)
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x11, 0x20, 0xFD),
            bytes(frame)
        )
    }

    @Test
    fun `vfo mode carries mode data flag and filter`() {
        val frame = CivCommands.setVfoMode(Mode.USB, data = true, filter = FilterSlot.FIL2, vfo = CivVfo.SELECTED)
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x26, 0x00, 0x01, 0x01, 0x02, 0xFD),
            bytes(frame)
        )
    }

    @Test
    fun `split and vfo select`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x0F, 0x01, 0xFD),
            bytes(CivCommands.setSplit(true))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x07, 0x01, 0xFD),
            bytes(CivCommands.selectVfo(vfoA = false))
        )
    }

    @Test
    fun `level frame`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x14, 0x0A, 0x01, 0x00, 0xFD),
            bytes(CivCommands.setLevel(CivCommands.LEVEL_RF_POWER, 100))
        )
    }

    @Test
    fun `scope span needs six data bytes with leading zero`() {
        val frame = CivCommands.setScopeSpan(100_000)
        // 100 kHz 的 5 字节小端 BCD 是 00 00 10 00 00（第 3 字节存 10^4/10^5 位）。
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x15) + listOf(0x00, 0x00, 0x00, 0x10, 0x00, 0x00) + listOf(0xFD),
            bytes(frame)
        )
        assertEquals(6, frame.data.size)
        assertEquals(0x00, frame.data[0].toInt())
    }

    @Test
    fun `scope reference splits magnitude and sign`() {
        // -10.0 dB -> 20 个半档 -> 幅度 100 -> BCD 00 10 00，符号 01
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x19, 0x00, 0x10, 0x00, 0x01, 0xFD),
            bytes(CivCommands.setScopeReference(-10.0))
        )
        // +0.5 dB -> 1 个半档 -> 幅度 5 -> BCD 00 00 50，符号 00
        val positive = CivCommands.setScopeReference(0.5)
        assertContentEquals(listOf(0x00, 0x00, 0x50, 0x00), positive.data.map { it.toInt() and 0xFF })
    }

    @Test
    fun `scope reference clamps to plus minus 20 db`() {
        assertContentEquals(
            bytes(CivCommands.setScopeReference(20.0)),
            bytes(CivCommands.setScopeReference(100.0))
        )
        assertContentEquals(
            bytes(CivCommands.setScopeReference(-20.0)),
            bytes(CivCommands.setScopeReference(-100.0))
        )
    }

    @Test
    fun `scope mode center and fixed`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x00, 0xFD),
            bytes(CivCommands.setScopeMode(center = true))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x01, 0xFD),
            bytes(CivCommands.setScopeMode(center = false))
        )
    }

    @Test
    fun `scope on and data output are separate commands`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x10, 0x01, 0xFD),
            bytes(CivCommands.setScopeOn(true))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x11, 0x01, 0xFD),
            bytes(CivCommands.setScopeDataOutput(true))
        )
    }

    @Test
    fun `scope rejects out of range arguments`() {
        assertFailsWith<IllegalArgumentException> { CivCommands.setScopeSpan(0) }
        assertFailsWith<IllegalArgumentException> { CivCommands.setScopeEdgeNumber(0) }
        assertFailsWith<IllegalArgumentException> { CivCommands.setScopeSweepSpeed(3) }
    }

    @Test
    fun `set frequency refuses illegal frequency`() {
        assertFailsWith<IllegalArgumentException> { CivCommands.setFrequency(-1) }
    }

    @Test
    fun `data off mod read and write frames match menu 118`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1A, 0x05, 0x01, 0x18, 0xFD),
            bytes(CivCommands.readDataOffMod())
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1A, 0x05, 0x01, 0x18, 0x02, 0xFD),
            bytes(CivCommands.setDataOffMod(DataOffModInput.MIC_USB))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x1A, 0x05, 0x01, 0x18, 0x03, 0xFD),
            bytes(CivCommands.setDataOffMod(DataOffModInput.WLAN))
        )
    }
}
