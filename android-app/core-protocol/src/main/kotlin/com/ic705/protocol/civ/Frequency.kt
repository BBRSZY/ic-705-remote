package com.ic705.protocol.civ

/**
 * 频率编解码：CI-V 频率是 5 字节 **小端 BCD**（低位在前），1 Hz 分辨率。
 * 14.074000 MHz -> 00 40 07 14 00
 */
object Frequency {

    const val DEFAULT_BYTES = 5

    /** 编码为小端 BCD。超出字节数可表示范围（10^(2*n) - 1 Hz）抛异常。 */
    fun encode(hz: Long, bytes: Int = DEFAULT_BYTES): ByteArray {
        require(bytes in 1..6) { "unsupported frequency width: $bytes" }
        require(hz >= 0) { "frequency must be non-negative: $hz" }
        var remaining = hz
        val out = ByteArray(bytes)
        for (i in 0 until bytes) {
            val lo = (remaining % 10).toInt()
            remaining /= 10
            val hi = (remaining % 10).toInt()
            remaining /= 10
            out[i] = ((hi shl 4) or lo).toByte()
        }
        require(remaining == 0L) { "frequency $hz does not fit in $bytes BCD bytes" }
        return out
    }

    /** 严格解码；任一非法半字节返回 null。 */
    fun decode(bytes: ByteArray, offset: Int = 0, length: Int = DEFAULT_BYTES): Long? {
        if (offset < 0 || length <= 0 || offset + length > bytes.size) return null
        var value = 0L
        var multiplier = 1L
        for (i in 0 until length) {
            val b = bytes[offset + i].toInt() and 0xFF
            val hi = (b shr 4) and 0x0F
            val lo = b and 0x0F
            if (hi > 9 || lo > 9) return null
            value += (lo * multiplier) + (hi * multiplier * 10)
            multiplier *= 100
        }
        return value
    }

    /**
     * 频谱边缘频率：1 GHz 位的高半字节为 0xF 时表示负数（宽跨度会跨过 0 Hz）。
     * 只有频谱解码使用这个变体，工作频率绝不使用。
     */
    fun decodeSigned(bytes: ByteArray, offset: Int = 0, length: Int = DEFAULT_BYTES): Long? {
        if (offset < 0 || length <= 0 || offset + length > bytes.size) return null
        val top = bytes[offset + length - 1].toInt() and 0xFF
        val negative = (top shr 4) == 0x0F
        val magnitude = if (negative) {
            val copy = bytes.copyOfRange(offset, offset + length)
            copy[length - 1] = (top and 0x0F).toByte()
            decode(copy, 0, length) ?: return null
        } else {
            decode(bytes, offset, length) ?: return null
        }
        return if (negative) -magnitude else magnitude
    }
}
