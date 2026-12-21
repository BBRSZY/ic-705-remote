package com.ic705.protocol.mdc1200

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * Pure-JVM MDC1200 / MDC600 PTT-ID codec (no android.* dependencies).
 *
 * Wire format of a single packet (continuous-phase MSK, 1200 Hz mark / 1800 Hz space):
 *   - MDC1200 : 1200 baud, 10 samples/bit at 12 kHz
 *   - MDC600  :  600 baud, 20 samples/bit at 12 kHz
 *
 *   leading silence   : pretimeMs (0..500 ms, default 40 ms)
 *   bit-sync preamble : preambleBytes * 8 bits of standard 0x55 alternating bits (0..40 B, default 8 B)
 *   sync word         : 40 bits = 0x07092A446F
 *   info block        : 56 bits, MSB first
 *                         op, arg, unitIdHi, unitIdLo, crcLo, crcHi, reserved(0)
 *                         crc = bit-reversed CRC-16-CCITT (poly 0x1021, init 0xFFFF)
 *                               over [op, arg, idHi, idLo]
 *   coded block       : 112 bits = 56 info bits through R = 1/2, K = 7 convolutional
 *                         code (g0 = 0b1111011, g1 = 0b1010111)
 *   interleaving      : 16 x 7 matrix, written column-wise, read row-wise
 *   scrambler         : XOR with the 112-bit PN mask (0xCDE4 repeated 7 times)
 *   packetCount       : 1 (single) or 2 (double-burst)
 *   trailing silence  : postHoldMs (40..200 ms, default 80 ms), padded to 240 samples (480 B)
 */

/** MDC baud-rate variant sharing the exact same packet/CRC/FEC format. */
enum class MdcProtocol(val id: String, val label: String, val baudRate: Int, val samplesPerBit: Int) {
    MDC1200("mdc1200", "MDC1200", 1_200, 10),
    MDC600("mdc600", "MDC600", 600, 20);

    companion object {
        fun fromId(id: String?): MdcProtocol =
            entries.firstOrNull { it.id == id } ?: MDC1200
    }
}

/**
 * Motorola CPS-style tunable signaling timing parameters.
 */
data class MdcTimingParams(
    val pretimeMs: Int = DEFAULT_PRETIME_MS,
    val preambleBytes: Int = DEFAULT_PREAMBLE_BYTES,
    val packetCount: Int = DEFAULT_PACKET_COUNT,
    val postHoldMs: Int = DEFAULT_POST_HOLD_MS,
) {
    fun normalized(): MdcTimingParams = MdcTimingParams(
        pretimeMs = pretimeMs.coerceIn(MIN_PRETIME_MS, MAX_PRETIME_MS),
        preambleBytes = preambleBytes.coerceIn(MIN_PREAMBLE_BYTES, MAX_PREAMBLE_BYTES),
        packetCount = packetCount.coerceIn(MIN_PACKET_COUNT, MAX_PACKET_COUNT),
        postHoldMs = postHoldMs.coerceIn(MIN_POST_HOLD_MS, MAX_POST_HOLD_MS),
    )

    companion object {
        const val MIN_PRETIME_MS = 0
        const val MAX_PRETIME_MS = 500
        const val STEP_PRETIME_MS = 20
        const val DEFAULT_PRETIME_MS = 40

        const val MIN_PREAMBLE_BYTES = 0
        const val MAX_PREAMBLE_BYTES = 40
        const val STEP_PREAMBLE_BYTES = 2
        const val DEFAULT_PREAMBLE_BYTES = 8

        const val MIN_PACKET_COUNT = 1
        const val MAX_PACKET_COUNT = 2
        const val DEFAULT_PACKET_COUNT = 1

        const val MIN_POST_HOLD_MS = 40
        const val MAX_POST_HOLD_MS = 200
        const val STEP_POST_HOLD_MS = 20
        const val DEFAULT_POST_HOLD_MS = 80
    }
}

/** One decoded MDC1200 or MDC600 PTT-ID packet. */
data class Mdc1200Packet(
    val op: Int,
    val arg: Int,
    val unitIdHex: String,
    val timestampMs: Long,
    val protocol: MdcProtocol = MdcProtocol.MDC1200,
) {
    val isPostId: Boolean get() = (arg and 0x80) != 0

    fun formatBadge(): String = "${protocol.label}: $unitIdHex (${if (isPostId) "Post" else "Pre"})"
}

/** Protocol constants shared by [Mdc1200Encoder] and [Mdc1200Decoder]. */
object Mdc1200Spec {
    const val SAMPLE_RATE_HZ = 12_000
    const val BAUD_RATE = 1_200
    const val SAMPLES_PER_BIT = 10
    const val FRAME_SAMPLES = 240
    const val FRAME_BYTES = 480

    const val SYNC_WORD = 0x07092A446FL

    const val OP_PTT_ID = 0x01
    const val ARG_PRE_ID = 0x00
    const val ARG_POST_ID = 0x80

    const val DEFAULT_AMPLITUDE = 0.55f
    const val TRAILING_SILENCE_MS = 80

    const val MIN_DURATION_MS = 170
    const val DEFAULT_DURATION_MS = 210
    const val MAX_DURATION_MS = 450
    const val MIN_PREAMBLE_BITS = 40

    const val PREAMBLE_BITS = 100
    const val SYNC_BITS = 40
    const val INFO_BYTES = 7
    const val INFO_BITS = INFO_BYTES * 8
    const val CODED_BITS = INFO_BITS * 2
    const val INTERLEAVE_COLUMNS = 16
    const val INTERLEAVE_ROWS = 7
    const val SYNC_AND_INFO_BITS = SYNC_BITS + CODED_BITS
    const val PAYLOAD_BITS = PREAMBLE_BITS + SYNC_AND_INFO_BITS
    const val TRAILING_SILENCE_SAMPLES = SAMPLE_RATE_HZ * TRAILING_SILENCE_MS / 1000

    /** Maximum number of bit errors tolerated in the captured 40-bit sync word. */
    const val SYNC_MAX_BIT_ERRORS = 2

    /** Standard MDC1200 112-bit scrambler: 0xCDE4 repeated 7 times. */
    val SCRAMBLE_MASK: BooleanArray =
        BooleanArray(CODED_BITS) { i -> ((0xCDE4 ushr (15 - i % 16)) and 1) != 0 }

    const val FREQ_MARK_HZ = 1_200.0
    const val FREQ_SPACE_HZ = 1_800.0

    fun preambleBitsForDurationMs(durationMs: Int): Int {
        val clampedMs = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        val totalPayloadBits = (clampedMs * BAUD_RATE + 500) / 1000
        val rawPreamble = (totalPayloadBits - SYNC_AND_INFO_BITS).coerceAtLeast(MIN_PREAMBLE_BITS)
        return rawPreamble and 1.inv()
    }

    internal fun intToBits(value: Long, count: Int): BooleanArray =
        BooleanArray(count) { i -> ((value ushr (count - 1 - i)) and 1L) != 0L }

    internal fun bitsToInt(bits: BooleanArray, from: Int, count: Int): Long {
        var v = 0L
        for (i in 0 until count) v = (v shl 1) or (if (bits[from + i]) 1L else 0L)
        return v
    }

    val SYNC_BITS_ARRAY: BooleanArray = intToBits(SYNC_WORD, SYNC_BITS)

    val PREAMBLE_AND_SYNC: BooleanArray = BooleanArray(PREAMBLE_BITS + SYNC_BITS) { i ->
        if (i < PREAMBLE_BITS) (i and 1) == 1 else SYNC_BITS_ARRAY[i - PREAMBLE_BITS]
    }
}

/** Encoder side of the MDC1200 / MDC600 PTT-ID codec. */
object Mdc1200Encoder {

    fun normalizeUnitId(unitIdHex: String): String {
        val clean = buildString {
            for (c in unitIdHex) if (!c.isWhitespace()) append(c)
        }.uppercase()
        require(clean.length == 4) {
            "Unit id must contain exactly 4 hex digits, got \"$unitIdHex\""
        }
        require(clean.all { it in '0'..'9' || it in 'A'..'F' }) {
            "Unit id must be hexadecimal (0-9A-F), got \"$unitIdHex\""
        }
        return clean
    }

    fun crc16BitReversed(bytes: IntArray): Int {
        var crc = 0xFFFF
        for (b in bytes) {
            for (bit in 7 downTo 0) {
                val msb = ((crc ushr 15) and 1) xor ((b ushr bit) and 1)
                crc = ((crc shl 1) and 0xFFFF) xor (if (msb != 0) 0x1021 else 0)
            }
        }
        return Integer.reverse(crc) ushr 16
    }

    fun unitCrc(op: Int, arg: Int, unitIdHex: String): Int {
        val id = normalizeUnitId(unitIdHex).toInt(16)
        return crc16BitReversed(intArrayOf(op and 0xFF, arg and 0xFF, (id ushr 8) and 0xFF, id and 0xFF))
    }

    fun codedBits(op: Int, arg: Int, unitIdHex: String): BooleanArray {
        val id = normalizeUnitId(unitIdHex).toInt(16)
        val crc = unitCrc(op, arg, unitIdHex)
        var info = 0L
        info = (info shl 8) or (op and 0xFF).toLong()
        info = (info shl 8) or (arg and 0xFF).toLong()
        info = (info shl 8) or ((id ushr 8) and 0xFF).toLong()
        info = (info shl 8) or (id and 0xFF).toLong()
        info = (info shl 8) or (crc and 0xFF).toLong()
        info = (info shl 8) or ((crc ushr 8) and 0xFF).toLong()
        info = info shl 8
        val coded = ConvolutionalCode.encode(Mdc1200Spec.intToBits(info, Mdc1200Spec.INFO_BITS))
        val interleaved = interleave(coded)
        for (i in interleaved.indices) interleaved[i] = interleaved[i] xor Mdc1200Spec.SCRAMBLE_MASK[i]
        return interleaved
    }

    fun payloadBits(
        unitIdHex: String,
        isPostId: Boolean = true,
        op: Int = Mdc1200Spec.OP_PTT_ID,
        arg: Int = if (isPostId) Mdc1200Spec.ARG_POST_ID else Mdc1200Spec.ARG_PRE_ID,
        preambleBits: Int = Mdc1200Spec.PREAMBLE_BITS,
    ): BooleanArray {
        val safePreamble = preambleBits.coerceAtLeast(0) and 1.inv()
        val bits = BooleanArray(safePreamble + Mdc1200Spec.SYNC_AND_INFO_BITS)
        // Standard 0x55 alternating preamble bits (0,1,0,1...)
        for (i in 0 until safePreamble) {
            bits[i] = (i and 1) == 1
        }
        Mdc1200Spec.SYNC_BITS_ARRAY.copyInto(bits, safePreamble)
        codedBits(op, arg, unitIdHex).copyInto(bits, safePreamble + Mdc1200Spec.SYNC_BITS)
        return bits
    }

    fun interleave(coded: BooleanArray): BooleanArray {
        require(coded.size == Mdc1200Spec.CODED_BITS) { "coded block must be ${Mdc1200Spec.CODED_BITS} bits" }
        val out = BooleanArray(coded.size)
        var k = 0
        for (col in 0 until Mdc1200Spec.INTERLEAVE_COLUMNS) {
            for (row in 0 until Mdc1200Spec.INTERLEAVE_ROWS) {
                out[row * Mdc1200Spec.INTERLEAVE_COLUMNS + col] = coded[k++]
            }
        }
        return out
    }

    fun modulate(
        bits: BooleanArray,
        amplitude: Float,
        initialPhase: Double = 0.0,
        samplesPerBit: Int = Mdc1200Spec.SAMPLES_PER_BIT,
    ): ShortArray {
        val amp = amplitude.coerceIn(0.1f, 0.95f).toDouble()
        val spb = samplesPerBit.coerceAtLeast(1)
        val out = ShortArray(bits.size * spb)
        var phase = initialPhase
        for (b in bits.indices) {
            val freq = if (bits[b]) Mdc1200Spec.FREQ_MARK_HZ else Mdc1200Spec.FREQ_SPACE_HZ
            val step = 2.0 * PI * freq / Mdc1200Spec.SAMPLE_RATE_HZ
            for (s in 0 until spb) {
                phase += step
                if (phase >= 2.0 * PI) phase -= 2.0 * PI
                out[b * spb + s] = (amp * sin(phase) * 32767.0).roundToInt().toShort()
            }
        }
        return out
    }

    fun encodePttId(
        unitIdHex: String,
        isPostId: Boolean = true,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        op: Int = Mdc1200Spec.OP_PTT_ID,
        arg: Int = if (isPostId) Mdc1200Spec.ARG_POST_ID else Mdc1200Spec.ARG_PRE_ID,
        preambleBits: Int = Mdc1200Spec.PREAMBLE_BITS,
    ): ShortArray {
        val payload = modulate(payloadBits(unitIdHex, isPostId, op, arg, preambleBits), amplitude)
        val total = payload.size + Mdc1200Spec.TRAILING_SILENCE_SAMPLES
        val padded = ceil(total / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt() * Mdc1200Spec.FRAME_SAMPLES
        val out = ShortArray(padded)
        payload.copyInto(out)
        return out
    }

    fun encodePttIdFrames(
        unitIdHex: String,
        isPostId: Boolean = true,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        durationMs: Int = Mdc1200Spec.DEFAULT_DURATION_MS,
    ): List<ByteArray> {
        val preambleBits = Mdc1200Spec.preambleBitsForDurationMs(durationMs)
        val pcm = encodePttId(unitIdHex, isPostId, amplitude, preambleBits = preambleBits)
        return shortsToFrames(pcm)
    }

    /**
     * Full CPS-parameterized encoder for both MDC1200 (1200 baud) and MDC600 (600 baud).
     */
    fun encodePacketFrames(
        unitIdHex: String,
        isPostId: Boolean = true,
        amplitude: Float = Mdc1200Spec.DEFAULT_AMPLITUDE,
        protocol: MdcProtocol = MdcProtocol.MDC1200,
        timing: MdcTimingParams = MdcTimingParams(),
        op: Int = Mdc1200Spec.OP_PTT_ID,
        arg: Int = if (isPostId) Mdc1200Spec.ARG_POST_ID else Mdc1200Spec.ARG_PRE_ID,
    ): List<ByteArray> {
        val t = timing.normalized()
        val preSamples = t.pretimeMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val postSamples = t.postHoldMs * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        val interPacketGapSamples = if (t.packetCount > 1) {
            // Brief 40ms gap for double-burst clarity & reliable independent packet decode
            40 * Mdc1200Spec.SAMPLE_RATE_HZ / 1000
        } else {
            0
        }
        val singleBits = payloadBits(
            unitIdHex = unitIdHex,
            isPostId = isPostId,
            op = op,
            arg = arg,
            preambleBits = t.preambleBytes * 8,
        )
        val singlePcm = modulate(singleBits, amplitude, samplesPerBit = protocol.samplesPerBit)
        val bodySamples = singlePcm.size * t.packetCount + interPacketGapSamples * (t.packetCount - 1)
        val rawTotal = preSamples + bodySamples + postSamples
        val padded = ceil(rawTotal / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt() * Mdc1200Spec.FRAME_SAMPLES
        val out = ShortArray(padded)
        var offset = preSamples
        for (p in 0 until t.packetCount) {
            singlePcm.copyInto(out, offset)
            offset += singlePcm.size
            if (p < t.packetCount - 1) offset += interPacketGapSamples
        }
        return shortsToFrames(out)
    }

    internal fun shortsToFrames(pcm: ShortArray): List<ByteArray> {
        val frameCount = ceil(pcm.size / Mdc1200Spec.FRAME_SAMPLES.toDouble()).toInt()
        if (frameCount <= 0) return emptyList()
        return List(frameCount) { f ->
            val bytes = ByteArray(Mdc1200Spec.FRAME_BYTES)
            val base = f * Mdc1200Spec.FRAME_SAMPLES
            val end = minOf(base + Mdc1200Spec.FRAME_SAMPLES, pcm.size)
            for (i in base until end) {
                val v = pcm[i].toInt()
                val bi = (i - base) * 2
                bytes[bi] = (v and 0xFF).toByte()
                bytes[bi + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            bytes
        }
    }
}

/** R = 1/2, K = 7 convolutional code shared by encoder and decoder. */
internal object ConvolutionalCode {
    const val K = 7
    const val STATES = 1 shl (K - 1)
    const val G0 = 0b1111011
    const val G1 = 0b1010111

    private fun parity(v: Int): Int {
        var x = v
        x = x xor (x ushr 4)
        x = x xor (x ushr 2)
        x = x xor (x ushr 1)
        return x and 1
    }

    val OUTPUTS: Array<IntArray> = Array(STATES) { s ->
        IntArray(2) { b ->
            val reg = (b shl (K - 1)) or s
            (parity(reg and G0) shl 1) or parity(reg and G1)
        }
    }

    fun nextState(state: Int, bit: Int): Int = ((state ushr 1) or (bit shl (K - 2))) and (STATES - 1)

    fun encode(bits: BooleanArray): BooleanArray {
        val out = BooleanArray(bits.size * 2)
        var state = 0
        for (i in bits.indices) {
            val b = if (bits[i]) 1 else 0
            val o = OUTPUTS[state][b]
            out[2 * i] = (o ushr 1) and 1 != 0
            out[2 * i + 1] = o and 1 != 0
            state = nextState(state, b)
        }
        return out
    }

    fun decode(coded: BooleanArray): BooleanArray {
        require(coded.size % 2 == 0) { "coded block must have an even number of bits" }
        val steps = coded.size / 2
        val big = 1 shl 20
        val pm = IntArray(STATES) { big }
        pm[0] = 0
        val nextPm = IntArray(STATES)
        val decisions = Array(steps) { ByteArray(STATES) }
        val prevStates = Array(steps) { ByteArray(STATES) }
        for (t in 0 until steps) {
            nextPm.fill(big)
            val r = (if (coded[2 * t]) 2 else 0) or (if (coded[2 * t + 1]) 1 else 0)
            val dec = decisions[t]
            val prev = prevStates[t]
            for (state in 0 until STATES) {
                val base = pm[state]
                if (base >= big) continue
                for (b in 0..1) {
                    val ns = nextState(state, b)
                    val cand = base + Integer.bitCount(OUTPUTS[state][b] xor r)
                    if (cand < nextPm[ns]) {
                        nextPm[ns] = cand
                        dec[ns] = b.toByte()
                        prev[ns] = state.toByte()
                    }
                }
            }
            nextPm.copyInto(pm)
        }
        var state = 0
        var bestMetric = pm[0]
        for (s in 1 until STATES) {
            if (pm[s] < bestMetric) {
                bestMetric = pm[s]
                state = s
            }
        }
        val out = BooleanArray(steps)
        for (t in steps - 1 downTo 0) {
            val b = decisions[t][state].toInt()
            out[t] = b != 0
            state = prevStates[t][state].toInt() and 0xFF
        }
        return out
    }
}

/**
 * Streaming pure-JVM MDC1200 / MDC600 decoder (12 kHz PCM -> [Mdc1200Packet]).
 */
class Mdc1200Decoder(
    private val clock: () -> Long = System::currentTimeMillis,
    val protocol: MdcProtocol = MdcProtocol.MDC1200,
) {
    private val spb = protocol.samplesPerBit
    private val windowLen = Mdc1200Spec.SYNC_AND_INFO_BITS
    private val dedupeCooldownSamples = spb * 40L // 33ms @ MDC1200, 67ms @ MDC600

    private val cos12 = DoubleArray(spb) { k -> cos(2.0 * PI * Mdc1200Spec.FREQ_MARK_HZ * k / Mdc1200Spec.SAMPLE_RATE_HZ) }
    private val sin12 = DoubleArray(spb) { k -> sin(2.0 * PI * Mdc1200Spec.FREQ_MARK_HZ * k / Mdc1200Spec.SAMPLE_RATE_HZ) }
    private val cos18 = DoubleArray(spb) { k -> cos(2.0 * PI * Mdc1200Spec.FREQ_SPACE_HZ * k / Mdc1200Spec.SAMPLE_RATE_HZ) }
    private val sin18 = DoubleArray(spb) { k -> sin(2.0 * PI * Mdc1200Spec.FREQ_SPACE_HZ * k / Mdc1200Spec.SAMPLE_RATE_HZ) }

    private val sampleRing = DoubleArray(spb)
    private var ringFilled = 0
    private var sampleIndex = 0L

    private val bitHistory = Array(spb) { BooleanArray(windowLen) }
    private val bitWritePos = IntArray(spb)
    private val bitCount = IntArray(spb)

    private val codedScratch = BooleanArray(Mdc1200Spec.CODED_BITS)
    private val deinterleavedScratch = BooleanArray(Mdc1200Spec.CODED_BITS)

    private var lastEmitSampleIndex = Long.MIN_VALUE / 2
    private var lastEmitKey = -1

    fun reset() {
        sampleRing.fill(0.0)
        ringFilled = 0
        sampleIndex = 0L
        for (p in 0 until spb) {
            bitHistory[p].fill(false)
            bitWritePos[p] = 0
            bitCount[p] = 0
        }
        lastEmitSampleIndex = Long.MIN_VALUE / 2
        lastEmitKey = -1
    }

    fun feedSamples(samples: ShortArray, count: Int = samples.size): List<Mdc1200Packet> {
        val n = count.coerceIn(0, samples.size)
        if (n == 0) return emptyList()
        var results: MutableList<Mdc1200Packet>? = null
        for (i in 0 until n) {
            val pkt = pushSample(samples[i].toDouble())
            if (pkt != null) {
                if (results == null) results = ArrayList(2)
                results.add(pkt)
            }
        }
        return results ?: emptyList()
    }

    fun feedPcm16Le(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): List<Mdc1200Packet> {
        val start = offset.coerceIn(0, pcm.size)
        val end = (start + length).coerceIn(start, pcm.size)
        val sampleCount = (end - start) / 2
        if (sampleCount <= 0) return emptyList()
        var results: MutableList<Mdc1200Packet>? = null
        var off = start
        for (i in 0 until sampleCount) {
            val s = (((pcm[off + 1].toInt() and 0xFF) shl 8) or (pcm[off].toInt() and 0xFF)).toShort()
            off += 2
            val pkt = pushSample(s.toDouble())
            if (pkt != null) {
                if (results == null) results = ArrayList(2)
                results.add(pkt)
            }
        }
        return results ?: emptyList()
    }

    private fun pushSample(s: Double): Mdc1200Packet? {
        val ringPos = (sampleIndex % spb).toInt()
        sampleRing[ringPos] = s
        sampleIndex++
        if (ringFilled < spb) {
            ringFilled++
            return null
        }

        var i12 = 0.0
        var q12 = 0.0
        var i18 = 0.0
        var q18 = 0.0
        var energy = 0.0
        var idx = ringPos + 1
        for (k in 0 until spb) {
            if (idx >= spb) idx = 0
            val v = sampleRing[idx++]
            energy += v * v
            i12 += v * cos12[k]
            q12 += v * sin12[k]
            i18 += v * cos18[k]
            q18 += v * sin18[k]
        }
        if (energy < MIN_WINDOW_ENERGY) {
            return null
        }

        val e12 = i12 * i12 + q12 * q12
        val e18 = i18 * i18 + q18 * q18
        val bit = e12 >= e18

        val lane = ringPos
        val hist = bitHistory[lane]
        val w = bitWritePos[lane]
        hist[w] = bit
        bitWritePos[lane] = if (w + 1 == windowLen) 0 else w + 1
        if (bitCount[lane] < windowLen) {
            bitCount[lane]++
            return null
        }

        val start = bitWritePos[lane]
        var syncErrors = 0
        val syncBits = Mdc1200Spec.SYNC_BITS_ARRAY
        for (k in 0 until Mdc1200Spec.SYNC_BITS) {
            var p = start + k
            if (p >= windowLen) p -= windowLen
            if (hist[p] != syncBits[k]) {
                syncErrors++
                if (syncErrors > Mdc1200Spec.SYNC_MAX_BIT_ERRORS) return null
            }
        }

        for (k in 0 until Mdc1200Spec.CODED_BITS) {
            var p = start + Mdc1200Spec.SYNC_BITS + k
            if (p >= windowLen) p -= windowLen
            codedScratch[k] = hist[p] xor Mdc1200Spec.SCRAMBLE_MASK[k]
        }

        var outIdx = 0
        for (col in 0 until Mdc1200Spec.INTERLEAVE_COLUMNS) {
            for (row in 0 until Mdc1200Spec.INTERLEAVE_ROWS) {
                deinterleavedScratch[outIdx++] = codedScratch[row * Mdc1200Spec.INTERLEAVE_COLUMNS + col]
            }
        }

        val infoBits = ConvolutionalCode.decode(deinterleavedScratch)
        if (infoBits.size < Mdc1200Spec.INFO_BITS) return null

        val op = Mdc1200Spec.bitsToInt(infoBits, 0, 8).toInt() and 0xFF
        val arg = Mdc1200Spec.bitsToInt(infoBits, 8, 8).toInt() and 0xFF
        val idHi = Mdc1200Spec.bitsToInt(infoBits, 16, 8).toInt() and 0xFF
        val idLo = Mdc1200Spec.bitsToInt(infoBits, 24, 8).toInt() and 0xFF
        val crcLo = Mdc1200Spec.bitsToInt(infoBits, 32, 8).toInt() and 0xFF
        val crcHi = Mdc1200Spec.bitsToInt(infoBits, 40, 8).toInt() and 0xFF
        val receivedCrc = crcLo or (crcHi shl 8)
        val expectedCrc = Mdc1200Encoder.crc16BitReversed(intArrayOf(op, arg, idHi, idLo))
        if (receivedCrc != expectedCrc) return null

        val unitId = (idHi shl 8) or idLo
        val emitKey = (op shl 24) or (arg shl 16) or unitId
        if (emitKey == lastEmitKey && (sampleIndex - lastEmitSampleIndex) < dedupeCooldownSamples) {
            return null
        }
        lastEmitKey = emitKey
        lastEmitSampleIndex = sampleIndex

        val unitIdHex = String.format("%04X", unitId)
        return Mdc1200Packet(
            op = op,
            arg = arg,
            unitIdHex = unitIdHex,
            timestampMs = clock(),
            protocol = protocol,
        )
    }

    private companion object {
        const val MIN_WINDOW_ENERGY = 1_000.0
    }
}
