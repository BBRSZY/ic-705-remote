package com.ic705.protocol.mdc1200

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AnalogSignalingCodecTest {

    @Test
    fun `mdc1200 and mdc600 short and long preamble single and double burst loopback`() {
        for (proto in listOf(MdcProtocol.MDC1200, MdcProtocol.MDC600)) {
            val decoder = Mdc1200Decoder(clock = { 1000L }, protocol = proto)
            val otherProto = if (proto == MdcProtocol.MDC1200) MdcProtocol.MDC600 else MdcProtocol.MDC1200
            val otherDecoder = Mdc1200Decoder(clock = { 1000L }, protocol = otherProto)

            for (preambleBytes in listOf(2, 8, 40)) {
                for (pktCount in listOf(1, 2)) {
                    decoder.reset()
                    otherDecoder.reset()
                    val timing = MdcTimingParams(
                        pretimeMs = 40,
                        preambleBytes = preambleBytes,
                        packetCount = pktCount,
                        postHoldMs = 80,
                    )
                    val frames = Mdc1200Encoder.encodePacketFrames(
                        unitIdHex = "1234",
                        isPostId = true,
                        amplitude = 0.55f,
                        protocol = proto,
                        timing = timing,
                    )
                    assertTrue(frames.isNotEmpty())
                    assertTrue(frames.all { it.size == Mdc1200Spec.FRAME_BYTES })

                    val decoded = frames.flatMap { decoder.feedPcm16Le(it) }
                    val cross = frames.flatMap { otherDecoder.feedPcm16Le(it) }
                    assertEquals(
                        expected = pktCount,
                        actual = decoded.size,
                        message = "proto=$proto preambleBytes=$preambleBytes pktCount=$pktCount",
                    )
                    assertTrue(decoded.all { it.protocol == proto && it.unitIdHex == "1234" && it.isPostId })
                    assertEquals("${proto.label}: 1234 (Post)", decoded.first().formatBadge())
                    assertEquals(0, cross.size, "cross-decoder must ignore ${proto.label}")
                }
            }
        }
    }

    @Test
    fun `fleetsync 1200 emits 480B aligned frames and honors CPS timing`() {
        val single = FleetSyncEncoder.encodeFrames(
            unitIdHex = "A5B6",
            amplitude = 0.55f,
            timing = MdcTimingParams(pretimeMs = 40, preambleBytes = 8, packetCount = 1, postHoldMs = 80),
        )
        val dbl = FleetSyncEncoder.encodeFrames(
            unitIdHex = "A5B6",
            amplitude = 0.55f,
            timing = MdcTimingParams(pretimeMs = 40, preambleBytes = 8, packetCount = 2, postHoldMs = 80),
        )
        assertTrue(single.all { it.size == Mdc1200Spec.FRAME_BYTES })
        assertTrue(dbl.all { it.size == Mdc1200Spec.FRAME_BYTES })
        assertTrue(single.any { f -> f.any { it.toInt() != 0 } })
        assertTrue(dbl.size > single.size)
        // Leading 40ms (2 frames) and trailing 80ms (4 frames) must be silent
        assertTrue(single.take(2).all { f -> f.all { it.toInt() == 0 } })
        assertTrue(single.takeLast(4).all { f -> f.all { it.toInt() == 0 } })
    }

    @Test
    fun `dtmf ani encodes valid codes into 480B frames and rejects invalid`() {
        val frames = DtmfAniEncoder.encodeFrames(
            code = "1234*#",
            amplitude = 0.55f,
            timing = MdcTimingParams(pretimeMs = 20, packetCount = 1, postHoldMs = 80),
        )
        assertTrue(frames.isNotEmpty())
        assertTrue(frames.all { it.size == Mdc1200Spec.FRAME_BYTES })
        assertTrue(frames.any { f -> f.any { it.toInt() != 0 } })
        assertTrue(frames.takeLast(4).all { f -> f.all { it.toInt() == 0 } })

        assertFailsWith<IllegalArgumentException> { DtmfAniEncoder.normalizeCode("12") }
        assertFailsWith<IllegalArgumentException> { DtmfAniEncoder.normalizeCode("testpass9") }
        assertFailsWith<IllegalArgumentException> { DtmfAniEncoder.normalizeCode("12XZ") }
    }

    @Test
    fun `five tone zvei1 substitutes repeat tone and emits 480B aligned frames`() {
        val freqs = FiveToneZvei1Encoder.resolveFrequencies("11223")
        assertEquals(1060.0, freqs[0])
        assertEquals(FiveToneZvei1Encoder.REPEAT_FREQ_HZ, freqs[1])
        assertEquals(1160.0, freqs[2])
        assertEquals(FiveToneZvei1Encoder.REPEAT_FREQ_HZ, freqs[3])
        assertEquals(1270.0, freqs[4])

        val frames = FiveToneZvei1Encoder.encodeFrames(
            code = "11223",
            amplitude = 0.55f,
            timing = MdcTimingParams(pretimeMs = 40, packetCount = 1, postHoldMs = 80),
        )
        assertTrue(frames.isNotEmpty())
        assertTrue(frames.all { it.size == Mdc1200Spec.FRAME_BYTES })
        assertTrue(frames.any { f -> f.any { it.toInt() != 0 } })
        assertTrue(frames.takeLast(4).all { f -> f.all { it.toInt() == 0 } })

        assertFailsWith<IllegalArgumentException> { FiveToneZvei1Encoder.normalizeCode("1234") }
        assertFailsWith<IllegalArgumentException> { FiveToneZvei1Encoder.normalizeCode("12A45") }
    }
}
