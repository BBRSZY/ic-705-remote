package com.ic705.protocol.mdc1200

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 5 classic analog radio signaling standards (all pure JVM, 12 kHz / 16bit LE / 480 B aligned).
 */
enum class SignalingStandard(val id: String, val label: String) {
    MDC1200("mdc1200", "MDC1200"),
    MDC600("mdc600", "MDC600"),
    FLEETSYNC_1200("fleetsync", "FleetSync"),
    DTMF_ANI("dtmf", "DTMF ANI"),
    FIVE_TONE_ZVEI1("zvei1", "5-Tone");

    companion object {
        fun fromId(id: String?): SignalingStandard =
            entries.firstOrNull { it.id == id } ?: MDC1200
    }
}

/**
 * Kenwood FleetSync 1200 baud MSK PTT-ID encoder (1200/1800 Hz, 10 samples/bit at 12 kHz).
 * Emits standard 0x55 bit-sync preamble + 16-bit FleetSync sync word (0xC4D7) +
 * framed 4-hex ID + CRC-16, with CPS-style pretime / preamble / packetCount / postHold.
 */
object FleetSyncEncoder {
    const val SYNC_WORD_16 = 0xC4D7

    fun encodeFrames(
        unitIdHex: String,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        timing: MdcTimingParams = MdcTimingParams(),
        isPostId: Boolean = true,
    ): List<ByteArray> {
        val cleanId = Mdc1200Encoder.normalizeUnitId(unitIdHex)
        val idVal = cleanId.toInt(16)
        val t = timing.normalized()
        val preBits = t.preambleBytes * 8
        val statusByte = if (isPostId) 0x80 else 0x00
        val payload = intArrayOf(0x01, statusByte, (idVal ushr 8) and 0xFF, idVal and 0xFF)
        val crc = Mdc1200Encoder.crc16BitReversed(payload)
        val infoBytes = intArrayOf(
            payload[0], payload[1], payload[2], payload[3],
            crc and 0xFF, (crc ushr 8) and 0xFF,
        )

        val bits = BooleanArray(preBits + 16 + infoBytes.size * 8)
        for (i in 0 until preBits) bits[i] = (i and 1) == 1
        for (i in 0 until 16) bits[preBits + i] = ((SYNC_WORD_16 ushr (15 - i)) and 1) != 0
        var off = preBits + 16
        for (b in infoBytes) {
            for (bit in 7 downTo 0) bits[off++] = ((b ushr bit) and 1) != 0
        }

        val singlePcm = Mdc1200Encoder.modulate(bits, amplitude, samplesPerBit = Mdc1200Spec.SAMPLES_PER_BIT)
        val preSamples = t.pretimeMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val postSamples = t.postHoldMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val gapSamples = if (t.packetCount > 1) 40 * Mdc1200Spec.SAMPLE_RATE_HZ / 1000 else 0
        val rawTotal = preSamples + singlePcm.size * t.packetCount + gapSamples * (t.packetCount - 1) + postSamples
        val padded = ceil(rawTotal / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt() * Mdc1200Spec.FRAME_SAMPLES
        val out = ShortArray(padded)
        var pos = preSamples
        for (p in 0 until t.packetCount) {
            singlePcm.copyInto(out, pos)
            pos += singlePcm.size
            if (p < t.packetCount - 1) pos += gapSamples
        }
        return Mdc1200Encoder.shortsToFrames(out)
    }
}

/**
 * Standard DTMF ANI (PTT-ID) encoder: 4..8 chars of [0-9 A-D * #],
 * 60 ms dual-tone / 50 ms gap, 3 ms cosine fade-in/out.
 */
object DtmfAniEncoder {
    const val TONE_MS = 60
    const val GAP_MS = 50
    private const val FADE_MS = 3

    private val FREQS: Map<Char, Pair<Double, Double>> = mapOf(
        '1' to (697.0 to 1209.0), '2' to (697.0 to 1336.0), '3' to (697.0 to 1477.0), 'A' to (697.0 to 1633.0),
        '4' to (770.0 to 1209.0), '5' to (770.0 to 1336.0), '6' to (770.0 to 1477.0), 'B' to (770.0 to 1633.0),
        '7' to (852.0 to 1209.0), '8' to (852.0 to 1336.0), '9' to (852.0 to 1477.0), 'C' to (852.0 to 1633.0),
        '*' to (941.0 to 1209.0), '0' to (941.0 to 1336.0), '#' to (941.0 to 1477.0), 'D' to (941.0 to 1633.0),
    )

    fun normalizeCode(raw: String): String {
        val clean = raw.trim().uppercase()
        require(clean.length in 4..8) { "DTMF ANI code length must be 4..8, got \"$raw\"" }
        require(clean.all { it in FREQS }) { "DTMF ANI code must only contain 0-9 A-D * #, got \"$raw\"" }
        return clean
    }

    fun encodeFrames(
        code: String,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        timing: MdcTimingParams = MdcTimingParams(),
    ): List<ByteArray> {
        val normalized = normalizeCode(code)
        val t = timing.normalized()
        val amp = amplitude.coerceIn(0.1f, 0.95f).toDouble()
        val toneSamples = TONE_MS * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val gapSamples = GAP_MS * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val fadeSamples = minOf(FADE_MS * Mdc1200Spec.SAMPLE_RATE_HZ / 1000, toneSamples / 2)
        val singleSamples = normalized.length * toneSamples + (normalized.length - 1) * gapSamples
        val preSamples = t.pretimeMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val postSamples = t.postHoldMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val burstGapSamples = if (t.packetCount > 1) 120 * Mdc1200Spec.SAMPLE_RATE_HZ / 1000 else 0
        val rawTotal = preSamples + singleSamples * t.packetCount + burstGapSamples * (t.packetCount - 1) + postSamples
        val padded = ceil(rawTotal / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt() * Mdc1200Spec.FRAME_SAMPLES
        val out = ShortArray(padded)

        var pos = preSamples
        for (burst in 0 until t.packetCount) {
            for ((idx, ch) in normalized.withIndex()) {
                val (fLow, fHigh) = FREQS.getValue(ch)
                val w1 = 2.0 * PI * fLow / Mdc1200Spec.SAMPLE_RATE_HZ
                val w2 = 2.0 * PI * fHigh / Mdc1200Spec.SAMPLE_RATE_HZ
                for (i in 0 until toneSamples) {
                    val env = when {
                        fadeSamples > 0 && i < fadeSamples -> 0.5 - 0.5 * cos(PI * i / fadeSamples)
                        fadeSamples > 0 && i >= toneSamples - fadeSamples ->
                            0.5 - 0.5 * cos(PI * (toneSamples - 1 - i) / fadeSamples)
                        else -> 1.0
                    }
                    val v = 0.5 * (sin(w1 * i) + sin(w2 * i))
                    out[pos + i] = (amp * env * v * 32767.0).roundToInt().toShort()
                }
                pos += toneSamples
                if (idx < normalized.lastIndex) pos += gapSamples
            }
            if (burst < t.packetCount - 1) pos += burstGapSamples
        }
        return Mdc1200Encoder.shortsToFrames(out)
    }
}

/**
 * Standard 5-Tone ZVEI-1 selective-call encoder:
 * 5 digits (0-9), 70 ms per tone, automatic Repeat tone (R = 2600 Hz) substitution
 * when consecutive digits match.
 */
object FiveToneZvei1Encoder {
    const val TONE_MS = 70
    const val REPEAT_FREQ_HZ = 2600.0
    private const val FADE_MS = 3

    private val FREQ_TABLE = doubleArrayOf(
        2400.0, // 0
        1060.0, // 1
        1160.0, // 2
        1270.0, // 3
        1400.0, // 4
        1530.0, // 5
        1670.0, // 6
        1830.0, // 7
        2000.0, // 8
        2200.0, // 9
    )

    fun normalizeCode(raw: String): String {
        val clean = raw.trim()
        require(clean.length == 5 && clean.all { it in '0'..'9' }) {
            "5-Tone ZVEI-1 code must be exactly 5 digits, got \"$raw\""
        }
        return clean
    }

    /** Resolves exact ZVEI-1 frequencies including repeat tone substitution (`R = 2600 Hz`). */
    fun resolveFrequencies(code: String): DoubleArray {
        val normalized = normalizeCode(code)
        val freqs = DoubleArray(5)
        var prevDigit: Char? = null
        for (i in 0 until 5) {
            val ch = normalized[i]
            freqs[i] = if (ch == prevDigit) REPEAT_FREQ_HZ else FREQ_TABLE[ch - '0']
            prevDigit = if (ch == prevDigit) 'R' else ch
        }
        return freqs
    }

    fun encodeFrames(
        code: String,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        timing: MdcTimingParams = MdcTimingParams(),
    ): List<ByteArray> {
        val freqs = resolveFrequencies(code)
        val t = timing.normalized()
        val amp = amplitude.coerceIn(0.1f, 0.95f).toDouble()
        val toneSamples = TONE_MS * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val fadeSamples = minOf(FADE_MS * Mdc1200Spec.SAMPLE_RATE_HZ / 1000, toneSamples / 2)
        val singleSamples = freqs.size * toneSamples
        val preSamples = t.pretimeMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val postSamples = t.postHoldMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val burstGapSamples = if (t.packetCount > 1) 140 * Mdc1200Spec.SAMPLE_RATE_HZ / 1000 else 0
        val rawTotal = preSamples + singleSamples * t.packetCount + burstGapSamples * (t.packetCount - 1) + postSamples
        val padded = ceil(rawTotal / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt() * Mdc1200Spec.FRAME_SAMPLES
        val out = ShortArray(padded)

        var pos = preSamples
        for (burst in 0 until t.packetCount) {
            var phase = 0.0
            for (freq in freqs) {
                val omega = 2.0 * PI * freq / Mdc1200Spec.SAMPLE_RATE_HZ
                for (i in 0 until toneSamples) {
                    val env = when {
                        fadeSamples > 0 && i < fadeSamples -> 0.5 - 0.5 * cos(PI * i / fadeSamples)
                        fadeSamples > 0 && i >= toneSamples - fadeSamples ->
                            0.5 - 0.5 * cos(PI * (toneSamples - 1 - i) / fadeSamples)
                        else -> 1.0
                    }
                    out[pos + i] = (amp * env * sin(phase) * 32767.0).roundToInt().toShort()
                    phase += omega
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI
                }
                pos += toneSamples
            }
            if (burst < t.packetCount - 1) pos += burstGapSamples
        }
        return Mdc1200Encoder.shortsToFrames(out)
    }
}
