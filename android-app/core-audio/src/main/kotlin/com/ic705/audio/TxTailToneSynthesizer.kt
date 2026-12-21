package com.ic705.audio

import java.util.Collections
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 发射尾音（PTT ID / 尾音提示音）模式，对应设置页下拉项。
 */
enum class TxTailMode(val id: String, val label: String) {
    MDC1200("mdc1200", "MDC1200"),
    CLASSIC_TONE("classic", "经典尾音"),
    LOCAL_FILE("local_file", "本地短音频");

    companion object {
        fun fromId(id: String?): TxTailMode =
            entries.firstOrNull { it.id == id } ?: MDC1200
    }
}

/**
 * 发射尾音时序：仅松手尾音（Post-ID）/ 仅按下前导（Pre-ID）/ 两者都发。
 */
enum class TxTailTiming(val id: String, val label: String) {
    POST_ID("post", "仅松手尾音"),
    PRE_ID("pre", "仅按下前导"),
    BOTH("both", "前导+尾音");

    companion object {
        fun fromId(id: String?): TxTailTiming =
            entries.firstOrNull { it.id == id } ?: POST_ID
    }
}

/** 6 种内置经典尾音预设（全部 12 kHz / 16bit LE / 480 B 对齐）。 */
enum class ClassicTailTone(val id: String, val label: String) {
    QUINDAR("quindar", "Quindar"),
    ROGER_BEEP("roger", "双音Roger"),
    TRIPLE_ROGER("triple_roger", "三音Roger"),
    TALK_PERMIT("talk_permit", "许可音"),
    CW_K("cw_k", "CW K"),
    CW_CALLSIGN("cw", "CW呼号");

    companion object {
        fun fromId(id: String?): ClassicTailTone =
            entries.firstOrNull { it.id == id } ?: QUINDAR
    }
}

/**
 * 发射尾音合成器（纯 Kotlin / JVM 可测，无 android.* 依赖）。
 *
 * 所有输出均为 12000 Hz / 16bit LE / 单声道、每帧精确 480 字节（240 样本 = 20 ms）的
 * 不可变帧列表，可直接注入 [AudioConfig] 约定的发射管线。
 *
 * - NASA Quindar：前导 2525 Hz / 尾音 2475 Hz，约 250 ms；
 * - Roger Beep：1500 Hz + 1850 Hz 双音；
 * - CW 呼号：750 Hz 莫尔斯电码，最长 2.0 s（100 帧）。
 */
object TxTailToneSynthesizer {

    const val SAMPLE_RATE_HZ = 12_000
    const val FRAME_SAMPLES = 240
    const val FRAME_BYTES = 480
    const val MAX_TAIL_FRAMES = 175
    const val MAX_TAIL_SAMPLES = MAX_TAIL_FRAMES * FRAME_SAMPLES // 42000 = 3.5 s

    /** 每段音调首尾的余弦淡入淡出时长（防咔哒声）。 */
    private const val FADE_MS = 5

    /** CW 每段电码的淡入淡出时长，避免点划边沿产生咔哒声。 */
    private const val CW_FADE_MS = 3

    private const val QUINDAR_INTRO_HZ = 2525.0
    private const val QUINDAR_OUTRO_HZ = 2475.0
    private const val QUINDAR_TONE_MS = 210
    private const val QUINDAR_TRAIL_SILENCE_MS = 40

    private const val ROGER_TONE1_HZ = 1000.0
    private const val ROGER_TONE1_MS = 55
    private const val ROGER_GAP_MS = 20
    private const val ROGER_TONE2_HZ = 1500.0
    private const val ROGER_TONE2_MS = 65
    private const val ROGER_TRAIL_SILENCE_MS = 40

    private const val TRIPLE_TONE1_HZ = 1000.0
    private const val TRIPLE_TONE2_HZ = 1300.0
    private const val TRIPLE_TONE3_HZ = 1600.0
    private const val TRIPLE_TONE_MS = 45
    private const val TRIPLE_GAP_MS = 18

    private const val TALK_PERMIT_HZ = 1800.0
    private const val TALK_PERMIT_CHIRP_MS = 25
    private const val TALK_PERMIT_GAP_MS = 22

    const val CW_MIN_CUSTOM_WPM = 22
    const val CW_DEFAULT_WPM = 28
    const val CW_MAX_CUSTOM_WPM = 32

    private const val CW_TONE_HZ = 750.0
    private const val CW_DEFAULT_CALLSIGN = "73"
    private const val CW_MIN_WPM = 5
    private const val CW_MAX_WPM = 60

    /** 国际莫尔斯电码表（A-Z、0-9、/、?）。 */
    private val MORSE: Map<Char, String> = mapOf(
        'A' to ".-", 'B' to "-...", 'C' to "-.-.", 'D' to "-..", 'E' to ".",
        'F' to "..-.", 'G' to "--.", 'H' to "....", 'I' to "..", 'J' to ".---",
        'K' to "-.-", 'L' to ".-..", 'M' to "--", 'N' to "-.", 'O' to "---",
        'P' to ".--.", 'Q' to "--.-", 'R' to ".-.", 'S' to "...", 'T' to "-",
        'U' to "..-", 'V' to "...-", 'W' to ".--", 'X' to "-..-", 'Y' to "-.--",
        'Z' to "--..",
        '0' to "-----", '1' to ".----", '2' to "..---", '3' to "...--", '4' to "....-",
        '5' to ".....", '6' to "-....", '7' to "--...", '8' to "---..", '9' to "----.",
        '/' to "-..-.", '?' to "..--.."
    )

    /**
     * NASA Quindar 音（阿波罗任务前后通联提示音）。
     * @param isIntro true = 前导 2525 Hz；false = 尾音 2475 Hz。
     */
    fun synthesizeQuindar(amplitude: Float = 0.55f, isIntro: Boolean = false): List<ByteArray> {
        val freq = if (isIntro) QUINDAR_INTRO_HZ else QUINDAR_OUTRO_HZ
        val samples = ShortArray(samplesForMs(QUINDAR_TONE_MS))
        renderTone(samples, 0, samples.size, freq, amplitude, FADE_MS, 0.0)
        // 尾部补 40 ms 静音（数组初始化即为 0）
        return sliceToFrames(padToFrame(samples, QUINDAR_TRAIL_SILENCE_MS))
    }

    /** 经典双音 Roger Beep：1000 Hz 55 ms + 20 ms 间隔 + 1500 Hz 65 ms + 40 ms 尾静音。 */
    fun synthesizeRogerBeep(amplitude: Float = 0.55f): List<ByteArray> {
        val totalMs = ROGER_TONE1_MS + ROGER_GAP_MS + ROGER_TONE2_MS + ROGER_TRAIL_SILENCE_MS
        val samples = ShortArray(samplesForMs(totalMs))
        var off = 0
        val n1 = samplesForMs(ROGER_TONE1_MS)
        renderTone(samples, off, n1, ROGER_TONE1_HZ, amplitude, FADE_MS, 0.0)
        off += n1 + samplesForMs(ROGER_GAP_MS)
        val n2 = samplesForMs(ROGER_TONE2_MS)
        renderTone(samples, off, n2, ROGER_TONE2_HZ, amplitude, FADE_MS, 0.0)
        return sliceToFrames(padToFrame(samples, 0))
    }

    /** 三音阶梯 Roger Beep：1000 Hz → 1300 Hz → 1600 Hz。 */
    fun synthesizeTripleRoger(amplitude: Float = 0.55f): List<ByteArray> {
        val totalMs = TRIPLE_TONE_MS * 3 + TRIPLE_GAP_MS * 2 + ROGER_TRAIL_SILENCE_MS
        val samples = ShortArray(samplesForMs(totalMs))
        val toneLen = samplesForMs(TRIPLE_TONE_MS)
        val gapLen = samplesForMs(TRIPLE_GAP_MS)
        var off = 0
        renderTone(samples, off, toneLen, TRIPLE_TONE1_HZ, amplitude, FADE_MS, 0.0)
        off += toneLen + gapLen
        renderTone(samples, off, toneLen, TRIPLE_TONE2_HZ, amplitude, FADE_MS, 0.0)
        off += toneLen + gapLen
        renderTone(samples, off, toneLen, TRIPLE_TONE3_HZ, amplitude, FADE_MS, 0.0)
        return sliceToFrames(padToFrame(samples, 0))
    }

    /** 摩托罗拉通话许可音（Talk Permit Chirp）：三连短促高频提示音。 */
    fun synthesizeTalkPermitChirp(amplitude: Float = 0.55f): List<ByteArray> {
        val totalMs = TALK_PERMIT_CHIRP_MS * 3 + TALK_PERMIT_GAP_MS * 2 + ROGER_TRAIL_SILENCE_MS
        val samples = ShortArray(samplesForMs(totalMs))
        val chirpLen = samplesForMs(TALK_PERMIT_CHIRP_MS)
        val gapLen = samplesForMs(TALK_PERMIT_GAP_MS)
        var off = 0
        repeat(3) { idx ->
            renderTone(samples, off, chirpLen, TALK_PERMIT_HZ, amplitude, CW_FADE_MS, 0.0)
            off += chirpLen
            if (idx < 2) off += gapLen
        }
        return sliceToFrames(padToFrame(samples, 0))
    }

    /** 经典 CW “K” 尾音（-.-）。 */
    fun synthesizeCwK(amplitude: Float = 0.55f, wpm: Int = CW_DEFAULT_WPM): List<ByteArray> =
        synthesizeCwCallsign("K", amplitude, wpm)

    /**
     * CW 呼号尾音：750 Hz 正弦，按 [wpm] 拍发呼号莫尔斯电码。
     * 空串（或无可编码字符）回退为 "73"；总时长截断至 2.0 s（24000 样本 = 100 帧）。
     * 字符之间 3 个点、单词之间 7 个单位间隔；收尾始终保留 1 个单位静音。
     */
    fun synthesizeCwCallsign(callsign: String, amplitude: Float = 0.55f, wpm: Int = 22): List<ByteArray> {
        val trimmed = callsign.trim()
        val text = if (trimmed.isEmpty()) CW_DEFAULT_CALLSIGN else trimmed.uppercase()
        val unit = (SAMPLE_RATE_HZ * 1.2 / wpm.coerceIn(CW_MIN_WPM, CW_MAX_WPM)).roundToInt().coerceAtLeast(1)
        val maxSamples = MAX_TAIL_SAMPLES
        val samples = ShortArray(maxSamples)
        var pos = 0
        var phase = 0.0

        // 先按"符号 + 跟随间隔"展开为 (是否是音, 长度) 序列
        val segs = ArrayList<Pair<Boolean, Int>>()
        var previousWasSpace = false
        for (c in text) {
            if (c.isWhitespace()) {
                if (!previousWasSpace) segs.add(false to unit * 7)
                previousWasSpace = true
                continue
            }
            val code = MORSE[c] ?: continue
            if (segs.isNotEmpty() && !previousWasSpace) segs.add(false to unit * 3)
            previousWasSpace = false
            for ((i, symbol) in code.withIndex()) {
                if (i > 0) segs.add(false to unit)
                segs.add(true to (if (symbol == '-') unit * 3 else unit))
            }
        }
        if (segs.isEmpty() || segs.none { it.first }) {
            // 无有效 ASCII 字符：退回 "73"
            if (text != CW_DEFAULT_CALLSIGN) {
                return synthesizeCwCallsign(CW_DEFAULT_CALLSIGN, amplitude, wpm)
            }
        }
        segs.add(false to unit)

        for ((isTone, len) in segs) {
            if (pos >= maxSamples) break
            val n = minOf(len, maxSamples - pos)
            if (isTone) {
                phase = renderTone(samples, pos, n, CW_TONE_HZ, amplitude, CW_FADE_MS, phase)
            }
            pos += n
        }
        return sliceToFrames(samples, pos.coerceAtMost(maxSamples))
    }

    /**
     * 经典尾音统一入口。
     * @param isPreId true = 前导（Quindar 使用 2525 Hz），false = 松手尾音。
     */
    fun synthesizeClassic(
        tone: ClassicTailTone,
        amplitude: Float = 0.55f,
        callsign: String = CW_DEFAULT_CALLSIGN,
        isPreId: Boolean = false,
        cwWpm: Int = CW_DEFAULT_WPM
    ): List<ByteArray> = when (tone) {
        ClassicTailTone.QUINDAR -> synthesizeQuindar(amplitude, isIntro = isPreId)
        ClassicTailTone.ROGER_BEEP -> synthesizeRogerBeep(amplitude)
        ClassicTailTone.TRIPLE_ROGER -> synthesizeTripleRoger(amplitude)
        ClassicTailTone.TALK_PERMIT -> synthesizeTalkPermitChirp(amplitude)
        ClassicTailTone.CW_K -> synthesizeCwK(amplitude, cwWpm)
        ClassicTailTone.CW_CALLSIGN -> synthesizeCwCallsign(callsign, amplitude, cwWpm)
    }

    /**
     * 将 16-bit PCM 样本转换为每帧精确 480 字节的 16bit LE [List]（不可变）。
     * 末帧不足 240 样本用 0 补齐；sampleCount 为 0 时返回空列表。
     */
    fun sliceToFrames(samples: ShortArray, sampleCount: Int = samples.size): List<ByteArray> {
        val count = sampleCount.coerceIn(0, samples.size)
        if (count == 0) return Collections.emptyList()
        val frameCount = (count + FRAME_SAMPLES - 1) / FRAME_SAMPLES
        val frames = ArrayList<ByteArray>(frameCount)
        for (f in 0 until frameCount) {
            val bytes = ByteArray(FRAME_BYTES)
            val start = f * FRAME_SAMPLES
            val end = minOf(start + FRAME_SAMPLES, count)
            for (i in start until end) {
                val v = samples[i].toInt()
                bytes[(i - start) * 2] = (v and 0xFF).toByte()
                bytes[(i - start) * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            frames.add(bytes)
        }
        return Collections.unmodifiableList(frames)
    }

    /**
     * 将 [TxPcmProcessor] 处理后的 12 kHz 单声道 16bit LE 字节按 [levelPercent]/100 缩放幅度，
     * 防削波限幅（-32767..32767），再切分为 480B 帧。
     */
    fun scaleToFrames(pcm12kMono16Le: ByteArray, byteCount: Int, levelPercent: Int): List<ByteArray> {
        val count = byteCount.coerceIn(0, pcm12kMono16Le.size)
        val scale = (levelPercent.coerceIn(20, 90) / 100.0)
        if (count < 2) return sliceToFrames(ShortArray(0), 0)
        val samples = ShortArray(count / 2)
        var off = 0
        for (i in samples.indices) {
            val v = ((pcm12kMono16Le[off + 1].toInt() shl 8) or (pcm12kMono16Le[off].toInt() and 0xFF)).toShort().toInt()
            samples[i] = (v * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            off += 2
        }
        return sliceToFrames(samples)
    }

    // ---- internals ----

    private fun samplesForMs(ms: Int): Int = SAMPLE_RATE_HZ * ms / 1000

    private fun padToFrame(samples: ShortArray, trailingSilenceMs: Int): ShortArray {
        val raw = samples.size + samplesForMs(trailingSilenceMs)
        val padded = (raw + FRAME_SAMPLES - 1) / FRAME_SAMPLES * FRAME_SAMPLES
        val out = ShortArray(padded)
        samples.copyInto(out)
        return out
    }

    /**
     * 在 [out] 的 [offset, offset+len) 区间写入正弦音，首尾 [fadeMs] 余弦淡入淡出。
     * 返回渲染结束后的相位（便于连续电码保持相位连续）。
     */
    private fun renderTone(
        out: ShortArray,
        offset: Int,
        len: Int,
        freqHz: Double,
        amplitude: Float,
        fadeMs: Int,
        initialPhase: Double
    ): Double {
        if (len <= 0) return initialPhase
        val amp = amplitude.coerceIn(0f, 0.95f).toDouble()
        val peak = amp * Short.MAX_VALUE.toDouble()
        val omega = 2.0 * PI * freqHz / SAMPLE_RATE_HZ
        val fade = minOf(samplesForMs(fadeMs), len / 2)
        var phase = initialPhase
        for (i in 0 until len) {
            val env = when {
                fade > 0 && i < fade -> 0.5 - 0.5 * cos(PI * i / fade)
                fade > 0 && i >= len - fade -> 0.5 - 0.5 * cos(PI * (len - 1 - i) / fade)
                else -> 1.0
            }
            out[offset + i] = (peak * env * sin(phase)).roundToInt().toShort()
            phase += omega
            if (phase > 2.0 * PI) phase -= 2.0 * PI
        }
        return phase
    }
}
