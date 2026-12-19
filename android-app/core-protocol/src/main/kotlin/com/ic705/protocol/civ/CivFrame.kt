package com.ic705.protocol.civ

/**
 * 一帧 CI-V 数据。
 *
 * 报文形态：FE FE <to> <from> <cmd> [<sub>] [<data...>] FD
 * 子命令是否存在是“按命令号枚举”的事实，不能按位置推断：
 * 0x05 的第一字节是频率最低位，把它当子命令会吞掉一个频率位。
 */
data class CivFrame(
    val to: Int,
    val from: Int,
    val command: Int,
    val subCommand: Int? = null,
    val data: ByteArray = ByteArray(0)
) {
    init {
        require(to in 0..0xFF) { "bad to address: $to" }
        require(from in 0..0xFF) { "bad from address: $from" }
        require(command in 0..0xFF) { "bad command: $command" }
        subCommand?.let { require(it in 0..0xFF) { "bad subcommand: $it" } }
    }

    /** 数据里是否带 FB（电台确认 OK）。 */
    val isAck: Boolean
        get() = command == 0xFB && data.isEmpty()

    fun encode(): ByteArray {
        val body = ByteArray(5 + (if (subCommand != null) 1 else 0) + data.size)
        body[0] = PREAMBLE
        body[1] = PREAMBLE
        body[2] = to.toByte()
        body[3] = from.toByte()
        body[4] = command.toByte()
        var index = 5
        if (subCommand != null) body[index++] = subCommand.toByte()
        data.copyInto(body, index)
        if (index + data.size != body.size) error("internal length mismatch")
        return body + EOM
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CivFrame) return false
        return to == other.to && from == other.from && command == other.command &&
            subCommand == other.subCommand && data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = to
        result = 31 * result + from
        result = 31 * result + command
        result = 31 * result + (subCommand ?: 0)
        result = 31 * result + data.contentHashCode()
        return result
    }

    override fun toString(): String =
        "CivFrame(to=%02X, from=%02X, cmd=%02X, sub=%s, data=%s)".format(
            to, from, command, subCommand?.let { "%02X".format(it) } ?: "-",
            data.joinToString(" ") { "%02X".format(it) }
        )

    companion object {
        const val PREAMBLE: Byte = 0xFE.toByte()
        const val EOM: Byte = 0xFD.toByte()

        /** IC-705 电台地址。 */
        const val ADDRESS_IC705 = 0xA4

        /** 控制器（本 App）地址。 */
        const val ADDRESS_CONTROLLER = 0xE0

        /**
         * 带子命令的命令号。这个集合来自 hamlib icom_defs.h 与 AetherSDR
         * CivCodec.cpp 的 commandHasSubcommand()，是枚举而不是“位置规则”。
         */
        private val SUBCOMMAND_COMMANDS: Set<Int> = setOf(
            0x14, // 电平
            0x15, // 表
            0x16, // 功能
            0x18, // 电源
            0x19, // 读 ID
            0x1A, // 设置菜单
            0x1B, // 亚音频率 / DTCS 码
            0x1C, // 发射控制
            0x21, // RIT/XIT
            0x25, // 选中/未选中 VFO 频率
            0x26, // VFO 模式
            0x27  // 频谱（但 0x27 0x00 的子命令就是 0x00，合理）
        )

        fun hasSubCommand(command: Int): Boolean = command in SUBCOMMAND_COMMANDS
    }
}
