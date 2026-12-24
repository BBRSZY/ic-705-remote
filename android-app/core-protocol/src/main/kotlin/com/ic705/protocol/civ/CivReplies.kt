package com.ic705.protocol.civ

import com.ic705.protocol.scope.ScopeMode

/** 0x26 回帧解出的 VFO 状态。 */
data class VfoModeState(val mode: Mode, val data: Boolean, val filter: FilterSlot)

/** 0x15 回帧解出的表项。 */
data class MeterReply(val subCommand: Int, val raw: Int)

/** 0x14 回帧解出的电平项。 */
data class LevelReply(val subCommand: Int, val raw: Int)

/**
 * 电台回帧的解码器。所有解码都做长度与 BCD 合法性检查，非法返回 null；
 * 调用方必须把 null 当作“这帧没用/坏了”，不能拿默认值继续。
 */
object CivReplies {

    /** 0x03 / 0x00 回帧：频率。 */
    fun frequency(frame: CivFrame): Long? {
        if (frame.command != 0x03 && frame.command != 0x00) return null
        if (frame.data.size < 5) return null
        return Frequency.decode(frame.data, 0, 5)
    }

    /** 0x25 回帧：选中/未选中 VFO 的频率。 */
    fun vfoFrequency(frame: CivFrame): Long? {
        if (frame.command != 0x25 || frame.subCommand == null) return null
        if (frame.data.size < 5) return null
        return Frequency.decode(frame.data, 0, 5)
    }

    /** 0x26 回帧：模式 + DATA + 滤波挡位。 */
    fun vfoMode(frame: CivFrame): VfoModeState? {
        if (frame.command != 0x26) return null
        if (frame.data.size < 3) return null
        val mode = Mode.fromWire(frame.data[0].toInt() and 0xFF) ?: return null
        val data = (frame.data[1].toInt() and 0xFF) == 0x01
        val filter = FilterSlot.fromWire(frame.data[2].toInt() and 0xFF) ?: return null
        return VfoModeState(mode, data, filter)
    }

    /** 0x04 / 0x01 回帧：仅模式字节。 */
    fun mode(frame: CivFrame): Mode? {
        if (frame.command != 0x04 && frame.command != 0x01) return null
        if (frame.data.isEmpty()) return null
        return Mode.fromWire(frame.data[0].toInt() and 0xFF)
    }

    /** 0x14 回帧：电平。 */
    fun level(frame: CivFrame): LevelReply? {
        if (frame.command != 0x14) return null
        val sub = frame.subCommand ?: return null
        val raw = Bcd.decodeLevel(frame.data) ?: return null
        return LevelReply(sub, raw)
    }

    /** 0x15 回帧：表值。 */
    fun meter(frame: CivFrame): MeterReply? {
        if (frame.command != 0x15) return null
        val sub = frame.subCommand ?: return null
        val raw = Bcd.decodeLevel(frame.data) ?: return null
        return MeterReply(sub, raw)
    }

    /**
     * 0x15 0x01 回帧：静噪开闭状态（true = 静噪打开/有信号，false = 静噪关闭）。
     * 兼容 1 字节 (00/01) 与 2 字节大端 BCD (00 00 / 00 01) 应答；非法值返回 null。
     */
    fun squelchOpen(frame: CivFrame): Boolean? {
        if (frame.command != 0x15 || frame.subCommand != CivCommands.METER_SQUELCH_STATUS) return null
        return when (frame.data.size) {
            1 -> when (frame.data[0].toInt() and 0xFF) {
                0x00 -> false
                0x01 -> true
                else -> null
            }
            in 2..Int.MAX_VALUE -> when (Bcd.decodeLevel(frame.data)) {
                0 -> false
                1 -> true
                else -> null
            }
            else -> null
        }
    }

    /** 0x16 回帧：功能开关状态。 */
    fun function(frame: CivFrame): Pair<Int, Int>? {
        if (frame.command != 0x16) return null
        val sub = frame.subCommand ?: return null
        if (frame.data.isEmpty()) return null
        return sub to (frame.data[0].toInt() and 0xFF)
    }

    /** 0x16 0x12 回帧：AGC 时间常数档位（01=FAST, 02=MID, 03=SLOW）。 */
    fun agcMode(frame: CivFrame): AgcMode? {
        val (sub, value) = function(frame) ?: return null
        if (sub != CivCommands.FUNC_AGC) return null
        return AgcMode.fromWire(value)
    }

    /** 0x11 回帧：衰减器 dB。 */
    fun attenuator(frame: CivFrame): Int? {
        if (frame.command != 0x11 || frame.data.isEmpty()) return null
        return Bcd.decodeByte(frame.data[0])
    }

    /** 0x1A 0x03 回帧：滤波带宽代码。应答字节数待实测，先取首字节。 */
    fun filterWidth(frame: CivFrame): Int? {
        if (frame.command != 0x1A || frame.subCommand != 0x03) return null
        if (frame.data.isEmpty()) return null
        return Bcd.decodeByte(frame.data[0])
    }

    /** 0x27 0x14 回帧：频谱模式（0000=CENTER, 0001=FIX, 0002=SCROLL-C, 0003=SCROLL-F）。 */
    fun scopeMode(frame: CivFrame): ScopeMode? {
        if (frame.command != 0x27 || frame.subCommand != CivCommands.SCOPE_MODE) return null
        val raw = when (frame.data.size) {
            1 -> Bcd.decodeByte(frame.data[0])
            2 -> Bcd.decodeLevel(frame.data)
            else -> null
        } ?: return null
        return ScopeMode.fromWire(raw)
    }

    /** 0x27 0x16 回帧：FIX 边缘号（0001..0004）。 */
    fun scopeEdgeNumber(frame: CivFrame): Int? {
        if (frame.command != 0x27 || frame.subCommand != CivCommands.SCOPE_EDGE_NUMBER) return null
        val raw = when (frame.data.size) {
            1 -> Bcd.decodeByte(frame.data[0])
            2 -> Bcd.decodeLevel(frame.data)
            else -> null
        } ?: return null
        return raw.takeIf { it in 1..4 }
    }

    /** 0xFB = 电台确认 OK；0xFA = NG。 */
    fun isAck(frame: CivFrame): Boolean = frame.command == 0xFB && frame.data.isEmpty()

    fun isNg(frame: CivFrame): Boolean = frame.command == 0xFA && frame.data.isEmpty()

    // ---- 阶段 8A：中继与只读存储信道回帧 ----

    /** 0x0F 回帧：Simplex(0x00/0x10) / DUP-(0x11) / DUP+(0x12)；0x01 SPLIT ON 返回 null。 */
    fun duplex(frame: CivFrame): DuplexMode? {
        if (frame.command != 0x0F || frame.data.isEmpty()) return null
        return DuplexMode.fromWire(frame.data[0].toInt() and 0xFF)
    }

    /**
     * 0x0C / 0x0D 回帧：频差偏移量 (Hz)。
     * 兼容 IC-705 标准 3 字节小端 BCD（100 Hz 单位）以及旧版/扩展 5 字节小端 BCD（1 Hz 单位）。
     */
    fun offsetFrequency(frame: CivFrame): Long? {
        if (frame.command != 0x0C && frame.command != 0x0D) return null
        return when (frame.data.size) {
            3 -> Frequency.decode(frame.data, 0, 3)?.times(100L)
            5 -> Frequency.decode(frame.data, 0, 5)
            else -> if (frame.data.size > 5) Frequency.decode(frame.data, 0, 5) else null
        }
    }

    /** 0x1C 0x03 回帧：实际发射频率（5 字节小端 BCD，Hz）。 */
    fun txFrequency(frame: CivFrame): Long? {
        if (frame.command != 0x1C || frame.subCommand != 0x03) return null
        if (frame.data.size < 5) return null
        return Frequency.decode(frame.data, 0, 5)
    }

    /** 0x1B 0x00 回帧：TONE 频率（0.1 Hz 整数）。 */
    fun toneFrequency(frame: CivFrame): Int? {
        if (frame.command != 0x1B || frame.subCommand != 0x00) return null
        return RepeaterPresets.decodeToneFrequency(frame.data)
    }

    /** 0x1B 0x01 回帧：TSQL 频率（0.1 Hz 整数）。 */
    fun tsqlFrequency(frame: CivFrame): Int? {
        if (frame.command != 0x1B || frame.subCommand != 0x01) return null
        return RepeaterPresets.decodeToneFrequency(frame.data)
    }

    /** 0x1B 0x02 回帧：DTCS 码与极性。 */
    fun dtcsCode(frame: CivFrame): Pair<Int, DtcsPolarity>? {
        if (frame.command != 0x1B || frame.subCommand != 0x02) return null
        return RepeaterPresets.decodeDtcs(frame.data)
    }

    /** 0x1A 0x00 回帧：只读存储信道详情。 */
    fun memoryChannel(frame: CivFrame): MemoryChannelInfo? = MemoryChannelParser.parse(frame)

    /**
     * 0x1A 0x05 0x01 0x18 <00..03> 回帧：严格校验菜单号与枚举范围，不匹配返回 null。
     */
    fun dataOffMod(frame: CivFrame): DataOffModInput? {
        if (frame.command != 0x1A || frame.subCommand != CivCommands.SET_MENU_SUB) return null
        if (frame.data.size != 3) return null
        val hi = frame.data[0].toInt() and 0xFF
        val lo = frame.data[1].toInt() and 0xFF
        if (hi != CivCommands.MENU_DATA_OFF_MOD_HI || lo != CivCommands.MENU_DATA_OFF_MOD_LO) return null
        return DataOffModInput.fromWire(frame.data[2].toInt() and 0xFF)
    }
}
