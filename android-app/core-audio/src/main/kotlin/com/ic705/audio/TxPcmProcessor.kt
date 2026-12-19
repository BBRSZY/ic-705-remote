package com.ic705.audio

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 上行发射 PCM 统一处理管线（纯 Kotlin，支持 JVM 单元测试，稳态零高频分配）：
 * 1. 多声道（如立体声）下混为单声道；
 * 2. 线性插值重采样至目标采样率（默认 12000 Hz）；
 * 3. -20 dB ~ +12 dB 软增益调节与防削波限幅保护。
 */
class TxPcmProcessor(
    private val targetSampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ
) {
    private var monoScratch = ShortArray(2048)
    private var srcPos = 0.0
    private var hasPrevSample = false
    private var prevSample = 0

    fun reset() {
        srcPos = 0.0
        hasPrevSample = false
        prevSample = 0
    }

    /**
     * 将 16-bit LE 交错 PCM 字节块处理为目标采样率的 16-bit LE 单声道 PCM，
     * 写入 [dstOut] 从 [dstOffset] 开始的区域，返回写入字节数。
     */
    fun processToMono16Le(
        srcPcm16Le: ByteArray,
        srcByteCount: Int,
        srcSampleRateHz: Int,
        srcChannels: Int,
        gainDb: Int,
        dstOut: ByteArray,
        dstOffset: Int = 0
    ): Int {
        if (srcByteCount <= 0 || srcSampleRateHz <= 0 || srcChannels <= 0) return 0
        val bytesPerFrame = AudioConfig.BYTES_PER_SAMPLE * srcChannels
        val frameCount = minOf(srcByteCount, srcPcm16Le.size) / bytesPerFrame
        if (frameCount <= 0) return 0

        if (monoScratch.size < frameCount) {
            monoScratch = ShortArray(frameCount)
        }

        // 1. 多声道下混单声道
        if (srcChannels == 1) {
            var inOff = 0
            for (i in 0 until frameCount) {
                monoScratch[i] = (((srcPcm16Le[inOff + 1].toInt() and 0xFF) shl 8) or
                    (srcPcm16Le[inOff].toInt() and 0xFF)).toShort()
                inOff += 2
            }
        } else {
            var inOff = 0
            for (i in 0 until frameCount) {
                var sum = 0L
                for (ch in 0 until srcChannels) {
                    val sample = (((srcPcm16Le[inOff + 1].toInt() and 0xFF) shl 8) or
                        (srcPcm16Le[inOff].toInt() and 0xFF)).toShort().toLong()
                    sum += sample
                    inOff += 2
                }
                monoScratch[i] = (sum / srcChannels).toInt().toShort()
            }
        }

        // 2. 线性重采样 + 3. 增益与防削波限幅
        val gainLinear = dbToLinear(gainDb)
        val step = srcSampleRateHz.toDouble() / targetSampleRateHz.toDouble()
        val maxOutFrames = ((dstOut.size - dstOffset) / AudioConfig.BYTES_PER_SAMPLE).coerceAtLeast(0)
        var outOff = dstOffset
        var outFrames = 0

        while (outFrames < maxOutFrames && srcPos < frameCount.toDouble()) {
            val idx0 = kotlin.math.floor(srcPos).toInt()
            val frac = srcPos - idx0.toDouble()
            val s0 = if (idx0 < 0) {
                if (hasPrevSample) prevSample else monoScratch[0].toInt()
            } else {
                monoScratch[idx0].toInt()
            }
            val idx1 = idx0 + 1
            val s1 = if (idx1 < frameCount) {
                monoScratch[idx1].toInt()
            } else {
                monoScratch[frameCount - 1].toInt()
            }
            val interpolated = s0 + (s1 - s0) * frac
            val scaled = (interpolated * gainLinear).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

            dstOut[outOff] = (scaled and 0xFF).toByte()
            dstOut[outOff + 1] = ((scaled shr 8) and 0xFF).toByte()
            outOff += 2
            outFrames++
            srcPos += step
        }

        prevSample = monoScratch[frameCount - 1].toInt()
        hasPrevSample = true
        srcPos -= frameCount.toDouble()
        return outOff - dstOffset
    }

    companion object {
        const val MIN_GAIN_DB = -20
        const val MAX_GAIN_DB = 12

        fun dbToLinear(gainDb: Int): Double {
            val clamped = gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
            return if (clamped == 0) 1.0 else 10.0.pow(clamped / 20.0)
        }
    }
}
