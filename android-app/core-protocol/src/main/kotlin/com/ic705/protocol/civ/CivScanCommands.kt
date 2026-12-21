package com.ic705.protocol.civ

/**
 * IC-705 硬件级 ∂F（差频）扫描跨度枚举（CI-V 指令 0x0E 0xA1..0xA7）。
 *
 * 依据：`docs/IC-705_CI-V_指令字典.json`（A7560-8EX-6）。
 */
enum class DeltaFSpan(val subCommand: Int, val label: String, val halfSpanHz: Long) {
    SPAN_5K(0xA1, "±5 kHz", 5_000L),
    SPAN_10K(0xA2, "±10 kHz", 10_000L),
    SPAN_20K(0xA3, "±20 kHz", 20_000L),
    SPAN_50K(0xA4, "±50 kHz", 50_000L),
    SPAN_100K(0xA5, "±100 kHz", 100_000L),
    SPAN_500K(0xA6, "±500 kHz", 500_000L),
    SPAN_1M(0xA7, "±1 MHz", 1_000_000L);

    companion object {
        fun fromSubCommand(sub: Int): DeltaFSpan? = entries.firstOrNull { it.subCommand == sub }
    }
}

/**
 * 硬件扫描（0x0E）与静噪状态查询（0x15 01 / 0x15 05）CI-V 指令构造与解析器。
 *
 * 所有指令字节均严格依据 `docs/IC-705_CI-V_指令字典.json`。
 */
object CivScanCommands {

    const val CMD_SCAN = 0x0E
    const val SUB_SCAN_CANCEL = 0x00
    const val SUB_SCAN_DELTA_F = 0x03
    const val SUB_SCAN_FINE_DELTA_F = 0x13
    const val SUB_SCAN_RESUME_OFF = 0xD0
    const val SUB_SCAN_RESUME_ON = 0xD3

    const val CMD_METER = 0x15
    const val SUB_NOISE_SQUELCH = 0x01
    const val SUB_TONE_SQUELCH = 0x05

    private fun scanFrame(subCommand: Int, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        CivFrame(to = to, from = CivFrame.ADDRESS_CONTROLLER, command = CMD_SCAN, subCommand = subCommand)

    /** 0E 00：取消扫描（急停）。 */
    fun cancelScan(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        scanFrame(SUB_SCAN_CANCEL, to)

    /** 0E 03 / 0E 13：启动 ∂F 扫描或精细 ∂F（Fine ∂F）扫描。 */
    fun startDeltaFScan(fine: Boolean = false, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        scanFrame(if (fine) SUB_SCAN_FINE_DELTA_F else SUB_SCAN_DELTA_F, to)

    /** 0E A1..A7：设置 ∂F 扫描跨度。 */
    fun setDeltaFSpan(span: DeltaFSpan, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        scanFrame(span.subCommand, to)

    /** 0E D3 / 0E D0：设置扫描恢复开关（ON Close&Delay / OFF）。 */
    fun setScanResume(on: Boolean, to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        scanFrame(if (on) SUB_SCAN_RESUME_ON else SUB_SCAN_RESUME_OFF, to)

    /** 15 01：查询噪声或 S 表静噪状态（00=关闭，01=打开）。 */
    fun readNoiseSquelchStatus(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        CivFrame(to = to, from = CivFrame.ADDRESS_CONTROLLER, command = CMD_METER, subCommand = SUB_NOISE_SQUELCH)

    /** 15 05：查询各类静噪（亚音静噪等）状态（00=关闭，01=打开）。 */
    fun readToneSquelchStatus(to: Int = CivFrame.ADDRESS_IC705): CivFrame =
        CivFrame(to = to, from = CivFrame.ADDRESS_CONTROLLER, command = CMD_METER, subCommand = SUB_TONE_SQUELCH)

    /**
     * 解析 0x15 0x01 或 0x15 0x05 回帧。
     * 兼容 1 字节 (00/01) 与 2 字节大端 BCD (00 00 / 00 01)；非法帧返回 null。
     */
    fun parseSquelchStatus(frame: CivFrame, expectedSubCommand: Int = SUB_NOISE_SQUELCH): Boolean? {
        if (frame.command != CMD_METER || frame.subCommand != expectedSubCommand) return null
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
}
