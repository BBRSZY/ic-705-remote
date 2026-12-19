package com.ic705.audio

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process

/**
 * Android 10+（API >= 29）媒体内录音频桥接源：
 * - 使用 [AudioPlaybackCaptureConfiguration] 匹配媒体 / 游戏 / 未知播放流；
 * - 强制调用 excludeUid(Process.myUid()) 排除自身 RX 喇叭音轨防止自激啸叫；
 * - 以 48kHz 单声道 16-bit PCM 采集后，经 [TxPcmProcessor] 降采样与增益限幅输出 12kHz 20ms 帧。
 */
@TargetApi(Build.VERSION_CODES.Q)
class PlaybackCaptureTxAudioSource(
    private val mediaProjectionProvider: () -> MediaProjection?,
    private val gainDbProvider: () -> Int
) : AudioCaptureSource {

    private val processor = TxPcmProcessor()
    private val captureBuf = ByteArray(AudioConfig.CAPTURE_FRAME_BYTES)
    @Volatile
    private var recorder: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun open() {
        if (recorder != null) return
        val projection = mediaProjectionProvider()
            ?: throw IllegalStateException("应用音频桥接未授权或已失效，请在功能设置重新授权")

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            AudioConfig.CAPTURE_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            throw IllegalStateException("AudioPlaybackCapture 不支持 48kHz 单声道配置（minBuf=$minBuf）")
        }
        val bufSize = maxOf(minBuf, AudioConfig.CAPTURE_FRAME_BYTES * AudioConfig.CAPTURE_HARDWARE_BUFFER_FRAMES)
        val rec = AudioRecord.Builder()
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioConfig.CAPTURE_SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("应用内录 AudioRecord 初始化失败（state=${rec.state}）")
        }
        processor.reset()
        rec.startRecording()
        recorder = rec
    }

    override fun readFrame(buffer: ByteArray): Int {
        val rec = recorder ?: return -1
        val read = rec.read(captureBuf, 0, captureBuf.size)
        if (read <= 0) return read
        return processor.processToMono16Le(
            srcPcm16Le = captureBuf,
            srcByteCount = read,
            srcSampleRateHz = AudioConfig.CAPTURE_SAMPLE_RATE_HZ,
            srcChannels = 1,
            gainDb = gainDbProvider(),
            dstOut = buffer
        )
    }

    override fun abort() {
        val rec = recorder ?: return
        try {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        } catch (_: IllegalStateException) {
            // 忽略未录音或已停止状态
        }
    }

    @Synchronized
    override fun close() {
        val rec = recorder
        recorder = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: IllegalStateException) {
                // 忽略已停止状态
            } finally {
                rec.release()
            }
        }
    }
}
