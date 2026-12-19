package com.ic705.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class TxPcmProcessorTest {

    private fun shortsToLeBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun leBytesToShorts(bytes: ByteArray, byteCount: Int): ShortArray {
        val count = byteCount / 2
        return ShortArray(count) { i ->
            (((bytes[i * 2 + 1].toInt() and 0xFF) shl 8) or (bytes[i * 2].toInt() and 0xFF)).toShort()
        }
    }

    @Test
    fun stereoDownmixesToMonoAccurately() {
        val processor = TxPcmProcessor(targetSampleRateHz = 12_000)
        // 4 帧立体声：L=1000, R=3000 -> 均值 2000；L=-4000, R=2000 -> 均值 -1000
        val interleaved = shortArrayOf(
            1000, 3000,
            -4000, 2000,
            6000, 6000,
            -2000, -6000
        )
        val src = shortsToLeBytes(interleaved)
        val dst = ByteArray(16)

        val outBytes = processor.processToMono16Le(
            srcPcm16Le = src,
            srcByteCount = src.size,
            srcSampleRateHz = 12_000,
            srcChannels = 2,
            gainDb = 0,
            dstOut = dst
        )

        assertEquals(8, outBytes)
        val out = leBytesToShorts(dst, outBytes)
        assertEquals(2000, out[0].toInt())
        assertEquals(-1000, out[1].toInt())
        assertEquals(6000, out[2].toInt())
        assertEquals(-4000, out[3].toInt())
    }

    @Test
    fun resamples48kAnd44100To12kWithExpectedLengthAndWaveform() {
        // 1. 48000 Hz -> 12000 Hz：960 样本应输出 240 样本（20ms 帧 = 480 bytes）
        val proc48 = TxPcmProcessor(targetSampleRateHz = 12_000)
        val sine48 = ShortArray(960) { i ->
            (10_000.0 * sin(2.0 * PI * 1000.0 * i / 48_000.0)).roundToInt().toShort()
        }
        val dst48 = ByteArray(1024)
        val bytes48 = proc48.processToMono16Le(
            srcPcm16Le = shortsToLeBytes(sine48),
            srcByteCount = sine48.size * 2,
            srcSampleRateHz = 48_000,
            srcChannels = 1,
            gainDb = 0,
            dstOut = dst48
        )
        assertEquals(480, bytes48)
        val out48 = leBytesToShorts(dst48, bytes48)
        assertTrue(out48.maxOf { abs(it.toInt()) } in 9_000..10_200)

        // 2. 44100 Hz -> 12000 Hz：4410 样本（100ms）应输出约 1200 样本（2400 bytes）
        val proc44 = TxPcmProcessor(targetSampleRateHz = 12_000)
        val sine44 = ShortArray(4410) { i ->
            (8_000.0 * sin(2.0 * PI * 500.0 * i / 44_100.0)).roundToInt().toShort()
        }
        val dst44 = ByteArray(4096)
        val bytes44 = proc44.processToMono16Le(
            srcPcm16Le = shortsToLeBytes(sine44),
            srcByteCount = sine44.size * 2,
            srcSampleRateHz = 44_100,
            srcChannels = 1,
            gainDb = 0,
            dstOut = dst44
        )
        assertEquals(2400, bytes44)
        val out44 = leBytesToShorts(dst44, bytes44)
        assertTrue(out44.maxOf { abs(it.toInt()) } in 7_500..8_100)
    }

    @Test
    fun gainScalingAndAntiClippingClampWorkAcrossMinAndMaxDb() {
        val processor = TxPcmProcessor(targetSampleRateHz = 12_000)
        val src = shortsToLeBytes(shortArrayOf(10_000, -10_000, 20_000, -20_000))
        val dst = ByteArray(16)

        // -20 dB ≈ 0.1x
        processor.reset()
        val lowBytes = processor.processToMono16Le(src, src.size, 12_000, 1, gainDb = -20, dstOut = dst)
        val low = leBytesToShorts(dst, lowBytes)
        assertEquals(1000, low[0].toInt())
        assertEquals(-1000, low[1].toInt())

        // +12 dB ≈ 3.981x，20000 * 3.981 必须安全限幅到 32767 / -32768 而不回绕
        processor.reset()
        val highBytes = processor.processToMono16Le(src, src.size, 12_000, 1, gainDb = 12, dstOut = dst)
        val high = leBytesToShorts(dst, highBytes)
        assertEquals(Short.MAX_VALUE.toInt(), high[0].toInt())
        assertEquals(Short.MIN_VALUE.toInt(), high[1].toInt())
        assertEquals(Short.MAX_VALUE.toInt(), high[2].toInt())
        assertEquals(Short.MIN_VALUE.toInt(), high[3].toInt())
    }
}
