package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepeaterCommandsTest {

    @Test
    fun repeaterCodeTablesHaveExactStandardSizes() {
        assertEquals(50, RepeaterPresets.CTCSS_TENTHS_HZ.size)
        assertEquals(670, RepeaterPresets.CTCSS_TENTHS_HZ.first())
        assertEquals(2541, RepeaterPresets.CTCSS_TENTHS_HZ.last())

        assertEquals(104, RepeaterPresets.DTCS_CODES.size)
        assertEquals(23, RepeaterPresets.DTCS_CODES.first())
        assertEquals(754, RepeaterPresets.DTCS_CODES.last())
    }

    @Test
    fun duplexAndOffsetFrequencyEncodeAndDecodeCleanly() {
        val simplex = CivCommands.setDuplexMode(DuplexMode.SIMPLEX)
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0F, 0x10, 0xFD.toByte()),
            simplex.encode()
        )
        assertEquals(DuplexMode.SIMPLEX, CivReplies.duplex(simplex))

        val dupMinus = CivCommands.setDuplexMode(DuplexMode.DUP_MINUS)
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0F, 0x11, 0xFD.toByte()),
            dupMinus.encode()
        )
        assertEquals(0x0F, dupMinus.command)
        assertEquals(0x11, dupMinus.data[0].toInt() and 0xFF)
        assertEquals(DuplexMode.DUP_MINUS, CivReplies.duplex(dupMinus))

        val dupPlus = CivCommands.setDuplexMode(DuplexMode.DUP_PLUS)
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0F, 0x12, 0xFD.toByte()),
            dupPlus.encode()
        )
        assertEquals(DuplexMode.DUP_PLUS, CivReplies.duplex(dupPlus))

        // 亚音/数字亚音关闭指令精确字节帧（0x16 42/43/4B 00）
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x16, 0x42, 0x00, 0xFD.toByte()),
            CivCommands.setFunction(CivCommands.FUNC_TONE, 0).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x16, 0x43, 0x00, 0xFD.toByte()),
            CivCommands.setFunction(CivCommands.FUNC_TSQL, 0).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x16, 0x4B, 0x00, 0xFD.toByte()),
            CivCommands.setFunction(CivCommands.FUNC_DTCS, 0).encode()
        )

        val vhfOffset = CivCommands.setOffsetFrequency(RepeaterPresets.VHF_OFFSET_HZ)
        assertEquals(0x0D, vhfOffset.command)
        assertEquals(600_000L, CivReplies.offsetFrequency(vhfOffset))

        val uhfOffset = CivCommands.setOffsetFrequency(RepeaterPresets.UHF_OFFSET_HZ)
        assertEquals(5_000_000L, CivReplies.offsetFrequency(uhfOffset))
        assertEquals(3, uhfOffset.data.size)
        assertContentEquals(byteArrayOf(0x00, 0x00, 0x05), uhfOffset.data)
        assertContentEquals(byteArrayOf(0x00, 0x60, 0x00), vhfOffset.data)

        // 0x0C 3 字节 BCD (100Hz 单位) 与 5 字节 BCD (1Hz 单位) 均应正确解码
        val reply3b = CivFrame(0xE0, 0xA4, 0x0C, data = byteArrayOf(0x25, 0x01, 0x00))
        assertEquals(12_500L, CivReplies.offsetFrequency(reply3b))
        val reply5b = CivFrame(0xE0, 0xA4, 0x0C, data = Frequency.encode(5_000_000L))
        assertEquals(5_000_000L, CivReplies.offsetFrequency(reply5b))
        val reply4b = CivFrame(0xE0, 0xA4, 0x0C, data = byteArrayOf(0x00, 0x00, 0x05, 0x00))
        assertNull(CivReplies.offsetFrequency(reply4b))
        val replyBadBcd = CivFrame(0xE0, 0xA4, 0x0C, data = byteArrayOf(0x0A, 0x00, 0x05))
        assertNull(CivReplies.offsetFrequency(replyBadBcd))

        // 0x0F 映射：0x00 / 0x10 = SIMPLEX，0x11 = DUP-，0x12 = DUP+，0x01 (SPLIT ON) = null
        assertEquals(DuplexMode.SIMPLEX, CivReplies.duplex(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x00))))
        assertEquals(DuplexMode.SIMPLEX, CivReplies.duplex(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x10))))
        assertEquals(DuplexMode.DUP_MINUS, CivReplies.duplex(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x11))))
        assertEquals(DuplexMode.DUP_PLUS, CivReplies.duplex(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x12))))
        assertNull(CivReplies.duplex(CivFrame(0xE0, 0xA4, 0x0F, data = byteArrayOf(0x01))))

        // 0x1C 0x03 实际发射频率读写
        val txQuery = CivCommands.readTxFrequency()
        assertEquals(0x1C, txQuery.command)
        assertEquals(0x03, txQuery.subCommand)
        assertEquals(0, txQuery.data.size)
        val txReply = CivFrame(0xE0, 0xA4, 0x1C, 0x03, data = Frequency.encode(431_862_500L))
        assertEquals(431_862_500L, CivReplies.txFrequency(txReply))
    }

    @Test
    fun toneTsqlAndDtcsEncodeDecodeRoundTrip() {
        val toneFrame = CivCommands.setToneFrequency(885)
        assertEquals(0x1B, toneFrame.command)
        assertEquals(0x00, toneFrame.subCommand)
        assertContentEquals(byteArrayOf(0x00, 0x08, 0x85.toByte()), toneFrame.data)
        assertEquals(885, CivReplies.toneFrequency(toneFrame))

        val tsqlFrame = CivCommands.setTsqlFrequency(1000)
        assertEquals(0x1B, tsqlFrame.command)
        assertEquals(0x01, tsqlFrame.subCommand)
        assertContentEquals(byteArrayOf(0x00, 0x10, 0x00), tsqlFrame.data)
        assertEquals(1000, CivReplies.tsqlFrequency(tsqlFrame))

        val dtcsFrame = CivCommands.setDtcsCode(23, DtcsPolarity.NORMAL_REVERSE)
        assertEquals(0x1B, dtcsFrame.command)
        assertEquals(0x02, dtcsFrame.subCommand)
        assertContentEquals(byteArrayOf(0x01, 0x00, 0x23), dtcsFrame.data)
        assertEquals(23 to DtcsPolarity.NORMAL_REVERSE, CivReplies.dtcsCode(dtcsFrame))
    }

    @Test
    fun vfoMemorySwitchAndReadOnlyMemoryChannelParseCleanly() {
        assertEquals(0x07, CivCommands.setVfoModeSelected().command)
        assertEquals(0, CivCommands.setVfoModeSelected().data.size)

        assertEquals(0x08, CivCommands.selectMemoryMode().command)
        assertContentEquals(byteArrayOf(0x00, 0x00), CivCommands.selectMemoryChannel(0).data)
        assertContentEquals(byteArrayOf(0x00, 0x12), CivCommands.selectMemoryChannel(12).data)
        assertContentEquals(byteArrayOf(0xA0.toByte(), 0x03), CivCommands.selectMemoryGroup(3).data)

        // 只读查询 1A 00 支持 CH 00
        val readCh0 = CivCommands.readMemoryChannel(group = 0, channel = 0)
        assertContentEquals(byteArrayOf(0x00, 0x00, 0x00), readCh0.data)

        // 只读查询 1A 00 仅包含 group(1B) + channel(2B)
        val readCmd = CivCommands.readMemoryChannel(group = 1, channel = 5)
        assertEquals(0x1A, readCmd.command)
        assertEquals(0x00, readCmd.subCommand)
        assertContentEquals(byteArrayOf(0x01, 0x00, 0x05), readCmd.data)

        // 空信道回包（0xFF）
        val emptyFrame = CivFrame(
            to = CivFrame.ADDRESS_CONTROLLER,
            from = CivFrame.ADDRESS_IC705,
            command = 0x1A,
            subCommand = 0x00,
            data = byteArrayOf(0x01, 0x00, 0x09, 0xFF.toByte())
        )
        val emptyInfo = CivReplies.memoryChannel(emptyFrame)
        assertNotNull(emptyInfo)
        assertTrue(emptyInfo!!.isEmpty)
        assertEquals(1, emptyInfo.group)
        assertEquals(9, emptyInfo.channel)

        // 非空只读信道完整解码
        val freqBytes = Frequency.encode(439_460_000L)
        val toneBytes = RepeaterPresets.encodeToneFrequency(885)
        val tsqlBytes = RepeaterPresets.encodeToneFrequency(885)
        val dtcsBytes = RepeaterPresets.encodeDtcs(23, DtcsPolarity.NORMAL_NORMAL)
        val nameBytes = "BJ-UHF  ".toByteArray(Charsets.US_ASCII)
        val payload = byteArrayOf(
            0x01, 0x00, 0x05,
            0x01, // DUP-
            freqBytes[0], freqBytes[1], freqBytes[2], freqBytes[3], freqBytes[4],
            Mode.FM.wire.toByte(),
            FilterSlot.FIL1.wire.toByte(),
            0x01, // TONE
            toneBytes[0], toneBytes[1], toneBytes[2],
            tsqlBytes[0], tsqlBytes[1], tsqlBytes[2],
            dtcsBytes[0], dtcsBytes[1], dtcsBytes[2]
        ) + nameBytes

        val validFrame = CivFrame(
            to = CivFrame.ADDRESS_CONTROLLER,
            from = CivFrame.ADDRESS_IC705,
            command = 0x1A,
            subCommand = 0x00,
            data = payload
        )
        val info = CivReplies.memoryChannel(validFrame)
        assertNotNull(info)
        assertFalse(info!!.isEmpty)
        assertEquals(439_460_000L, info.rxFrequencyHz)
        assertEquals(Mode.FM, info.mode)
        assertEquals(DuplexMode.DUP_MINUS, info.duplex)
        assertEquals(ToneMode.TONE, info.toneMode)
        assertEquals(885, info.toneTenthsHz)
        assertEquals("BJ-UHF", info.name)

        // 截断载荷安全返回 null
        assertNull(
            CivReplies.memoryChannel(
                CivFrame(
                    CivFrame.ADDRESS_CONTROLLER,
                    CivFrame.ADDRESS_IC705,
                    0x1A,
                    0x00,
                    byteArrayOf(0x01, 0x00)
                )
            )
        )

        // IC-705 完整版 1A 00 存储信道帧（>= 40 字节，含 DUP-、3B offset 5.000M、TONE 88.5Hz）
        val fullRx = Frequency.encode(436_862_500L)
        val fullTone = RepeaterPresets.encodeToneFrequency(885)
        val fullDtcs = RepeaterPresets.encodeDtcs(23, DtcsPolarity.NORMAL_NORMAL)
        val fullOffset = Frequency.encode(50_000L, bytes = 3) // 5.000 MHz (100Hz 单位)
        val fullPadding = ByteArray(14) { 0x00 }
        val fullName = "RPT-436.8625    ".toByteArray(Charsets.US_ASCII)
        val fullPayload = byteArrayOf(
            0x00, 0x00, 0x03,
            0x00, // select/split
            fullRx[0], fullRx[1], fullRx[2], fullRx[3], fullRx[4],
            Mode.FM.wire.toByte(),
            FilterSlot.FIL1.wire.toByte(),
            0x00, // data mode OFF
            0x11, // hi=1(DUP-), lo=1(TONE)
            fullTone[0], fullTone[1], fullTone[2],
            fullTone[0], fullTone[1], fullTone[2],
            fullDtcs[0], fullDtcs[1], fullDtcs[2],
            0x00, // digital squelch
            fullOffset[0], fullOffset[1], fullOffset[2]
        ) + fullPadding + fullName
        val fullInfo = CivReplies.memoryChannel(
            CivFrame(CivFrame.ADDRESS_CONTROLLER, CivFrame.ADDRESS_IC705, 0x1A, 0x00, fullPayload)
        )
        assertNotNull(fullInfo)
        assertFalse(fullInfo!!.isEmpty)
        assertEquals(436_862_500L, fullInfo.rxFrequencyHz)
        assertEquals(Mode.FM, fullInfo.mode)
        assertEquals(DuplexMode.DUP_MINUS, fullInfo.duplex)
        assertEquals(5_000_000L, fullInfo.offsetHz)
        assertEquals(ToneMode.TONE, fullInfo.toneMode)
        assertEquals(885, fullInfo.toneTenthsHz)
        assertEquals("RPT-436.8625", fullInfo.name)
    }
}
