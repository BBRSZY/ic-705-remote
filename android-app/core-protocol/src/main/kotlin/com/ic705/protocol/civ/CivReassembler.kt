package com.ic705.protocol.civ

/**
 * 流式 CI-V 解析器（重组器）。
 *
 * 两条硬规则，都来自真实实现的踩坑记录（AetherSDR CivCodec.cpp 的
 * CivReassembler::feed）：
 *  1. 必须同步到 **双前导 FE FE**。单个 FE 会出现在 BCD 数据中；只认单前导会让
 *     解析器永久落后一帧，并吐出“恰好能解析”的垃圾。
 *  2. 结束符 FD 与 FC 都要接受（部分应答用 FC）；发送一律 FD。
 *
 * 超过 [maxFrameBytes] 仍未见到结束符，视为错位残帧并丢弃重同步。
 */
class CivReassembler(
    private val maxFrameBytes: Int = 4096
) {
    private val buffer = ArrayList<Byte>(512)
    private var sawSinglePreamble = false
    private var started = false

    /** 统计：因错位/超长被丢弃的残帧数，用于诊断而不是静默。 */
    var discardedFragments: Int = 0
        private set

    fun feed(bytes: ByteArray): List<CivFrame> {
        val frames = ArrayList<CivFrame>(2)
        for (b in bytes) {
            if (!started) {
                if (b == CivFrame.PREAMBLE) {
                    if (sawSinglePreamble) {
                        started = true
                        sawSinglePreamble = false
                        buffer.clear()
                        buffer.add(b)
                        buffer.add(b)
                    } else {
                        sawSinglePreamble = true
                    }
                } else {
                    sawSinglePreamble = false
                }
                continue
            }

            buffer.add(b)

            if (b == CivFrame.EOM || b == 0xFC.toByte()) {
                parse(buffer.toByteArray())?.let(frames::add)
                buffer.clear()
                started = false
                continue
            }

            if (buffer.size >= maxFrameBytes) {
                discardedFragments++
                buffer.clear()
                started = false
                sawSinglePreamble = false
            }
        }
        return frames
    }

    /** 丢弃半帧并重同步（链路重连、PTT 中止后调用）。 */
    fun reset() {
        buffer.clear()
        started = false
        sawSinglePreamble = false
    }

    companion object {

        /**
         * 解析一整帧（含双前导与结束符）。帧太短、前导/结束符不对时返回 null。
         * 只有长度足够时才解析子命令，避免越界。
         */
        fun parse(frame: ByteArray): CivFrame? {
            if (frame.size < 6) return null
            if (frame[0] != CivFrame.PREAMBLE || frame[1] != CivFrame.PREAMBLE) return null
            val terminator = frame[frame.size - 1]
            if (terminator != CivFrame.EOM && terminator != 0xFC.toByte()) return null

            val to = frame[2].toInt() and 0xFF
            val from = frame[3].toInt() and 0xFF
            val command = frame[4].toInt() and 0xFF
            val bodyEnd = frame.size - 1
            val hasSub = CivFrame.hasSubCommand(command) && bodyEnd > 5

            return if (hasSub) {
                CivFrame(
                    to = to,
                    from = from,
                    command = command,
                    subCommand = frame[5].toInt() and 0xFF,
                    data = frame.copyOfRange(6, bodyEnd)
                )
            } else {
                CivFrame(
                    to = to,
                    from = from,
                    command = command,
                    subCommand = null,
                    data = frame.copyOfRange(5, bodyEnd)
                )
            }
        }
    }
}
