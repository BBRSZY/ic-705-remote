package com.ic705.audio

import com.ic705.protocol.udp.UdpProtocol

/**
 * 阶段 4 音频固定参数与缓冲常量。
 *
 * 采样率与位深严格对齐 docs/icom_udp_protocol.md §4 与 ConnInfo 协商值：
 * 12000 Hz / 16bit LE / 单声道 LPCM，20 ms 帧长 = 480 字节。
 */
object AudioConfig {
    const val SAMPLE_RATE_HZ = UdpProtocol.AUDIO_SAMPLE_RATE // 12000
    const val CAPTURE_SAMPLE_RATE_HZ = 48_000
    const val DOWNSAMPLE_FACTOR = CAPTURE_SAMPLE_RATE_HZ / SAMPLE_RATE_HZ // 4
    const val CHANNELS = 1
    const val BYTES_PER_SAMPLE = 2
    const val FRAME_DURATION_MS = 20
    const val FRAME_BYTES = (SAMPLE_RATE_HZ * FRAME_DURATION_MS / 1000) * CHANNELS * BYTES_PER_SAMPLE // 480
    const val CAPTURE_FRAME_BYTES = FRAME_BYTES * DOWNSAMPLE_FACTOR // 1920

    /**
     * 48 kHz 16bit LE 单声道 -> 12 kHz 16bit LE 单声道 4:1 抗混叠均值降采样。
     * 每 4 个相邻样本取均值输出 1 个样本，避免高频混叠与整数溢出。
     */
    fun downsample48kTo12k(src48k: ByteArray, srcLen: Int, dst12k: ByteArray): Int {
        val outSamples = minOf(srcLen / (BYTES_PER_SAMPLE * DOWNSAMPLE_FACTOR), dst12k.size / BYTES_PER_SAMPLE)
        var inOff = 0
        var outOff = 0
        for (i in 0 until outSamples) {
            var sum = 0
            for (k in 0 until DOWNSAMPLE_FACTOR) {
                val sample = ((src48k[inOff + 1].toInt() shl 8) or (src48k[inOff].toInt() and 0xFF)).toShort().toInt()
                sum += sample
                inOff += 2
            }
            val avg = (sum / DOWNSAMPLE_FACTOR).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            dst12k[outOff] = (avg and 0xFF).toByte()
            dst12k[outOff + 1] = ((avg shr 8) and 0xFF).toByte()
            outOff += 2
        }
        return outOff
    }

    /**
     * 48 kHz 16bit LE 立体声 -> 12 kHz 16bit LE 单声道：
     * 分别计算左右声道 4 样本均值后取幅度更大的一路（避免副麦空接拉低音量）。
     */
    fun stereo48kToMono12k(src48kStereo: ByteArray, srcLen: Int, dst12k: ByteArray): Int {
        val outSamples = minOf(srcLen / (BYTES_PER_SAMPLE * 2 * DOWNSAMPLE_FACTOR), dst12k.size / BYTES_PER_SAMPLE)
        var inOff = 0
        var outOff = 0
        for (i in 0 until outSamples) {
            var sumL = 0
            var sumR = 0
            for (k in 0 until DOWNSAMPLE_FACTOR) {
                val l = ((src48kStereo[inOff + 1].toInt() shl 8) or (src48kStereo[inOff].toInt() and 0xFF)).toShort().toInt()
                val r = ((src48kStereo[inOff + 3].toInt() shl 8) or (src48kStereo[inOff + 2].toInt() and 0xFF)).toShort().toInt()
                sumL += l
                sumR += r
                inOff += 4
            }
            val avgL = sumL / DOWNSAMPLE_FACTOR
            val avgR = sumR / DOWNSAMPLE_FACTOR
            val chosen = if (kotlin.math.abs(avgL) >= kotlin.math.abs(avgR)) avgL else avgR
            val clamped = chosen.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            dst12k[outOff] = (clamped and 0xFF).toByte()
            dst12k[outOff + 1] = ((clamped shr 8) and 0xFF).toByte()
            outOff += 2
        }
        return outOff
    }

    /**
     * 接收抖动缓冲上限：最多积压 16 帧（320 ms）。
     * 超过上限时丢弃队头最旧帧，防止网络抖动导致延迟越积越长。
     */
    const val MAX_RX_QUEUE_FRAMES = 16

    /** 起播预缓冲帧数：2 帧（40 ms），兼顾低延迟收发切换与无线局域网抗抖动。 */
    const val PREFILL_FRAMES = 2

    /** 播放端 AudioTrack 硬件环形缓冲（4 帧 = 80 ms）。 */
    const val PLAYBACK_HARDWARE_BUFFER_FRAMES = 4

    /** 录音端 AudioRecord 硬件环形缓冲（3 帧 = 60 ms），降低起发延迟。 */
    const val CAPTURE_HARDWARE_BUFFER_FRAMES = 3

    /** 兼容默认硬件环形缓冲帧数。 */
    const val HARDWARE_BUFFER_FRAMES = PLAYBACK_HARDWARE_BUFFER_FRAMES
}

data class AudioStats(
    val rxFrames: Long = 0,
    val txFrames: Long = 0,
    val txFailedFrames: Long = 0,
    val micPeak: Int = 0,
    val rxPeak: Int = 0,
    val droppedOldFrames: Long = 0,
    val underrunCount: Long = 0,
    val queuedFrames: Int = 0
)

enum class TxAudioSourceKind(val id: String, val label: String, val shortBadge: String) {
    MIC("mic", "麦克风（默认）", "麦克风"),
    LOCAL_AUDIO_FILE("local_file", "本地音频文件", "音源:文件"),
    APP_PLAYBACK_BRIDGE("app_bridge", "应用音频桥接", "音源:桥接");

    companion object {
        fun fromId(id: String?): TxAudioSourceKind =
            entries.firstOrNull { it.id == id } ?: MIC
    }
}
