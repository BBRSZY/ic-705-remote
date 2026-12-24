package com.ic705.protocol.civ

import com.ic705.protocol.scope.ScopeFixedEdgeWindow
import com.ic705.protocol.scope.ScopeMode

/**
 * IC-705 SET > Connectors > MOD Input > DATA OFF MOD (0x1A 0x05 0x01 0x18) 枚举。
 * 经真机只读探针实测（02=MIC,USB, 03=WLAN）及 IC-705 CI-V 参考手册（A7560-8EX-6）双重核实。
 */
enum class DataOffModInput(val wire: Int, val label: String) {
    MIC(0x00, "MIC"),
    USB(0x01, "USB"),
    MIC_USB(0x02, "MIC,USB"),
    WLAN(0x03, "WLAN");

    companion object {
        fun fromWire(wire: Int): DataOffModInput? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * CI-V 命令构造器。每条命令的字节形状都由 docs/civ_commands.md 记录并与
 * hamlib / AetherSDR 源码核对过；新增命令必须先补文档再写代码。
 *
 * 所有构造器默认发往 IC-705 (0xA4)，来自控制器 (0xE0)。
 */
object CivCommands {

    const val LEVEL_AF = 0x01
    const val LEVEL_RF = 0x02
    const val LEVEL_SQL = 0x03
    const val LEVEL_RF_POWER = 0x0A
    const val LEVEL_COMP = 0x0E

    const val METER_SQUELCH_STATUS = 0x01
    const val METER_S_METER = 0x02
    const val METER_OVERFLOW = 0x07
    const val METER_POWER = 0x11
    const val METER_SWR = 0x12
    const val METER_ALC = 0x13
    const val METER_COMP = 0x14
    const val METER_VD = 0x15
    const val METER_ID = 0x16

    const val FUNC_PREAMP = 0x02
    const val FUNC_AGC = 0x12
    const val FUNC_NB = 0x22
    const val FUNC_NR = 0x40
    const val FUNC_ANF = 0x41
    const val FUNC_COMP = 0x44
    const val FUNC_MONITOR = 0x45
    const val FUNC_VOX = 0x46
    const val FUNC_MANUAL_NOTCH = 0x48
    const val FUNC_DIAL_LOCK = 0x50
    const val FUNC_TONE = 0x42
    const val FUNC_TSQL = 0x43
    const val FUNC_DTCS = 0x4B

    const val SCOPE_ON_OFF = 0x10
    const val SCOPE_DATA_OUTPUT = 0x11
    const val SCOPE_MODE = 0x14
    const val SCOPE_SPAN = 0x15
    const val SCOPE_EDGE_NUMBER = 0x16
    const val SCOPE_HOLD = 0x17
    const val SCOPE_REFERENCE = 0x19
    const val SCOPE_SWEEP_SPEED = 0x1A
    const val SCOPE_FIXED_EDGE = 0x1E

    const val SET_MENU_SUB = 0x05
    const val MENU_DATA_OFF_MOD_HI = 0x01
    const val MENU_DATA_OFF_MOD_LO = 0x18

    private fun frame(
        command: Int,
        sub: Int? = null,
        data: ByteArray = ByteArray(0),
        to: Int = CivFrame.ADDRESS_IC705
    ) = CivFrame(to, CivFrame.ADDRESS_CONTROLLER, command, sub, data)

    private fun levelFrame(sub: Int, raw: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(raw in 0..255) { "level raw out of range: $raw" }
        return frame(0x14, sub, Bcd.encodeLevel(raw), to)
    }

    // ---- 频率 ----

    fun readFrequency(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x03, to = to)

    fun setFrequency(hz: Long, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x05, data = Frequency.encode(hz), to = to)

    /** 0x25：选中(00)/未选中(01) VFO 的频率，异频工作时读发射频率用。 */
    fun readVfoFrequency(vfo: CivVfo, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x25, vfo.wire, to = to)

    fun writeVfoFrequency(vfo: CivVfo, hz: Long, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x25, vfo.wire, Frequency.encode(hz), to = to)

    // ---- 模式 / 滤波 ----

    fun readMode(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x04, to = to)

    fun setMode(mode: Mode, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x06, data = byteArrayOf(mode.wire.toByte()), to = to)

    fun readVfoMode(vfo: CivVfo = CivVfo.SELECTED, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x26, vfo.wire, to = to)

    /**
     * 0x26 一次写回“模式 + DATA 标志 + 滤波挡位”。
     * 分开写 0x06 会把电台上的 DATA 标志清掉，所以这是唯一的模式写入口。
     */
    fun setVfoMode(
        mode: Mode,
        data: Boolean = false,
        filter: FilterSlot = FilterSlot.FIL1,
        vfo: CivVfo = CivVfo.SELECTED,
        to: Int = CivFrame.ADDRESS_IC705
    ): CivFrame = frame(
        0x26,
        vfo.wire,
        byteArrayOf(mode.wire.toByte(), if (data) 1 else 0, filter.wire.toByte()),
        to = to
    )

    /** 1A 03：滤波器带宽代码 0..49，写成 BCD 字节。 */
    fun readFilterWidth(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x1A, 0x03, to = to)

    fun setFilterWidth(code: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x1A, 0x03, byteArrayOf(Bcd.encodeByte(code)), to = to)

    // ---- 电平 / 表 ----

    fun readLevel(sub: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x14, sub, to = to)

    fun setLevel(sub: Int, raw: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame = levelFrame(sub, raw, to)

    fun readMeter(sub: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x15, sub, to = to)

    /** 0x15 0x01：查询静噪开闭状态（0x00 关闭，0x01 打开）。 */
    fun readSquelchStatus(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        readMeter(METER_SQUELCH_STATUS, to)

    /** 0x15 0x12：查询 SWR 表读数。 */
    fun readSwrMeter(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        readMeter(METER_SWR, to)

    // ---- 功能 ----

    fun readFunction(sub: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x16, sub, to = to)

    fun setFunction(sub: Int, value: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x16, sub, byteArrayOf(value.toByte()), to = to)

    fun readAgcMode(to: Int = CivFrame.ADDRESS_IC705): CivFrame = readFunction(FUNC_AGC, to = to)

    fun setAgcMode(mode: AgcMode, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        setFunction(FUNC_AGC, mode.wire, to = to)

    /** 0x11：衰减器，**不带子命令**，数据就是 BCD dB 值。 */
    fun setAttenuator(db: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x11, data = byteArrayOf(Bcd.encodeByte(db)), to = to)

    // ---- VFO / SPLIT ----

    /** 0x07：00 = VFO A，01 = VFO B。 */
    fun selectVfo(vfoA: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x07, data = byteArrayOf(if (vfoA) 0x00 else 0x01), to = to)

    /** 0x0F：00 关，01 开。 */
    fun setSplit(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x0F, data = byteArrayOf(if (on) 0x01 else 0x00), to = to)

    // ---- 发射 ----

    fun setPtt(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x1C, 0x00, byteArrayOf(if (on) 0x01 else 0x00), to = to)

    /** 0x1C 0x03：只读查询实际发射频率（5 字节小端 BCD，1 Hz 分辨率）。 */
    fun readTxFrequency(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x1C, 0x03, to = to)

    // ---- 频谱 ----

    fun setScopeOn(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x27, SCOPE_ON_OFF, byteArrayOf(if (on) 0x01 else 0x00), to = to)

    fun setScopeDataOutput(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x27, SCOPE_DATA_OUTPUT, byteArrayOf(if (on) 0x01 else 0x00), to = to)

    /** 0x27 14：读取当前频谱模式。 */
    fun readScopeMode(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x27, SCOPE_MODE, to = to)

    /** 0x27 14：两个 BCD 字节，0000=Center，0001=Fixed，0002=SCROLL-C，0003=SCROLL-F。 */
    fun setScopeMode(mode: ScopeMode, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x27, SCOPE_MODE, Bcd.encodeLevel(mode.wire), to = to)

    /** 0x27 14：兼容布尔重载，true = Center，false = Fixed。 */
    fun setScopeMode(center: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        setScopeMode(if (center) ScopeMode.CENTER else ScopeMode.FIXED, to = to)

    /**
     * 0x27 15：**六个数据字节**——前导固定 0x00，再跟 5 字节 BCD 跨度。
     * 少这个前导，电台不报错、不回 NG，只是静默忽略（表现为“缩放没反应”）。
     */
    fun setScopeSpan(hz: Long, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(hz > 0) { "span must be positive: $hz" }
        return frame(0x27, SCOPE_SPAN, byteArrayOf(0x00) + Frequency.encode(hz), to = to)
    }

    /** 0x27 16：FIX 边缘号 0001..0004（2 字节 BCD）。 */
    fun setScopeEdgeNumber(edge: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(edge in 1..4) { "edge number out of range: $edge" }
        return frame(0x27, SCOPE_EDGE_NUMBER, Bcd.encodeLevel(edge), to = to)
    }

    /**
     * 0x27 1E：FIX 边缘频率设置（字典 3.44，共 12 字节）：
     * ① 频段代码 01..17（1B BCD）+ ② 边缘号（仅允许 04）+ ③~⑦ 下限（5B BCD）+ ⑧~⑫ 上限（5B BCD）。
     */
    fun setScopeFixedEdge4(window: ScopeFixedEdgeWindow, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(window.bandCode in 1..17) { "bandCode out of range: ${window.bandCode}" }
        require(window.edgeNumber == 4) { "only Edge 4 is permitted: ${window.edgeNumber}" }
        require(window.highHz > window.lowHz) { "invalid edge window: ${window.lowHz}..${window.highHz}" }
        val data = byteArrayOf(
            Bcd.encodeByte(window.bandCode),
            Bcd.encodeByte(window.edgeNumber)
        ) + Frequency.encode(window.lowHz) + Frequency.encode(window.highHz)
        return frame(0x27, SCOPE_FIXED_EDGE, data, to = to)
    }

    fun setScopeHold(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x27, SCOPE_HOLD, byteArrayOf(if (on) 0x01 else 0x00), to = to)

    /**
     * 0x27 19：REF 电平，-20.0..+20.0 dB，0.5 dB 步进。
     * 四字节：00 + 2 字节 BCD 幅度（10/1/0.1/0.01，末位固定 0）+ 符号（00 正 / 01 负）。
     * 把符号编进幅度是最常见的错误，会得到偏 20 dB 的参考电平。
     */
    fun setScopeReference(db: Double, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        val clamped = db.coerceIn(-20.0, 20.0)
        val halfSteps = kotlin.math.round(kotlin.math.abs(clamped) * 2.0).toInt()
        // 四个十进制位，单位 0.01 dB：20.50 dB -> 2050 -> 20 50。
        val scaled = halfSteps * 5
        val magnitude = byteArrayOf(
            0x00,
            (((scaled / 100) % 10) shl 4 or ((scaled / 10) % 10)).toByte(),
            (((scaled % 10) shl 4) or 0).toByte(),
            if (clamped < 0) 0x01 else 0x00
        )
        return frame(0x27, SCOPE_REFERENCE, magnitude, to = to)
    }

    /** 0x27 1A：扫描速度 0000..0002（两字节 BCD）。 */
    fun setScopeSweepSpeed(speed: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(speed in 0..2) { "sweep speed out of range: $speed" }
        return frame(0x27, SCOPE_SWEEP_SPEED, Bcd.encodeLevel(speed), to = to)
    }

    // ---- 杂项 ----

    fun readId(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x19, 0x00, to = to)

    // ---- 阶段 8A：中继差频、频差、亚音与只读普通存储信道 ----

    fun readSplitOrDuplex(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x0F, to = to)

    fun setDuplexMode(duplex: DuplexMode, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x0F, data = byteArrayOf(duplex.wire.toByte()), to = to)

    fun readOffsetFrequency(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x0C, to = to)

    /**
     * 0x0D：设置中继频差值（Hz）。
     * IC-705 规范为 3 字节小端 BCD（100 Hz 分辨率：100Hz/1kHz, 10kHz/100kHz, 1MHz/10MHz）。
     */
    fun setOffsetFrequency(offsetHz: Long, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(offsetHz >= 0L) { "offsetHz must be non-negative: $offsetHz" }
        val hundredHz = ((offsetHz + 50L) / 100L).coerceAtMost(999_999L)
        return frame(0x0D, data = Frequency.encode(hundredHz, bytes = 3), to = to)
    }

    fun readToneFrequency(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x1B, 0x00, to = to)

    fun setToneFrequency(tenthsHz: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x1B, 0x00, RepeaterPresets.encodeToneFrequency(tenthsHz), to = to)

    fun readTsqlFrequency(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x1B, 0x01, to = to)

    fun setTsqlFrequency(tenthsHz: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(0x1B, 0x01, RepeaterPresets.encodeToneFrequency(tenthsHz), to = to)

    fun readDtcsCode(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x1B, 0x02, to = to)

    fun setDtcsCode(
        code: Int,
        polarity: DtcsPolarity = DtcsPolarity.NORMAL_NORMAL,
        to: Int = CivFrame.ADDRESS_IC705
    ): CivFrame = frame(0x1B, 0x02, RepeaterPresets.encodeDtcs(code, polarity), to = to)

    /** 0x07 无数据：切回 VFO 模式。 */
    fun setVfoModeSelected(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x07, to = to)

    /** 0x08 无数据：切入 Memory 存储模式。 */
    fun selectMemoryMode(to: Int = CivFrame.ADDRESS_IC705): CivFrame = frame(0x08, to = to)

    /** 0x08 <2B BE BCD 信道号>：选择普通存储信道（0..99，兼容 100..109 扩展信道）。 */
    fun selectMemoryChannel(channel: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(channel in 0..109) { "memory channel out of range: $channel" }
        val high = Bcd.encodeByte(channel / 100)
        val low = Bcd.encodeByte(channel % 100)
        return frame(0x08, data = byteArrayOf(high, low), to = to)
    }

    /** 0x08 0xA0 <1B BCD 分组号>：选择普通存储信道分组（0..99）。 */
    fun selectMemoryGroup(group: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame {
        require(group in 0..99) { "memory group out of range: $group" }
        return frame(0x08, data = byteArrayOf(0xA0.toByte(), Bcd.encodeByte(group)), to = to)
    }

    /**
     * 0x1A 0x00 只读查询普通存储信道内容。
     * 安全红线：仅构造只读查询帧，绝不提供任何写/改/清存储信道命令。
     */
    fun readMemoryChannel(
        group: Int,
        channel: Int,
        to: Int = CivFrame.ADDRESS_IC705
    ): CivFrame {
        require(group in 0..99) { "memory group out of range: $group" }
        require(channel in 0..109) { "memory channel out of range: $channel" }
        return frame(
            0x1A,
            0x00,
            byteArrayOf(
                Bcd.encodeByte(group),
                Bcd.encodeByte(channel / 100),
                Bcd.encodeByte(channel % 100)
            ),
            to = to
        )
    }

    /** 0x1A 0x05 0x01 0x18：只读查询 DATA OFF MOD 菜单（118）。 */
    fun readDataOffMod(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(
            0x1A,
            SET_MENU_SUB,
            byteArrayOf(MENU_DATA_OFF_MOD_HI.toByte(), MENU_DATA_OFF_MOD_LO.toByte()),
            to = to
        )

    /** 0x1A 0x05 0x01 0x18 <00..03>：设置 DATA OFF MOD 菜单（118）。 */
    fun setDataOffMod(input: DataOffModInput, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        frame(
            0x1A,
            SET_MENU_SUB,
            byteArrayOf(
                MENU_DATA_OFF_MOD_HI.toByte(),
                MENU_DATA_OFF_MOD_LO.toByte(),
                input.wire.toByte()
            ),
            to = to
        )
}

/** 0x16 0x12：AGC 时间常数档位（01=FAST 快、02=MID 中、03=SLOW 慢）。 */
enum class AgcMode(val wire: Int, val shortLabel: String, val label: String) {
    FAST(0x01, "F", "FAST"),
    MID(0x02, "M", "MID"),
    SLOW(0x03, "S", "SLOW");

    fun next(): AgcMode = when (this) {
        FAST -> MID
        MID -> SLOW
        SLOW -> FAST
    }

    companion object {
        fun fromWire(value: Int): AgcMode? = entries.firstOrNull { it.wire == value }
    }
}
