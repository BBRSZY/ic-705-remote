package com.ic705.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import java.io.Closeable

/** 下行播放槽接口（可由纯 JVM 假实现替换做单测）。 */
interface AudioPlaybackSink : Closeable {
    fun open()
    fun write(pcm: ByteArray): Int
    fun muteAndFlush()
    fun unmute()
    /** 返回当前播放头已消耗的单声道采样帧数（默认 0，供本机试听等待尾音播完）。 */
    fun playbackHeadPosition(): Int = 0
}

/** 上行采集源接口（可由纯 JVM 假实现替换做单测）。 */
interface AudioCaptureSource : Closeable {
    fun open()
    fun readFrame(buffer: ByteArray): Int

    /**
     * 可从任意线程调用的非销毁性中断通知：用于唤醒阻塞读取或标记结束，
     * 底层资源释放仍统一在采集线程 [close] 中完成，避免跨线程并发释放崩溃。
     */
    fun abort() {}
}

/** 统一发射音源抽象：标识音源类型并复用 [AudioCaptureSource] 帧读取契约。 */
interface TxAudioSource : AudioCaptureSource {
    val kind: TxAudioSourceKind
}

/** 默认麦克风音源：直接委托现有 [AndroidAudioRecordSource]，确保 FM2018 与既有参数零回归。 */
class MicTxAudioSource(
    private val delegate: AndroidAudioRecordSource = AndroidAudioRecordSource()
) : TxAudioSource, AudioCaptureSource by delegate {
    override val kind: TxAudioSourceKind = TxAudioSourceKind.MIC
    override fun abort() = delegate.abort()
}

/**
 * 兼容 Android 7.1.2 (API 25) 的 AudioTrack 播放实现。
 * 固定 12000 Hz / 单声道 / 16bit PCM，STREAM_MUSIC。
 */
class AndroidAudioTrackSink : AudioPlaybackSink {

    private var track: AudioTrack? = null

    @Volatile
    private var muted = false

    override fun open() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            AudioConfig.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            throw IllegalStateException("AudioTrack 不支持 12kHz 单声道配置（minBuf=$minBuf）")
        }
        val bufSize = maxOf(minBuf, AudioConfig.FRAME_BYTES * AudioConfig.PLAYBACK_HARDWARE_BUFFER_FRAMES)
        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AudioConfig.SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                AudioConfig.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
                AudioTrack.MODE_STREAM
            )
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            throw IllegalStateException("扬声器 AudioTrack 初始化失败（state=${created.state}）")
        }
        track = created
        if (!muted) {
            created.play()
        }
    }

    override fun write(pcm: ByteArray): Int {
        if (muted) return 0
        val t = track ?: return 0
        return t.write(pcm, 0, pcm.size)
    }

    override fun muteAndFlush() {
        muted = true
        val t = track ?: return
        try {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                t.pause()
            }
            t.flush()
        } catch (_: IllegalStateException) {
            // 释放阶段若状态已变，不向外二次抛错
        }
    }

    override fun unmute() {
        muted = false
        val t = track ?: return
        try {
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                t.play()
            }
        } catch (_: IllegalStateException) {
            // 由上层关闭重建
        }
    }

    override fun playbackHeadPosition(): Int {
        val t = track ?: return 0
        return try {
            t.playbackHeadPosition
        } catch (_: IllegalStateException) {
            0
        }
    }

    override fun close() {
        val t = track
        track = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.stop()
            } catch (_: IllegalStateException) {
                // 忽略已停止态
            } finally {
                t.release()
            }
        }
    }
}

data class MicProfile(
    val name: String,
    val audioSource: Int,
    val channelConfig: Int,
    val stereo: Boolean,
    val sampleRateHz: Int = AudioConfig.CAPTURE_SAMPLE_RATE_HZ
)

/**
 * 兼容 Android 7.1.2 (API 25) 的 AudioRecord 麦克风采集实现。
 *
 * 默认采用 48000 Hz 16bit 采集后降采样至 12000 Hz（480B/帧）；
 * 支持通过 [selectedProfile] 切换不同的硬件输入源或立体声/16kHz 通道，
 * 并提供 [probeBestProfile] 用于现场快速定位执法记录仪的有效物理麦通道。
 */
class AndroidAudioRecordSource(
    private val profileProvider: () -> MicProfile = { selectedProfile }
) : AudioCaptureSource {

    @Volatile
    private var recorder: AudioRecord? = null
    private var activeProfile: MicProfile = profileProvider()
    private var captureBuf = ByteArray(frameBytesFor(activeProfile))

    @SuppressLint("MissingPermission")
    override fun open() {
        if (recorder != null) return
        activeProfile = profileProvider()
        val frameBytes = frameBytesFor(activeProfile)
        captureBuf = ByteArray(frameBytes)

        val minBuf = AudioRecord.getMinBufferSize(
            activeProfile.sampleRateHz,
            activeProfile.channelConfig,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            throw IllegalStateException("AudioRecord 不支持 ${activeProfile.name}（minBuf=$minBuf）")
        }
        val bufSize = maxOf(minBuf, frameBytes * AudioConfig.CAPTURE_HARDWARE_BUFFER_FRAMES)
        val created = AudioRecord(
            activeProfile.audioSource,
            activeProfile.sampleRateHz,
            activeProfile.channelConfig,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize
        )
        if (created.state != AudioRecord.STATE_INITIALIZED) {
            created.release()
            throw IllegalStateException("麦克风(${activeProfile.name})初始化失败（缺少权限或被占用）")
        }
        created.startRecording()
        if (created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            created.release()
            throw IllegalStateException("麦克风(${activeProfile.name})启动录音失败（可能被其他应用抢占）")
        }
        recorder = created
    }

    override fun readFrame(buffer: ByteArray): Int {
        val r = recorder ?: return -1
        var offset = 0
        while (offset < captureBuf.size) {
            val n = r.read(captureBuf, offset, captureBuf.size - offset)
            if (n < 0) return n
            if (n == 0) break
            offset += n
        }
        if (offset == 0) return 0
        return when {
            activeProfile.stereo -> AudioConfig.stereo48kToMono12k(captureBuf, offset, buffer)
            activeProfile.sampleRateHz == AudioConfig.SAMPLE_RATE_HZ -> {
                val n = minOf(offset, buffer.size)
                captureBuf.copyInto(buffer, 0, 0, n)
                n
            }
            else -> AudioConfig.downsample48kTo12k(captureBuf, offset, buffer)
        }
    }

    override fun abort() {
        val r = recorder ?: return
        try {
            if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                r.stop()
            }
        } catch (_: IllegalStateException) {
            // 忽略未录音或已停止状态
        }
    }

    @Synchronized
    override fun close() {
        val r = recorder
        recorder = null
        if (r != null) {
            try {
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    r.stop()
                }
            } catch (_: IllegalStateException) {
                // 忽略已停止态
            } finally {
                r.release()
            }
        }
    }

    companion object {
        /** 有效语音峰值门槛（满量程 32767 约 -40 dB），用于过滤电路底噪（如 3~74）避免误判。 */
        const val MIN_VALID_VOICE_PEAK = 300

        val CANDIDATE_PROFILES = listOf(
            MicProfile("MIC_48K", MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_MONO, false, 48_000),
            MicProfile("CAMCORDER_48K", MediaRecorder.AudioSource.CAMCORDER, AudioFormat.CHANNEL_IN_MONO, false, 48_000),
            MicProfile("VOICE_REC_48K", MediaRecorder.AudioSource.VOICE_RECOGNITION, AudioFormat.CHANNEL_IN_MONO, false, 48_000),
            MicProfile("VOICE_COMM_48K", MediaRecorder.AudioSource.VOICE_COMMUNICATION, AudioFormat.CHANNEL_IN_MONO, false, 48_000),
            MicProfile("MIC_STEREO_48K", MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_STEREO, true, 48_000),
            MicProfile("MIC_12K", MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_MONO, false, 12_000)
        )

        @Volatile
        var selectedProfile: MicProfile = CANDIDATE_PROFILES.first()

        private fun frameBytesFor(p: MicProfile): Int {
            val channels = if (p.stereo) 2 else 1
            return (p.sampleRateHz * AudioConfig.FRAME_DURATION_MS / 1000) * channels * AudioConfig.BYTES_PER_SAMPLE
        }

        /**
         * 依次实测各候选麦克风输入源约 300ms，返回峰值报告并自动选中峰值最高的有效输入源。
         */
        fun probeBestProfile(): Pair<MicProfile?, String> {
            val report = StringBuilder()
            var bestProfile: MicProfile? = null
            var bestPeak = 0
            val outBuf = ByteArray(AudioConfig.FRAME_BYTES)

            for (profile in CANDIDATE_PROFILES) {
                val src = AndroidAudioRecordSource { profile }
                var maxPeak = 0
                try {
                    src.open()
                    repeat(15) {
                        val n = src.readFrame(outBuf)
                        if (n > 1) {
                            var i = 0
                            while (i + 1 < n) {
                                val s = ((outBuf[i + 1].toInt() shl 8) or (outBuf[i].toInt() and 0xFF)).toShort().toInt()
                                val abs = if (s < 0) -s else s
                                if (abs > maxPeak) maxPeak = abs
                                i += 2
                            }
                        }
                    }
                    if (report.isNotEmpty()) report.append(", ")
                    report.append("${profile.name}=$maxPeak")
                    if (maxPeak > bestPeak) {
                        bestPeak = maxPeak
                        bestProfile = profile
                    }
                } catch (t: Throwable) {
                    if (report.isNotEmpty()) report.append(", ")
                    report.append("${profile.name}=ERR(${t.javaClass.simpleName})")
                } finally {
                    src.close()
                }
                try {
                    Thread.sleep(80)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (bestProfile != null && bestPeak >= MIN_VALID_VOICE_PEAK) {
                selectedProfile = bestProfile
                return bestProfile to report.toString()
            }
            return null to report.toString()
        }
    }
}
