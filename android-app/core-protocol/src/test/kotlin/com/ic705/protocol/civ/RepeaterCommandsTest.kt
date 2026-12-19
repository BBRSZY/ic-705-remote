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
        val dupMinus = CivCommands.setDuplexMode(DuplexMode.DUP_MINUS)
        assertEquals(0x0F, dupMinus.command)
        assertEquals(0x11, dupMinus.data[0].toInt() and 0xFF)
        assertEquals(DuplexMode.DUP_MINUS, CivReplies.duplex(dupMinus))

        val vhfOffset = CivCommands.setOffsetFrequency(RepeaterPresets.VHF_OFFSET_HZ)
        assertEquals(0x0D, vhfOffset.command)
        assertEquals(600_000L, CivReplies.offsetFrequency(vhfOffset))

        val uhfOffset = CivCommands.setOffsetFrequency(RepeaterPresets.UHF_OFFSET_HZ)
        assertEquals(5_000_000L, CivReplies.offsetFrequency(uhfOffset))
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
        assertContentEquals(byteArrayOf(0x00, 0x12), CivCommands.selectMemoryChannel(12).data)
        assertContentEquals(byteArrayOf(0xA0.toByte(), 0x03), CivCommands.selectMemoryGroup(3).data)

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
    }
}
