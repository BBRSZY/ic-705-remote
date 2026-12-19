package com.ic705.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmRingBufferTest {

    @Test
    fun `default 30s 12kHz mono 16bit capacity is 720000 bytes`() {
        val ring = PcmRingBuffer()
        assertEquals(24_000, ring.bytesPerSecond)
        assertEquals(720_000, ring.capacityBytes)
    }

    @Test
    fun `wrap-around preserves chronological order for 15s and 30s snapshots`() {
        // 用 4 秒小型缓冲 (96,000 B) 配合 12kHz 参数等价验证绕回逻辑，再测 30 秒真实容量
        val smallRing = PcmRingBuffer(sampleRateHz = 1, channels = 1, bytesPerSample = 1, durationSeconds = 10)
        // 容量 10 字节，依次写入 0..14（共 15 字节，绕回覆盖前 5 字节）
        smallRing.write(byteArrayOf(0, 1, 2, 3, 4, 5, 6))
        smallRing.write(byteArrayOf(7, 8, 9, 10, 11))
        smallRing.write(byteArrayOf(12, 13, 14))

        assertEquals(10, smallRing.availableBytes())
        assertArrayEquals(
            byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12, 13, 14),
            smallRing.snapshotLastSeconds(10)
        )
        assertArrayEquals(
            byteArrayOf(10, 11, 12, 13, 14),
            smallRing.snapshotLastSeconds(5)
        )

        // 真实 30 秒 720KB 缓冲验证 15s (360KB) 与 30s (720KB) 截取
        val realRing = PcmRingBuffer()
        val oneSecond = ByteArray(24_000)
        for (sec in 1..35) {
            oneSecond[0] = sec.toByte()
            oneSecond[oneSecond.lastIndex] = sec.toByte()
            realRing.write(oneSecond)
        }
        val snap30 = realRing.snapshotLastSeconds(30)
        val snap15 = realRing.snapshotLastSeconds(15)
        assertEquals(720_000, snap30.size)
        assertEquals(360_000, snap15.size)
        // 最旧的 1..5 秒已被覆盖，30s 快照应从第 6 秒开始、第 35 秒结束
        assertEquals(6.toByte(), snap30[0])
        assertEquals(35.toByte(), snap30[snap30.lastIndex])
        // 15s 快照应从第 21 秒开始、第 35 秒结束
        assertEquals(21.toByte(), snap15[0])
        assertEquals(35.toByte(), snap15[snap15.lastIndex])
    }

    @Test
    fun `single write larger than capacity keeps tail bytes`() {
        val ring = PcmRingBuffer(sampleRateHz = 4, channels = 1, bytesPerSample = 1, durationSeconds = 1)
        ring.write(byteArrayOf(1, 2, 3, 4, 5, 6))
        assertEquals(4, ring.availableBytes())
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), ring.snapshotLastSeconds(1))
    }
}
