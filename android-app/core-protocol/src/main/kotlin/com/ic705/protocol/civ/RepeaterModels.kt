package com.ic705.protocol.civ

/**
 * 中继差频方向（对应 CI-V 0x0F）。
 */
enum class DuplexMode(val wire: Int, val label: String) {
    SIMPLEX(0x00, "Simplex"),
    DUP_MINUS(0x11, "DUP-"),
    DUP_PLUS(0x12, "DUP+");

    companion object {
        /**
         * IC-705 CI-V 0x0F:
         * - 0x00 = Split OFF / Simplex
         * - 0x10 = Cancel DUP (Simplex)
         * - 0x11 = DUP-
         * - 0x12 = DUP+
         * Note: 0x01 (Split ON) returns null so callers do not clobber repeater duplex state.
         */
        fun fromWire(wire: Int): DuplexMode? = when (wire and 0xFF) {
            0x00, 0x10 -> SIMPLEX
            0x11 -> DUP_MINUS
            0x12 -> DUP_PLUS
            else -> null
        }
    }
}

/**
 * 中继亚音模式（对应 CI-V 0x16 42/43/4B 互斥组合）。
 */
enum class ToneMode(val label: String) {
    OFF("关闭"),
    TONE("TONE"),
    TSQL("TSQL"),
    DTCS("DTCS")
}

/**
 * DTCS 数字亚音收发极性（对应 CI-V 0x1B 0x02 首字节）。
 */
enum class DtcsPolarity(val wire: Int, val label: String) {
    NORMAL_NORMAL(0x00, "N/N"),
    NORMAL_REVERSE(0x01, "N/R"),
    REVERSE_NORMAL(0x10, "R/N"),
    REVERSE_REVERSE(0x11, "R/R");

    companion object {
        fun fromWire(wire: Int): DtcsPolarity? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 城市 U/V 中继常用预设常量与标准 50 组 CTCSS / 104 组 DTCS 码表及 BCD 编解码。
 */
object RepeaterPresets {
    const val VHF_OFFSET_HZ: Long = 600_000L
    const val UHF_OFFSET_HZ: Long = 5_000_000L

    /** 标准 50 组 CTCSS 模拟亚音频率（单位 0.1 Hz，如 885 = 88.5 Hz）。 */
    val CTCSS_TENTHS_HZ: List<Int> = listOf(
        670, 693, 719, 744, 770, 797, 825, 854, 885, 915,
        948, 974, 1000, 1035, 1072, 1109, 1148, 1188, 1230, 1273,
        1318, 1365, 1413, 1462, 1514, 1567, 1598, 1622, 1655, 1679,
        1713, 1738, 1773, 1799, 1835, 1862, 1899, 1928, 1966, 1995,
        2035, 2065, 2107, 2181, 2257, 2291, 2336, 2418, 2503, 2541
    )

    /** 标准 104 组 DTCS 数字亚音码。 */
    val DTCS_CODES: List<Int> = listOf(
        23, 25, 26, 31, 32, 36, 43, 47, 51, 53, 54, 65, 71, 72, 73, 74,
        114, 115, 116, 122, 125, 131, 132, 134, 143, 145, 152, 155, 156, 162, 165, 172, 174,
        205, 212, 223, 225, 226, 243, 244, 245, 246, 251, 252, 255, 261, 263, 265, 266, 271, 274,
        306, 311, 315, 325, 331, 332, 343, 346, 351, 356, 364, 365, 371,
        411, 412, 413, 423, 431, 432, 445, 446, 452, 454, 455, 462, 464, 465, 466,
        503, 506, 516, 523, 526, 532, 546, 565,
        606, 612, 624, 627, 631, 632, 654, 662, 664,
        703, 712, 723, 731, 732, 734, 743, 754
    )

    fun formatCtcss(tenthsHz: Int): String = "${tenthsHz / 10}.${tenthsHz % 10} Hz"

    fun formatDtcs(code: Int, polarity: DtcsPolarity): String =
        "${code.toString().padStart(3, '0')} (${polarity.label})"

    /** 0x1B 0x00/0x01：编码为 `00 <2B BE BCD>`，单位 0.1 Hz（如 88.5 Hz -> 00 08 85）。 */
    fun encodeToneFrequency(tenthsHz: Int): ByteArray {
        require(tenthsHz in 600..2600) { "CTCSS frequency out of range (0.1 Hz): $tenthsHz" }
        val high = (((tenthsHz / 1000) % 10) shl 4) or ((tenthsHz / 100) % 10)
        val low = (((tenthsHz / 10) % 10) shl 4) or (tenthsHz % 10)
        return byteArrayOf(0x00, high.toByte(), low.toByte())
    }

    /** 0x1B 0x00/0x01：解码 3 字节为 0.1 Hz 整数，非法返回 null。 */
    fun decodeToneFrequency(data: ByteArray, offset: Int = 0): Int? {
        if (offset < 0 || data.size < offset + 3) return null
        val b1 = Bcd.decodeByte(data[offset + 1]) ?: return null
        val b2 = Bcd.decodeByte(data[offset + 2]) ?: return null
        return b1 * 100 + b2
    }

    /** 0x1B 0x02：编码为 `<极性> <2B BE BCD>`（如 023 N/N -> 00 00 23）。 */
    fun encodeDtcs(code: Int, polarity: DtcsPolarity): ByteArray {
        require(code in 1..777) { "DTCS code out of range: $code" }
        val high = (code / 100) % 10
        val low = (((code / 10) % 10) shl 4) or (code % 10)
        return byteArrayOf(polarity.wire.toByte(), high.toByte(), low.toByte())
    }

    /** 0x1B 0x02：解码 3 字节为 `(code, polarity)`，非法返回 null。 */
    fun decodeDtcs(data: ByteArray, offset: Int = 0): Pair<Int, DtcsPolarity>? {
        if (offset < 0 || data.size < offset + 3) return null
        val polarity = DtcsPolarity.fromWire(data[offset].toInt() and 0xFF) ?: return null
        val high = Bcd.decodeByte(data[offset + 1]) ?: return null
        val low = Bcd.decodeByte(data[offset + 2]) ?: return null
        return (high * 100 + low) to polarity
    }
}

/**
 * 1A 00 只读解析出的普通存储信道信息（严禁写回电台）。
 */
data class MemoryChannelInfo(
    val group: Int,
    val channel: Int,
    val isEmpty: Boolean,
    val rxFrequencyHz: Long? = null,
    val mode: Mode? = null,
    val filter: FilterSlot? = null,
    val dataMode: Boolean = false,
    val duplex: DuplexMode = DuplexMode.SIMPLEX,
    val toneMode: ToneMode = ToneMode.OFF,
    val toneTenthsHz: Int? = null,
    val dtcsCode: Int? = null,
    val dtcsPolarity: DtcsPolarity? = null,
    val name: String = "",
    val offsetHz: Long? = null
)

/**
 * 1A 00 普通存储信道只读解码器。
 */
object MemoryChannelParser {

    fun parse(frame: CivFrame): MemoryChannelInfo? {
        if (frame.command != 0x1A || frame.subCommand != 0x00) return null
        val data = frame.data
        if (data.size < 4) return null

        val group = Bcd.decodeByte(data[0]) ?: return null
        val chHigh = Bcd.decodeByte(data[1]) ?: return null
        val chLow = Bcd.decodeByte(data[2]) ?: return null
        val channel = chHigh * 100 + chLow

        if ((data[3].toInt() and 0xFF) == 0xFF) {
            return MemoryChannelInfo(group = group, channel = channel, isEmpty = true)
        }
        if (data.size < 11) return null

        // IC-705 完整 1A 00 存储信道帧通常 >= 40 字节：
        // [0]=group, [1..2]=ch(BE BCD), [3]=select/split, [4..8]=rxFreq(5B LE BCD),
        // [9]=mode, [10]=filter, [11]=dataMode(00/01), [12]=dup/tone(hi:0/1/2, lo:0/1/2/3),
        // [13..15]=tone(3B), [16..18]=tsql(3B), [19..21]=dtcs(3B), [22]=dvSql, [23..25]=offset(3B LE BCD, 100Hz)
        if (data.size >= 40 && (data[11].toInt() and 0xFF) in 0..1) {
            val rxFreq = Frequency.decode(data, 4, 5)
            val mode = Mode.fromWire(data[9].toInt() and 0xFF)
            val filter = FilterSlot.fromWire(data[10].toInt() and 0xFF)
            val dataMode = (data[11].toInt() and 0xFF) == 0x01
            val dupTone = data[12].toInt() and 0xFF
            val dupNibble = (dupTone ushr 4) and 0x0F
            val toneNibble = dupTone and 0x0F
            val duplex = when (dupNibble) {
                0x01 -> DuplexMode.DUP_MINUS
                0x02 -> DuplexMode.DUP_PLUS
                else -> DuplexMode.SIMPLEX
            }
            val toneMode = when (toneNibble) {
                0x01 -> ToneMode.TONE
                0x02 -> ToneMode.TSQL
                0x03 -> ToneMode.DTCS
                else -> ToneMode.OFF
            }
            val toneTenths = RepeaterPresets.decodeToneFrequency(data, 13)
            val tsqlTenths = RepeaterPresets.decodeToneFrequency(data, 16)
            val dtcs = RepeaterPresets.decodeDtcs(data, 19)
            val rawOffset = Frequency.decode(data, 23, 3)?.times(100L)
            val offsetHz = rawOffset?.takeIf { it in 0L..50_000_000L }
            val resolvedToneTenths = when (toneMode) {
                ToneMode.TSQL -> tsqlTenths ?: toneTenths
                else -> toneTenths
            }
            val nameStart = (data.size - 16).coerceAtLeast(26)
            val name = data.copyOfRange(nameStart, data.size)
                .map { b -> (b.toInt() and 0xFF).let { if (it in 0x20..0x7E) it.toChar() else ' ' } }
                .joinToString("")
                .trim()
            return MemoryChannelInfo(
                group = group,
                channel = channel,
                isEmpty = false,
                rxFrequencyHz = rxFreq,
                mode = mode,
                filter = filter,
                dataMode = dataMode,
                duplex = duplex,
                toneMode = toneMode,
                toneTenthsHz = resolvedToneTenths,
                dtcsCode = dtcs?.first,
                dtcsPolarity = dtcs?.second,
                name = name,
                offsetHz = offsetHz
            )
        }

        // 兼容精简版布局（<= 39 字节）
        val selectSplit = data[3].toInt() and 0xFF
        val duplex = when (selectSplit and 0x0F) {
            0x01 -> DuplexMode.DUP_MINUS
            0x02 -> DuplexMode.DUP_PLUS
            else -> DuplexMode.SIMPLEX
        }
        val rxFreq = Frequency.decode(data, 4, 5)
        val mode = Mode.fromWire(data[9].toInt() and 0xFF)
        val filter = FilterSlot.fromWire(data[10].toInt() and 0xFF)
        val dataTone = if (data.size >= 12) data[11].toInt() and 0xFF else 0
        val dataMode = (dataTone and 0x10) != 0
        val toneMode = when (dataTone and 0x0F) {
            0x01 -> ToneMode.TONE
            0x02 -> ToneMode.TSQL
            0x03 -> ToneMode.DTCS
            else -> ToneMode.OFF
        }
        val toneTenths = if (data.size >= 15) RepeaterPresets.decodeToneFrequency(data, 12) else null
        val tsqlTenths = if (data.size >= 18) RepeaterPresets.decodeToneFrequency(data, 15) else null
        val dtcs = if (data.size >= 21) RepeaterPresets.decodeDtcs(data, 18) else null
        val resolvedToneTenths = when (toneMode) {
            ToneMode.TSQL -> tsqlTenths ?: toneTenths
            else -> toneTenths
        }
        val name = if (data.size > 21) {
            data.copyOfRange(21, data.size)
                .map { b -> (b.toInt() and 0xFF).let { if (it in 0x20..0x7E) it.toChar() else ' ' } }
                .joinToString("")
                .trim()
        } else {
            ""
        }
        return MemoryChannelInfo(
            group = group,
            channel = channel,
            isEmpty = false,
            rxFrequencyHz = rxFreq,
            mode = mode,
            filter = filter,
            dataMode = dataMode,
            duplex = duplex,
            toneMode = toneMode,
            toneTenthsHz = resolvedToneTenths,
            dtcsCode = dtcs?.first,
            dtcsPolarity = dtcs?.second,
            name = name,
            offsetHz = null
        )
    }
}
