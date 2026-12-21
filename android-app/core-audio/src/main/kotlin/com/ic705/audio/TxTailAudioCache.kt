package com.ic705.audio

import android.content.Context
import com.ic705.protocol.mdc1200.DtmfAniEncoder
import com.ic705.protocol.mdc1200.FiveToneZvei1Encoder
import com.ic705.protocol.mdc1200.FleetSyncEncoder
import com.ic705.protocol.mdc1200.Mdc1200Encoder
import com.ic705.protocol.mdc1200.MdcProtocol
import com.ic705.protocol.mdc1200.MdcTimingParams
import com.ic705.protocol.mdc1200.SignalingStandard
import java.util.Collections

/**
 * 发射尾音帧预缓存：提前合成 / 解码 Pre-ID 与 Post-ID 尾音帧，PTT 切换时零延迟取用。
 *
 * - MDC1200：委托注入的 [mdcEncoder]（集成阶段传入 `Mdc1200Encoder::encodePttIdFrames`），
 *   避免 core-audio 与并行开发中的 MDC1200 编码器强耦合；
 * - 经典尾音：委托 [TxTailToneSynthesizer]；
 * - 本地短音频：缓存由 [cacheLocalAudioFromPcm16Le] / [cacheLocalAudioFromFile] 填充的
 *   最多 100 帧（2.0 s / 48000 B）音频。
 *
 * 所有 getter 返回不可变列表快照，可安全跨线程使用。
 */
class TxTailAudioCache(
    private val mdcEncoder: (unitIdHex: String, isPostId: Boolean, amplitude: Float) -> List<ByteArray> =
        { _, _, _ -> emptyList() },
    private val mdcEncoderWithDuration: (unitIdHex: String, isPostId: Boolean, amplitude: Float, durationMs: Int) -> List<ByteArray> =
        { unitIdHex, isPostId, amplitude, _ -> mdcEncoder(unitIdHex, isPostId, amplitude) }
) {

    private val lock = Any()

    private var localFrames: List<ByteArray> = Collections.emptyList()
    private var preFrames: List<ByteArray> = Collections.emptyList()
    private var postFrames: List<ByteArray> = Collections.emptyList()

    /** 复用既有 [TxPcmProcessor] 进行下混 / 重采样（非线程安全，仅在调用线程内使用）。 */
    private val pcmProcessor = TxPcmProcessor(AudioConfig.SAMPLE_RATE_HZ)

    /**
     * 将任意采样率 / 声道数的 16bit LE PCM 下混并重采样为 12 kHz 单声道，
     * 按 [levelPercent] 缩放幅度、防削波、截断至 <= [MAX_LOCAL_TAIL_BYTES]，
     * 补齐为 480B 整数倍帧并缓存。
     *
     * @return 缓存的不可变帧列表（可能为空）。
     */
    fun cacheLocalAudioFromPcm16Le(
        pcm16Le: ByteArray,
        sampleRateHz: Int,
        channels: Int,
        levelPercent: Int
    ): List<ByteArray> {
        val frames = if (pcm16Le.isEmpty() || sampleRateHz <= 0 || channels <= 0) {
            Collections.emptyList<ByteArray>()
        } else {
            pcmProcessor.reset()
            // 预留 1 样本余量，重采样产生的输出最多为 输入样本数 * 12k / srcRate
            val capacitySamples = minOf(
                TxTailToneSynthesizer.MAX_TAIL_SAMPLES + TxTailToneSynthesizer.FRAME_SAMPLES,
                (pcm16Le.size / (AudioConfig.BYTES_PER_SAMPLE * channels)) + 2
            )
            val scratch = ByteArray(capacitySamples * AudioConfig.BYTES_PER_SAMPLE)
            val outBytes = pcmProcessor.processToMono16Le(
                srcPcm16Le = pcm16Le,
                srcByteCount = pcm16Le.size,
                srcSampleRateHz = sampleRateHz,
                srcChannels = channels,
                gainDb = 0,
                dstOut = scratch
            )
            val clipped = minOf(outBytes, MAX_LOCAL_TAIL_BYTES)
            val scaled = TxTailToneSynthesizer.scaleToFrames(scratch, clipped, levelPercent)
            if (scaled.size > MAX_LOCAL_TAIL_FRAMES) scaled.subList(0, MAX_LOCAL_TAIL_FRAMES) else scaled
        }
        synchronized(lock) {
            localFrames = frames
        }
        return frames
    }

    /**
     * 离线读取本地音频文件（最多 [MAX_LOCAL_TAIL_FRAMES] 帧 = 2.0 s），按 [levelPercent]
     * 缩放幅度后缓存。复用 [LocalFileTxAudioSource] 的 WAV 直读 / MediaCodec 解码能力，
     * 关闭实时节拍，保证在单位测试或后台线程中快速完成。
     *
     * 读取失败时清除缓存并返回空列表。
     */
    fun cacheLocalAudioFromFile(context: Context, uriString: String, levelPercent: Int): List<ByteArray> {
        val frames = ArrayList<ByteArray>(MAX_LOCAL_TAIL_FRAMES)
        val source = LocalFileTxAudioSource(
            context = context,
            uriString = uriString,
            loopEnabled = false,
            gainDbProvider = { 0 },
            realtimePacing = false,
            stopAtEndOfStream = true
        )
        try {
            source.open()
            val frame = ByteArray(AudioConfig.FRAME_BYTES)
            while (frames.size < MAX_LOCAL_TAIL_FRAMES) {
                val n = source.readFrame(frame)
                if (n <= 0) break
                frames.add(scaleFrame(frame, n, levelPercent))
            }
        } catch (t: Throwable) {
            frames.clear()
        } finally {
            try {
                source.close()
            } catch (_: Throwable) {
            }
        }
        val result: List<ByteArray> = if (frames.isEmpty()) Collections.emptyList() else Collections.unmodifiableList(frames)
        synchronized(lock) {
            localFrames = result
        }
        return result
    }

    /**
     * 根据 [mode] 生成并缓存 Pre-ID / Post-ID 帧列表。
     *
     * @param mdcUnitIdHex MDC1200 单位 ID（4 位十六进制）。
     * @param levelPercent 幅度百分比（20..90），MDC1200 以 levelPercent/100f 传入编码器，
     *   经典尾音以 levelPercent/100f 作为振幅。
     * @param isPostId 生成本次帧时对应的前后导身份（MDC1200 会区分 Pre/Post 参数）。
     * @return Post 帧（未生成时为 Pre 帧）的不可变列表。
     */
    fun buildFrames(
        mode: TxTailMode,
        mdcUnitIdHex: String,
        classicTone: ClassicTailTone,
        callsign: String,
        levelPercent: Int,
        isPostId: Boolean,
        mdcDurationMs: Int = DEFAULT_MDC_DURATION_MS,
        signalingStandard: SignalingStandard = SignalingStandard.MDC1200,
        timing: MdcTimingParams = MdcTimingParams(),
        dtmfCode: String = "1234",
        fiveToneCode: String = "12345",
        cwWpm: Int = TxTailToneSynthesizer.CW_DEFAULT_WPM,
        useCpsTiming: Boolean = false
    ): List<ByteArray> {
        val amp = levelPercent / 100f
        val generated: Pair<List<ByteArray>, List<ByteArray>>? = when (mode) {
            TxTailMode.MDC1200 -> {
                val unitId = mdcUnitIdHex.trim().uppercase()
                if (useCpsTiming) {
                    val pre = encodeSignaling(signalingStandard, unitId, dtmfCode, fiveToneCode, amp, timing, isPostId = false)
                    val post = encodeSignaling(signalingStandard, unitId, dtmfCode, fiveToneCode, amp, timing, isPostId = true)
                    safeList(pre) to safeList(post)
                } else {
                    safeList(mdcEncoderWithDuration(unitId, false, amp, mdcDurationMs)) to
                        safeList(mdcEncoderWithDuration(unitId, true, amp, mdcDurationMs))
                }
            }
            TxTailMode.CLASSIC_TONE ->
                TxTailToneSynthesizer.synthesizeClassic(classicTone, amp, callsign, isPreId = true, cwWpm = cwWpm) to
                    TxTailToneSynthesizer.synthesizeClassic(classicTone, amp, callsign, isPreId = false, cwWpm = cwWpm)
            // 本地短音频不区分前后导，直接复用已缓存内容
            TxTailMode.LOCAL_FILE -> null
        }
        synchronized(lock) {
            if (generated != null) {
                preFrames = generated.first
                postFrames = generated.second
                // 同一个类只保留一套尾音，切换模式时释放旧的本地缓存
                localFrames = Collections.emptyList()
            } else {
                preFrames = localFrames
                postFrames = localFrames
            }
            return if (isPostId) postFrames else preFrames
        }
    }

    /** 仅按下前导帧（不可变快照）。 */
    fun getPreFrames(): List<ByteArray> = synchronized(lock) { preFrames }

    /** 仅松手尾音帧（不可变快照）。 */
    fun getPostFrames(): List<ByteArray> = synchronized(lock) { postFrames }

    /** 清空本地短音频缓存（当前为本地短音频模式时，Pre/Post 一并置空）。 */
    fun clearLocalCache() {
        synchronized(lock) {
            localFrames = Collections.emptyList()
            if (preFrames === postFrames) {
                preFrames = Collections.emptyList()
                postFrames = Collections.emptyList()
            }
        }
    }

    private fun scaleFrame(frame: ByteArray, byteCount: Int, levelPercent: Int): ByteArray {
        val scale = levelPercent.coerceIn(0, 100) / 100.0
        val out = ByteArray(AudioConfig.FRAME_BYTES)
        val count = minOf(byteCount, frame.size) / 2
        for (i in 0 until count) {
            val v = ((frame[i * 2 + 1].toInt() shl 8) or (frame[i * 2].toInt() and 0xFF)).toShort().toInt()
            val scaled = kotlin.math.round(v * scale).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (scaled and 0xFF).toByte()
            out[i * 2 + 1] = ((scaled shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun encodeSignaling(
        standard: SignalingStandard,
        unitIdHex: String,
        dtmfCode: String,
        fiveToneCode: String,
        amplitude: Float,
        timing: MdcTimingParams,
        isPostId: Boolean
    ): List<ByteArray> = when (standard) {
        SignalingStandard.MDC1200 -> Mdc1200Encoder.encodePacketFrames(
            unitIdHex = runCatching { Mdc1200Encoder.normalizeUnitId(unitIdHex) }.getOrDefault("1234"),
            isPostId = isPostId,
            amplitude = amplitude,
            protocol = MdcProtocol.MDC1200,
            timing = timing
        )
        SignalingStandard.MDC600 -> Mdc1200Encoder.encodePacketFrames(
            unitIdHex = runCatching { Mdc1200Encoder.normalizeUnitId(unitIdHex) }.getOrDefault("1234"),
            isPostId = isPostId,
            amplitude = amplitude,
            protocol = MdcProtocol.MDC600,
            timing = timing
        )
        SignalingStandard.FLEETSYNC_1200 -> FleetSyncEncoder.encodeFrames(
            unitIdHex = runCatching { Mdc1200Encoder.normalizeUnitId(unitIdHex) }.getOrDefault("1234"),
            amplitude = amplitude,
            timing = timing,
            isPostId = isPostId
        )
        SignalingStandard.DTMF_ANI -> DtmfAniEncoder.encodeFrames(
            code = runCatching { DtmfAniEncoder.normalizeCode(dtmfCode) }.getOrDefault("1234"),
            amplitude = amplitude,
            timing = timing
        )
        SignalingStandard.FIVE_TONE_ZVEI1 -> FiveToneZvei1Encoder.encodeFrames(
            code = runCatching { FiveToneZvei1Encoder.normalizeCode(fiveToneCode) }.getOrDefault("12345"),
            amplitude = amplitude,
            timing = timing
        )
    }

    private fun safeList(frames: List<ByteArray>?): List<ByteArray> {
        if (frames == null || frames.isEmpty()) return Collections.emptyList()
        // 复制一层，防止调用方后续修改外部可变列表
        return Collections.unmodifiableList(ArrayList(frames))
    }

    companion object {
        /** 默认 MDC1200 可闻蛙叫时长（ms）。 */
        const val DEFAULT_MDC_DURATION_MS = 210

        /** 本地短音频最长时长（3.0 s）。 */
        const val MAX_LOCAL_TAIL_MS = 3000

        /** 本地短音频最长帧数：150 * 20 ms = 3000 ms。 */
        const val MAX_LOCAL_TAIL_FRAMES = MAX_LOCAL_TAIL_MS / AudioConfig.FRAME_DURATION_MS // 150

        /** 本地短音频最大字节数：150 * 480 B = 72000 B。 */
        const val MAX_LOCAL_TAIL_BYTES = MAX_LOCAL_TAIL_FRAMES * AudioConfig.FRAME_BYTES // 72_000
    }
}
