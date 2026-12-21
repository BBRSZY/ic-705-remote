package com.ic705.protocol.mdc1200

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.random.Random

class Mdc1200CodecTest {

    @Test
    fun `encodePttIdFrames emits exact 480B frames with at least 80ms trailing silence`() {
        val frames = Mdc1200Encoder.encodePttIdFrames("1234", isPostId = true, amplitude = 0.55f)
        assertTrue(frames.isNotEmpty())
        assertTrue(frames.all { it.size == Mdc1200Spec.FRAME_BYTES })

        val totalSamples = frames.size * Mdc1200Spec.FRAME_SAMPLES
        val expectedMinSamples = Mdc1200Spec.PAYLOAD_BITS * Mdc1200Spec.SAMPLES_PER_BIT + Mdc1200Spec.TRAILING_SILENCE_SAMPLES
        assertTrue(totalSamples >= expectedMinSamples, "totalSamples=$totalSamples expected>=$expectedMinSamples")

        // Last 960 samples (4 frames = 80ms) must be silent
        val tailFrames = frames.takeLast(4)
        for (f in tailFrames) {
            assertTrue(f.all { it == 0.toByte() }, "trailing silence frame must be all zero")
        }
    }

    @Test
    fun `clean 480B chunked loopback decodes pre and post IDs accurately`() {
        val ids = listOf("0001", "1234", "ABCD", "FFFF")
        val decoder = Mdc1200Decoder(clock = { 12345L })
        for (id in ids) {
            for (isPost in listOf(false, true)) {
                decoder.reset()
                val frames = Mdc1200Encoder.encodePttIdFrames(id, isPostId = isPost, amplitude = 0.55f)
                val decoded = mutableListOf<Mdc1200Packet>()
                for (frame in frames) {
                    decoded.addAll(decoder.feedPcm16Le(frame))
                }
                assertEquals(expected = 1, actual = decoded.size, message = "id=$id isPost=$isPost")
                val pkt = decoded.first()
                assertEquals(Mdc1200Spec.OP_PTT_ID, pkt.op)
                assertEquals(isPost, pkt.isPostId)
                assertEquals(id, pkt.unitIdHex)
                assertEquals(12345L, pkt.timestampMs)
                assertEquals("MDC1200: $id (${if (isPost) "Post" else "Pre"})", pkt.formatBadge())
            }
        }
    }

    @Test
    fun `multiple amplitudes decode cleanly`() {
        val decoder = Mdc1200Decoder()
        for (amp in listOf(0.20f, 0.55f, 0.90f)) {
            decoder.reset()
            val frames = Mdc1200Encoder.encodePttIdFrames("5A9C", isPostId = true, amplitude = amp)
            val decoded = frames.flatMap { decoder.feedPcm16Le(it) }
            assertEquals(expected = 1, actual = decoded.size, message = "amp=$amp")
            assertEquals("5A9C", decoded.first().unitIdHex)
        }
    }

    @Test
    fun `arbitrary sample offsets recover bit clock`() {
        val pcm = Mdc1200Encoder.encodePttId("BEEF", isPostId = false, amplitude = 0.55f)
        val decoder = Mdc1200Decoder()
        for (pad in 1..9) {
            decoder.reset()
            val shifted = ShortArray(pad + pcm.size)
            pcm.copyInto(shifted, pad)
            val decoded = decoder.feedSamples(shifted)
            assertEquals(expected = 1, actual = decoded.size, message = "pad=$pad")
            assertEquals("BEEF", decoded.first().unitIdHex)
            assertEquals(false, decoded.first().isPostId)
        }
    }

    @Test
    fun `light white noise loopback still decodes accurately`() {
        val rng = Random(42)
        val clean = Mdc1200Encoder.encodePttId("2468", isPostId = true, amplitude = 0.55f)
        val noisy = ShortArray(clean.size) { i ->
            val n = rng.nextInt(-1800, 1801)
            (clean[i] + n).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val decoder = Mdc1200Decoder()
        val decoded = decoder.feedSamples(noisy)
        assertEquals(1, decoded.size)
        assertEquals("2468", decoded.first().unitIdHex)
        assertEquals(true, decoded.first().isPostId)
    }

    @Test
    fun `long random white noise yields zero false positives`() {
        val rng = Random(999)
        val decoder = Mdc1200Decoder()
        val noise = ShortArray(Mdc1200Spec.SAMPLE_RATE_HZ * 5) {
            rng.nextInt(-15000, 15001).toShort()
        }
        val decoded = decoder.feedSamples(noise)
        assertEquals(0, decoded.size)
    }

    @Test
    fun `short unit id throws IllegalArgumentException`() {
        assertFailsWith<IllegalArgumentException> {
            Mdc1200Encoder.normalizeUnitId("12")
        }
    }

    @Test
    fun `non hex unit id throws IllegalArgumentException`() {
        assertFailsWith<IllegalArgumentException> {
            Mdc1200Encoder.normalizeUnitId("GHIJ")
        }
    }

    @Test
    fun `configurable preamble durations 170ms 210ms 450ms all decode cleanly`() {
        val decoder = Mdc1200Decoder(clock = { 999L })
        val durations = listOf(170, 210, 450)
        val frameCounts = mutableListOf<Int>()

        for (ms in durations) {
            for (isPost in listOf(false, true)) {
                decoder.reset()
                val frames = Mdc1200Encoder.encodePttIdFrames(
                    unitIdHex = "1234",
                    isPostId = isPost,
                    amplitude = 0.55f,
                    durationMs = ms
                )
                assertTrue(frames.isNotEmpty())
                assertTrue(frames.all { it.size == Mdc1200Spec.FRAME_BYTES })
                // 至少保留 4 帧（80 ms）尾部静音
                for (f in frames.takeLast(4)) {
                    assertTrue(f.all { it == 0.toByte() }, "durationMs=$ms trailing silence must be zero")
                }
                val decoded = frames.flatMap { decoder.feedPcm16Le(it) }
                assertEquals(expected = 1, actual = decoded.size, message = "durationMs=$ms isPost=$isPost")
                assertEquals("1234", decoded.first().unitIdHex)
                assertEquals(isPost, decoded.first().isPostId)
                if (isPost) frameCounts.add(frames.size)
            }
        }
        assertTrue(
            frameCounts[0] < frameCounts[1] && frameCounts[1] < frameCounts[2],
            "frameCounts must strictly grow with duration: $frameCounts"
        )
    }
}
