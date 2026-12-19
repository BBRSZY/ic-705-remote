package com.ic705.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoundedAudioBufferTest {

    private fun frame(tag: Int): ByteArray = ByteArray(AudioConfig.FRAME_BYTES) { tag.toByte() }

    @Test
    fun dropsOldestFramesWhenCapacityExceeded() {
        val buf = BoundedAudioBuffer(maxFrames = 3, prefillFrames = 2)
        buf.offer(frame(1))
        buf.offer(frame(2))
        buf.offer(frame(3))
        buf.offer(frame(4))
        buf.offer(frame(5))

        val stats = buf.snapshot()
        assertEquals(5L, stats.rxFrames)
        assertEquals(2L, stats.droppedOldFrames)
        assertEquals(3, stats.queuedFrames)

        // 队列中仅保留最新的 3、4、5
        assertEquals(3.toByte(), buf.poll()!![0])
        assertEquals(4.toByte(), buf.poll()!![0])
        assertEquals(5.toByte(), buf.poll()!![0])
        assertNull(buf.poll())
        assertEquals(1L, buf.snapshot().underrunCount)
    }

    @Test
    fun prefillAndClearResetPrimingState() {
        val buf = BoundedAudioBuffer(maxFrames = 4, prefillFrames = 2)
        buf.offer(frame(10))
        // 只有 1 帧时未达 prefill=2，不起播
        assertNull(buf.poll())

        buf.offer(frame(11))
        assertArrayEquals(frame(10), buf.poll())

        buf.clear()
        buf.offer(frame(12))
        // clear() 后重新回到预缓冲状态
        assertNull(buf.poll())
    }

    @Test
    fun downsample48kTo12kAveragesFourSamplesIntoOneFrame() {
        val src = ByteArray(AudioConfig.CAPTURE_FRAME_BYTES)
        // 每 4 个 16bit 样本填 1000, 2000, 3000, 4000 -> 均值应为 2500
        var off = 0
        val vals = intArrayOf(1000, 2000, 3000, 4000)
        while (off + 7 < src.size) {
            for (v in vals) {
                src[off++] = (v and 0xFF).toByte()
                src[off++] = ((v shr 8) and 0xFF).toByte()
            }
        }
        val dst = ByteArray(AudioConfig.FRAME_BYTES)
        val outBytes = AudioConfig.downsample48kTo12k(src, src.size, dst)
        assertEquals(AudioConfig.FRAME_BYTES, outBytes)
        val firstSample = ((dst[1].toInt() shl 8) or (dst[0].toInt() and 0xFF)).toShort().toInt()
        assertEquals(2500, firstSample)
    }

    @Test
    fun stereo48kToMono12kPicksStrongerChannelAndDownsamples() {
        val src = ByteArray(AudioConfig.CAPTURE_FRAME_BYTES * 2)
        // 左声道静音 0，右声道填 1000, 2000, 3000, 4000 -> 应选右声道均值 2500
        var off = 0
        val vals = intArrayOf(1000, 2000, 3000, 4000)
        while (off + 15 < src.size) {
            for (v in vals) {
                src[off++] = 0
                src[off++] = 0
                src[off++] = (v and 0xFF).toByte()
                src[off++] = ((v shr 8) and 0xFF).toByte()
            }
        }
        val dst = ByteArray(AudioConfig.FRAME_BYTES)
        val outBytes = AudioConfig.stereo48kToMono12k(src, src.size, dst)
        assertEquals(AudioConfig.FRAME_BYTES, outBytes)
        val firstSample = ((dst[1].toInt() shl 8) or (dst[0].toInt() and 0xFF)).toShort().toInt()
        assertEquals(2500, firstSample)
    }

    @Test
    fun rxPeakTracksWindowAndResetsOnSnapshotAndClear() {
        val buf = BoundedAudioBuffer(maxFrames = 4, prefillFrames = 2)
        buf.offer(frame(1), peak = 450)
        buf.offer(frame(2), peak = 1_200)
        buf.recordRxPeak(800)

        assertEquals(1_200, buf.snapshot().rxPeak)
        val flushed = buf.snapshotAndResetRxPeak()
        assertEquals(1_200, flushed.rxPeak)

        // 重置后新窗口只反映后续新峰值
        buf.recordRxPeak(120)
        assertEquals(120, buf.snapshotAndResetRxPeak().rxPeak)

        buf.offer(frame(3), peak = 900)
        buf.clear()
        assertEquals(0, buf.snapshot().rxPeak)
    }
}
