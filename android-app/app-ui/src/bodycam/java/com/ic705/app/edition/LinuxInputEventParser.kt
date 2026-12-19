package com.ic705.app.edition

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class KernelKeyEvent(
    val type: Int,
    val code: Int,
    val isDown: Boolean
)

/**
 * Linux aarch64 `struct input_event` 解析器：
 * 结构体固定 24 字节（16B timeval + 2B type + 2B code + 4B value，小端序）。
 * 仅处理 `type == EV_KEY (1)` 且 `value == 0 (UP) / 1 (DOWN)`，自动过滤 `value == 2` 内核自动连发与同步帧。
 */
object LinuxInputEventParser {
    const val INPUT_EVENT_BYTES_64 = 24
    const val EV_KEY = 1
    const val VALUE_UP = 0
    const val VALUE_DOWN = 1

    fun parse64BitEvent(buffer: ByteArray, offset: Int = 0): KernelKeyEvent? {
        if (offset < 0 || offset + INPUT_EVENT_BYTES_64 > buffer.size) return null
        val bb = ByteBuffer.wrap(buffer, offset, INPUT_EVENT_BYTES_64).order(ByteOrder.LITTLE_ENDIAN)
        val type = bb.getShort(16).toInt() and 0xFFFF
        val code = bb.getShort(18).toInt() and 0xFFFF
        val value = bb.getInt(20)
        if (type != EV_KEY) return null
        return when (value) {
            VALUE_DOWN -> KernelKeyEvent(type = type, code = code, isDown = true)
            VALUE_UP -> KernelKeyEvent(type = type, code = code, isDown = false)
            else -> null
        }
    }
}
