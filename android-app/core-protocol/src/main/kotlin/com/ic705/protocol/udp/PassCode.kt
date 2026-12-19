package com.ic705.protocol.udp

/**
 * ICOM 的 Wi-Fi 密码/用户名混淆（passCode）。
 *
 * 算法逐字节取自 reference/icom-udp-example/icom_protocol.hpp 的 passCode()：
 *   p = (c + i) & 0xFF; if (p > 126) p = 32 + p % 127; out[i] = table[p]
 * table 在该参考实现中只有 127 项（声明为 256，其余补 0）；这里保持同样长度，
 * 超出部分按 0 处理，避免“看起来正确”的自创表。
 */
object PassCode {

    private val TABLE = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        71, 93, 76, 66, 102, 32, 35, 70, 78, 87, 69, 61, 103, 118, 96, 65, 98, 57,
        89, 45, 104, 126, 124, 101, 125, 73, 41, 114, 115, 120, 33, 110, 90, 94, 74, 62,
        113, 44, 42, 84, 60, 58, 99, 79, 67, 117, 39, 121, 91, 53, 112, 72, 107, 86,
        111, 52, 50, 108, 48, 97, 109, 123, 47, 75, 100, 56, 43, 46, 80, 64, 63, 85,
        51, 55, 37, 119, 36, 38, 116, 106, 40, 83, 77, 105, 34, 92, 68, 49, 54, 88,
        59, 122, 81, 95, 82
    )

    /** 编码为 16 字节定长字段（不足补 0）。 */
    fun encode(value: String): ByteArray {
        val out = ByteArray(16)
        for (i in 0 until minOf(value.length, 16)) {
            var p = (value[i].code + i) and 0xFF
            if (p > 126) p = 32 + p % 127
            out[i] = if (p < TABLE.size) TABLE[p].toByte() else 0
        }
        return out
    }
}
