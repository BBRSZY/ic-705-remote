package com.ic705.protocol.scope

import com.ic705.protocol.civ.Bcd
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.Frequency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScopeAssemblerTest {

    private val points = 4

    private fun scopeFrame(
        seq: Int,
        seqMax: Int,
        mode: Int,
        start: Long,
        end: Long,
        outOfRange: Boolean = false,
        wave: ByteArray = ByteArray(0)
    ): CivFrame {
        val data = ByteArray(15 + wave.size)
        data[0] = 0x00
        data[1] = Bcd.encodeByte(seq)
        data[2] = Bcd.encodeByte(seqMax)
        data[3] = Bcd.encodeByte(mode)
        Frequency.encode(start).copyInto(data, 4)
        Frequency.encode(end).copyInto(data, 9)
        data[14] = if (outOfRange) 0x01 else 0x00
        wave.copyInto(data, 15)
        return CivFrame(0xA4, 0xE0, 0x27, 0x00, data)
    }

    private fun wave(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    @Test
    fun `single packet center mode normalizes axes`() {
        val asm = ScopeAssembler(points)
        val sweep = asm.offer(
            scopeFrame(1, 1, 0x00, start = 14_074_000, end = 100_000, wave = wave(0, 40, 80, 160))
        )!!
        assertEquals(ScopeMode.CENTER, sweep.mode)
        assertEquals(14_074_000L, sweep.centerHz)
        assertEquals(13_974_000L, sweep.lowHz)
        assertEquals(14_174_000L, sweep.highHz)
        assertEquals(4, sweep.pointCount)
        assertEquals(0f, sweep.normalized(0))
        assertEquals(0.5f, sweep.normalized(2))
        assertEquals(1f, sweep.normalized(3))
        assertEquals(1, asm.completedSweeps)
    }

    @Test
    fun `fixed mode uses both edges as is`() {
        val asm = ScopeAssembler(points)
        val sweep = asm.offer(
            scopeFrame(1, 1, 0x01, start = 14_000_000, end = 14_200_000, wave = wave(1, 1, 1, 1))
        )!!
        assertEquals(ScopeMode.FIXED, sweep.mode)
        assertEquals(14_000_000L, sweep.lowHz)
        assertEquals(14_200_000L, sweep.highHz)
        assertEquals(14_100_000L, sweep.centerHz)
    }

    @Test
    fun `multi packet out of order is reassembled`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(scopeFrame(2, 2, 0x01, 14_000_000, 14_200_000, wave = wave(9, 9, 9, 9))))
        val sweep = asm.offer(scopeFrame(1, 2, 0x01, 14_000_000, 14_200_000, wave = wave(1, 2, 3, 4)))
        // seq 2 先到、没有 seq 1 的元数据，按设计丢弃
        assertNull(sweep)
        assertEquals(1, asm.droppedPartialSweeps)

        // 正常顺序
        assertNull(asm.offer(scopeFrame(1, 2, 0x01, 14_000_000, 14_200_000, wave = wave(1, 2, 3, 4))))
        val done = asm.offer(scopeFrame(2, 2, 0x01, 14_000_000, 14_200_000, wave = wave(5, 6, 7, 8)))!!
        assertEquals(8, done.pointCount)
        assertEquals(1, done.amplitudes[0].toInt())
        assertEquals(8, done.amplitudes[7].toInt())
    }

    @Test
    fun `new sweep discards partial predecessor`() {
        val asm = ScopeAssembler(points)
        asm.offer(scopeFrame(1, 2, 0x01, 14_000_000, 14_200_000, wave = wave(1, 2, 3, 4)))
        val sweep = asm.offer(scopeFrame(1, 1, 0x01, 14_000_000, 14_200_000, wave = wave(7, 7, 7, 7)))!!
        assertEquals(4, sweep.pointCount)
        assertEquals(1, asm.droppedPartialSweeps)
        assertEquals(1, asm.completedSweeps)
    }

    @Test
    fun `out of range frame yields sweep without waveform`() {
        val asm = ScopeAssembler(points)
        val sweep = asm.offer(
            scopeFrame(1, 1, 0x00, start = 14_074_000, end = 100_000, outOfRange = true)
        )!!
        assertTrue(sweep.outOfRange)
        assertEquals(0, sweep.pointCount)
    }

    @Test
    fun `malformed payload is counted not thrown`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(CivFrame(0xA4, 0xE0, 0x27, 0x00, ByteArray(10))))
        assertEquals(1, asm.malformedFrames)

        val wrongMagic = scopeFrame(1, 1, 0x00, 14_074_000, 100_000, wave = wave(1, 1, 1, 1))
        wrongMagic.data[0] = 0x05
        assertNull(asm.offer(wrongMagic))
        assertEquals(2, asm.malformedFrames)
    }

    @Test
    fun `wrong chunk size is rejected`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(scopeFrame(1, 1, 0x00, 14_074_000, 100_000, wave = wave(1, 2, 3))))
        assertEquals(1, asm.malformedFrames)
        assertEquals(0, asm.completedSweeps)
    }

    @Test
    fun `non scope frames are ignored`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(CivFrame(0xA4, 0xE0, 0x03, null, Frequency.encode(14_074_000))))
        assertEquals(0, asm.malformedFrames)
    }

    @Test
    fun `frequency mapping is linear`() {
        val asm = ScopeAssembler(points)
        val sweep = asm.offer(
            scopeFrame(1, 1, 0x01, 14_000_000, 14_300_000, wave = wave(0, 0, 0, 0))
        )!!
        assertEquals(14_000_000L, sweep.frequencyAt(0))
        assertEquals(14_100_000L, sweep.frequencyAt(1))
        assertEquals(14_300_000L, sweep.frequencyAt(3))
        assertEquals(2, sweep.indexAt(14_200_000))
        assertEquals(3, sweep.indexAt(99_000_000))
        assertEquals(0, sweep.indexAt(0))
    }

    // ---- 返工补充：越界/空数据不再崩，几何不合法不再算负频率 ----

    @Test
    fun `normalized is safe for empty and out of bounds index`() {
        val empty = ScopeSweep(ScopeMode.CENTER, 14_074_000, 13_974_000, 14_174_000, true, ByteArray(0))
        assertEquals(0f, empty.normalized(0))
        assertEquals(0f, empty.normalized(-1))
        assertEquals(0f, empty.normalized(999))
        assertEquals(14_074_000L, empty.frequencyAt(0))
        assertEquals(14_074_000L, empty.frequencyAt(5))
        assertEquals(0, empty.indexAt(14_074_000))

        val one = ScopeSweep(ScopeMode.FIXED, 14_100_000, 14_000_000, 14_200_000, false, wave(200))
        assertEquals(1f, one.normalized(0), "超过 160 的点按上限钳制")
        assertEquals(0f, one.normalized(1))
        assertEquals(14_100_000L, one.frequencyAt(-3), "单点扫频没有横轴，只能退回中心频率")
    }

    @Test
    fun `center sweep narrower than half bandwidth is rejected`() {
        val asm = ScopeAssembler(points)
        // 中心 100 kHz、半跨度 200 kHz：会算出 -100 kHz 的横轴起点。
        assertNull(asm.offer(scopeFrame(1, 1, 0x00, start = 100_000, end = 200_000, wave = wave(1, 1, 1, 1))))
        assertEquals(1, asm.malformedFrames)
        assertEquals(0, asm.completedSweeps)
    }

    @Test
    fun `center sweep with zero bandwidth is rejected`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(scopeFrame(1, 1, 0x00, start = 14_074_000, end = 0, wave = wave(1, 1, 1, 1))))
        assertEquals(1, asm.malformedFrames)
    }

    @Test
    fun `fixed sweep with reversed or zero edges is rejected`() {
        val asm = ScopeAssembler(points)
        assertNull(asm.offer(scopeFrame(1, 1, 0x01, 14_200_000, 14_000_000, wave = wave(1, 1, 1, 1))))
        assertNull(asm.offer(scopeFrame(1, 1, 0x01, 14_000_000, 14_000_000, wave = wave(1, 1, 1, 1))))
        assertEquals(2, asm.malformedFrames)
        assertEquals(0, asm.completedSweeps)
    }

    @Test
    fun `scroll modes and negative start edge are accepted safely`() {
        val asm = ScopeAssembler(points)
        val scrollC = asm.offer(scopeFrame(1, 1, 0x02, 14_000_000, 14_200_000, wave = wave(1, 2, 3, 4)))!!
        assertEquals(ScopeMode.SCROLL_C, scrollC.mode)
        assertEquals(14_000_000L, scrollC.lowHz)
        assertEquals(14_200_000L, scrollC.highHz)

        val scrollF = asm.offer(scopeFrame(1, 1, 0x03, 7_000_000, 7_200_000, wave = wave(2, 3, 4, 5)))!!
        assertEquals(ScopeMode.SCROLL_F, scrollF.mode)
        assertEquals(7_000_000L, scrollF.lowHz)
        assertEquals(7_200_000L, scrollF.highHz)

        // 第5字节高4位为 0xF 的负频下限（例如 -50_000 Hz -> 00 00 05 00 F0）
        val negFrame = scopeFrame(1, 1, 0x01, 50_000, 500_000, wave = wave(1, 1, 1, 1))
        negFrame.data[8] = 0xF0.toByte()
        val negSweep = asm.offer(negFrame)!!
        assertEquals(0L, negSweep.lowHz)
        assertEquals(500_000L, negSweep.highHz)
    }
}
