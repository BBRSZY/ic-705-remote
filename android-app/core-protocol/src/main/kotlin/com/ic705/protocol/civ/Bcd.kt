package com.ic705.protocol.civ

/**
 * BCD 编解码。CI-V 里存在两种截然不同的 BCD 排布，绝不能混用：
 *  - 电平/表值/菜单号：2 字节 **大端** BCD，值域 0000..9999（惯例用 0..255）。
 *  - 频率：N 字节 **小端** BCD（最低位在前）。
 *
 * 所有解码在遇到非法半字节（>9）时返回 null，而不是“猜一个值”——坏帧拿去改频
 * 会把电台调到错误频率上，这是比收不到更糟的失败方式。
 */
object Bcd {

    /**
     * 0..255 -> 两字节大端 BCD，例如 255 -> 02 55，100 -> 01 00。
     * 这是 CI-V 的“4 位十进制”编码（千位恒 0），和单字节 BCD 的位序不同：
     * 若写成 25 50，电台会读成 2550。越界抛异常而不是截断。
     */
    fun encodeLevel(value: Int): ByteArray {
        require(value in 0..255) { "level out of range: $value" }
        return byteArrayOf(
            (((value / 1000) % 10) shl 4 or ((value / 100) % 10)).toByte(),
            (((value / 10) % 10) shl 4 or (value % 10)).toByte()
        )
    }

    /** 两字节大端 BCD -> 0..9999；非法返回 null。 */
    fun decodeLevel(bytes: ByteArray, offset: Int = 0): Int? {
        if (offset + 1 >= bytes.size) return null
        val hi = decodeNibbles(bytes[offset])
        val lo = decodeNibbles(bytes[offset + 1])
        if (hi == null || lo == null) return null
        return hi * 100 + lo
    }

    /** 0..99 -> 单字节 BCD，例如 40 -> 0x40。 */
    fun encodeByte(value: Int): Byte {
        require(value in 0..99) { "bcd byte out of range: $value" }
        return (((value / 10) shl 4) or (value % 10)).toByte()
    }

    /** 单字节 BCD -> 0..99；非法返回 null。 */
    fun decodeByte(b: Byte): Int? = decodeNibbles(b)

    private fun decodeNibbles(b: Byte): Int? {
        val v = b.toInt() and 0xFF
        val hi = (v shr 4) and 0x0F
        val lo = v and 0x0F
        if (hi > 9 || lo > 9) return null
        return hi * 10 + lo
    }
}
