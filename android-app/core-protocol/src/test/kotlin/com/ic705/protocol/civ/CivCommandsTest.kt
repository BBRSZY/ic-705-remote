package com.ic705.protocol.civ

import com.ic705.protocol.scope.ScopeFixedEdgePlanner
import com.ic705.protocol.scope.ScopeFixedEdgeWindow
import com.ic705.protocol.scope.ScopeMode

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
    fun `scope mode four modes encode and decode`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0xFD),
            bytes(CivCommands.readScopeMode())
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x00, 0xFD),
            bytes(CivCommands.setScopeMode(ScopeMode.CENTER))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x01, 0xFD),
            bytes(CivCommands.setScopeMode(ScopeMode.FIXED))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x02, 0xFD),
            bytes(CivCommands.setScopeMode(ScopeMode.SCROLL_C))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x14, 0x00, 0x03, 0xFD),
            bytes(CivCommands.setScopeMode(ScopeMode.SCROLL_F))
        )
        assertContentEquals(
            bytes(CivCommands.setScopeMode(ScopeMode.CENTER)),
            bytes(CivCommands.setScopeMode(center = true))
        )
        assertContentEquals(
            bytes(CivCommands.setScopeMode(ScopeMode.FIXED)),
            bytes(CivCommands.setScopeMode(center = false))
        )

        assertEquals(
            ScopeMode.CENTER,
            CivReplies.scopeMode(CivFrame(0xE0, 0xA4, 0x27, 0x14, byteArrayOf(0x00, 0x00)))
        )
        assertEquals(
            ScopeMode.FIXED,
            CivReplies.scopeMode(CivFrame(0xE0, 0xA4, 0x27, 0x14, byteArrayOf(0x00, 0x01)))
        )
        assertEquals(
            ScopeMode.SCROLL_C,
            CivReplies.scopeMode(CivFrame(0xE0, 0xA4, 0x27, 0x14, byteArrayOf(0x00, 0x02)))
        )
        assertEquals(
            ScopeMode.SCROLL_F,
            CivReplies.scopeMode(CivFrame(0xE0, 0xA4, 0x27, 0x14, byteArrayOf(0x00, 0x03)))
        )
        assertNull(
            CivReplies.scopeMode(CivFrame(0xE0, 0xA4, 0x27, 0x14, byteArrayOf(0x00, 0x04)))
        )
    }

    @Test
    fun `scope edge number 27 16 and fixed edge 27 1E 17-band planner`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x16, 0x00, 0x04, 0xFD),
            bytes(CivCommands.setScopeEdgeNumber(4))
        )
        assertEquals(
            4,
            CivReplies.scopeEdgeNumber(CivFrame(0xE0, 0xA4, 0x27, 0x16, byteArrayOf(0x00, 0x04)))
        )
        assertNull(
            CivReplies.scopeEdgeNumber(CivFrame(0xE0, 0xA4, 0x27, 0x16, byteArrayOf(0x00, 0x05)))
        )

        // 17 段校验 + 居中 1 MHz
        assertEquals(17, ScopeFixedEdgePlanner.BANDS.size)
        val w14 = ScopeFixedEdgePlanner.planEdge4(14_074_000L)!!
        assertEquals(6, w14.bandCode)
        assertEquals(4, w14.edgeNumber)
        assertEquals(13_574_000L, w14.lowHz)
        assertEquals(14_574_000L, w14.highHz)
        // 27 1E 共 12 字节载荷：06 04 + 13.574 MHz (00 40 57 13 00) + 14.574 MHz (00 40 57 14 00)
        assertContentEquals(
            listOf(
                0xFE, 0xFE, 0xA4, 0xE0, 0x27, 0x1E,
                0x06, 0x04,
                0x00, 0x40, 0x57, 0x13, 0x00,
                0x00, 0x40, 0x57, 0x14, 0x00,
                0xFD
            ),
            bytes(CivCommands.setScopeFixedEdge4(w14))
        )

        // 02 段总宽 400 kHz < 1 MHz -> 取整段 1.60~2.00 MHz
        val w02 = ScopeFixedEdgePlanner.planEdge4(1_850_000L)!!
        assertEquals(2, w02.bandCode)
        assertEquals(1_600_000L, w02.lowHz)
        assertEquals(2_000_000L, w02.highHz)

        // 触及段界（439.800 MHz 在 17 段 400~470 MHz 内；400.100 MHz 向内钳位至 400.000~401.000 MHz）
        val w17Low = ScopeFixedEdgePlanner.planEdge4(400_100_000L)!!
        assertEquals(17, w17Low.bandCode)
        assertEquals(400_000_000L, w17Low.lowHz)
        assertEquals(401_000_000L, w17Low.highHz)

        val w17High = ScopeFixedEdgePlanner.planEdge4(469_800_000L)!!
        assertEquals(17, w17High.bandCode)
        assertEquals(469_000_000L, w17High.lowHz)
        assertEquals(470_000_000L, w17High.highHz)

        // 200~400 MHz 不在 17 段内 -> 返回 null，安全跳过
        assertNull(ScopeFixedEdgePlanner.planEdge4(300_000_000L))

        // 禁止操作 Edge 1~3
        assertFailsWith<IllegalArgumentException> {
            CivCommands.setScopeFixedEdge4(ScopeFixedEdgeWindow(6, 3, 14_000_000L, 15_000_000L))
        }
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

    @Test
    fun `agc vox moni and dial lock 0x16 commands and replies`() {
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x16, 0x12, 0xFD),
            bytes(CivCommands.readAgcMode())
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x16, 0x12, 0x01, 0xFD),
            bytes(CivCommands.setAgcMode(AgcMode.FAST))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x16, 0x45, 0x01, 0xFD),
            bytes(CivCommands.setFunction(CivCommands.FUNC_MONITOR, 1))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x16, 0x46, 0x01, 0xFD),
            bytes(CivCommands.setFunction(CivCommands.FUNC_VOX, 1))
        )
        assertContentEquals(
            listOf(0xFE, 0xFE, 0xA4, 0xE0, 0x16, 0x50, 0x01, 0xFD),
            bytes(CivCommands.setFunction(CivCommands.FUNC_DIAL_LOCK, 1))
        )

        assertEquals(AgcMode.FAST, CivReplies.agcMode(CivFrame(0xE0, 0xA4, 0x16, 0x12, byteArrayOf(0x01))))
        assertEquals(AgcMode.MID, CivReplies.agcMode(CivFrame(0xE0, 0xA4, 0x16, 0x12, byteArrayOf(0x02))))
        assertEquals(AgcMode.SLOW, CivReplies.agcMode(CivFrame(0xE0, 0xA4, 0x16, 0x12, byteArrayOf(0x03))))
        assertNull(CivReplies.agcMode(CivFrame(0xE0, 0xA4, 0x16, 0x12, byteArrayOf(0x00))))
        assertEquals(
            CivCommands.FUNC_DIAL_LOCK to 1,
            CivReplies.function(CivFrame(0xE0, 0xA4, 0x16, 0x50, byteArrayOf(0x01)))
        )
    }
}
