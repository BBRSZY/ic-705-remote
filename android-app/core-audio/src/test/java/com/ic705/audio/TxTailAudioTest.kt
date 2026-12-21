package com.ic705.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class TxTailAudioTest {

    // ---------- helpers ----------

    private fun assertValidFrames(frames: List<ByteArray>, expectedFrames: Int? = null) {
        assertTrue("帧列表不应为空", frames.isNotEmpty())
        for ((idx, f) in frames.withIndex()) {
            assertEquals("第 $idx 帧字节数", 480, f.size)
        }
        if (expectedFrames != null) assertEquals("帧数", expectedFrames, frames.size)
        assertTrue("帧内容不应全为 0", frames.any { f -> f.any { it.toInt() != 0 } })
    }

    private fun framesToSamples(frames: List<ByteArray>): ShortArray {
        val bb = ByteBuffer.allocate(frames.size * 480).order(ByteOrder.LITTLE_ENDIAN)
        frames.forEach { bb.put(it) }
        bb.flip()
        return ShortArray(bb.remaining() / 2) { bb.short }
    }

    private fun peak(frames: List<ByteArray>): Int =
        framesToSamples(frames).maxOfOrNull { abs(it.toInt()) } ?: 0

    private fun samplesToLe(samples: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { bb.putShort(it) }
        return bb.array()
    }

    /** Goertzel：估算单一频率的归一化幅度（相对满幅）。 */
    private fun goertzel(samples: ShortArray, from: Int, to: Int, freqHz: Double): Double {
        val n = to - from
        val w = 2.0 * PI * freqHz / AudioConfig.SAMPLE_RATE_HZ
        val coeff = 2.0 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in from until to) {
            val x = samples[i] / 32768.0
            val s0 = x + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return sqrt(power) * 2.0 / n
    }

    private fun assertSilent(samples: ShortArray, from: Int, to: Int) {
        for (i in from until to) assertEquals("样本 $i 应为静音", 0, samples[i].toInt())
    }

    private fun assertThrowsUnsupported(block: () -> Unit) {
        try {
            block()
            fail("Expected UnsupportedOperationException")
        } catch (_: UnsupportedOperationException) {
            // expected
        }
    }

    // ---------- Quindar ----------

    @Test
    fun quindarOutro_isFrameAligned_andUses2475Hz() {
        val frames = TxTailToneSynthesizer.synthesizeQuindar(amplitude = 0.55f, isIntro = false)
        assertValidFrames(frames, expectedFrames = 13) // 250 ms -> 3000 samples -> 13 x 240
        val s = framesToSamples(frames)
        val outro = goertzel(s, 240, 2400, 2475.0)
        val intro = goertzel(s, 240, 2400, 2525.0)
        assertTrue("2475 Hz 能量应占主导: outro=$outro intro=$intro", outro > intro * 1.5)
        assertTrue("尾音幅度应接近 0.55: $outro", outro in 0.40..0.65)
        assertSilent(s, s.size - 480, s.size)
        assertEquals("首样本淡入应为 0", 0, s[0].toInt())
    }

    @Test
    fun quindarIntro_isFrameAligned_andUses2525Hz() {
        val frames = TxTailToneSynthesizer.synthesizeQuindar(amplitude = 0.55f, isIntro = true)
        assertValidFrames(frames, expectedFrames = 13)
        val s = framesToSamples(frames)
        val intro = goertzel(s, 240, 2400, 2525.0)
        val outro = goertzel(s, 240, 2400, 2475.0)
        assertTrue("2525 Hz 能量应占主导: intro=$intro outro=$outro", intro > outro * 1.5)
    }

    // ---------- Roger Beep ----------

    @Test
    fun rogerBeep_isFrameAligned_andContainsBothTones() {
        val frames = TxTailToneSynthesizer.synthesizeRogerBeep()
        assertValidFrames(frames, expectedFrames = 9) // 55 + 20 + 65 + 40 = 180 ms -> 2160
        val s = framesToSamples(frames)
        val t1 = goertzel(s, 60, 600, 1000.0)
        val t2 = goertzel(s, 60, 600, 1500.0)
        assertTrue("第一段应为 1000 Hz: $t1 vs $t2", t1 > t2 * 1.5)
        val t3 = goertzel(s, 960, 1620, 1500.0)
        val t4 = goertzel(s, 960, 1620, 1000.0)
        assertTrue("第二段应为 1500 Hz: $t3 vs $t4", t3 > t4 * 1.5)
        assertSilent(s, s.size - 480, s.size)
    }

    @Test
    fun allSixClassicPresets_areFrameAligned_andNonZero() {
        for (tone in ClassicTailTone.entries) {
            val frames = TxTailToneSynthesizer.synthesizeClassic(
                tone = tone,
                amplitude = 0.55f,
                callsign = "BG5ABC",
                isPreId = false,
                cwWpm = 28
            )
            assertValidFrames(frames)
            assertTrue("tone=$tone must be <= 175 frames", frames.size <= TxTailToneSynthesizer.MAX_TAIL_FRAMES)
        }
        val triple = framesToSamples(TxTailToneSynthesizer.synthesizeTripleRoger())
        assertTrue(goertzel(triple, 60, 480, 1000.0) > 0.25)
        val talkPermit = framesToSamples(TxTailToneSynthesizer.synthesizeTalkPermitChirp())
        assertTrue(goertzel(talkPermit, 40, 260, 1800.0) > 0.25)
        val cwSlow = TxTailToneSynthesizer.synthesizeCwCallsign("BG5", wpm = 22)
        val cwFast = TxTailToneSynthesizer.synthesizeCwCallsign("BG5", wpm = 32)
        assertTrue("22 WPM 应比 32 WPM 更长: slow=${cwSlow.size} fast=${cwFast.size}", cwSlow.size > cwFast.size)
    }

    // ---------- CW ----------

    @Test
    fun cwCallsign_isFrameAligned_andNonZero() {
        val frames = TxTailToneSynthesizer.synthesizeCwCallsign("BG5ABC", wpm = 22)
        assertValidFrames(frames)
        assertTrue(frames.size <= TxTailToneSynthesizer.MAX_TAIL_FRAMES)
        val s = framesToSamples(frames)
        val best750 = (0 until s.size - 240 step 120).maxOfOrNull { off -> goertzel(s, off, off + 240, 750.0) } ?: 0.0
        assertTrue("750 Hz 局部能量应显著: $best750", best750 > 0.3)
    }

    @Test
    fun cwCallsign_emptyStringFallsBackTo73() {
        val fallback = TxTailToneSynthesizer.synthesizeCwCallsign("")
        val explicit73 = TxTailToneSynthesizer.synthesizeCwCallsign("73")
        assertValidFrames(fallback)
        assertEquals(explicit73.size, fallback.size)
        for (i in fallback.indices) assertArrayEquals(explicit73[i], fallback[i])
        assertEquals(explicit73.size, TxTailToneSynthesizer.synthesizeCwCallsign("   ").size)
    }

    @Test
    fun cwCallsign_longStringIsTruncatedTo175Frames() {
        val frames = TxTailToneSynthesizer.synthesizeCwCallsign(
            "BG5ABC/P QRZ DE BG5ABC/P TEST testpass90",
            wpm = 15
        )
        assertValidFrames(frames, expectedFrames = 175)
        assertEquals(84_000, frames.sumOf { it.size })
    }

    // ---------- sliceToFrames ----------

    @Test
    fun sliceToFrames_zeroSamples_returnsEmpty() {
        assertTrue(TxTailToneSynthesizer.sliceToFrames(ShortArray(0)).isEmpty())
        assertTrue(TxTailToneSynthesizer.sliceToFrames(ShortArray(10), 0).isEmpty())
    }

    @Test
    fun sliceToFrames_oneSample_isZeroPaddedToSingleFrame() {
        val frames = TxTailToneSynthesizer.sliceToFrames(shortArrayOf(1234))
        assertEquals(1, frames.size)
        assertEquals(480, frames[0].size)
        val bb = ByteBuffer.wrap(frames[0]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1234.toShort(), bb.short)
        for (i in 1 until 240) assertEquals("pad $i", 0.toShort(), bb.short)
    }

    @Test
    fun sliceToFrames_exactly240Samples_isOneFullFrame() {
        val samples = ShortArray(240) { (it - 120).toShort() }
        val frames = TxTailToneSynthesizer.sliceToFrames(samples)
        assertEquals(1, frames.size)
        assertEquals(480, frames[0].size)
        assertArrayEquals(samplesToLe(samples), frames[0])
    }

    @Test
    fun sliceToFrames_241Samples_isTwoFramesWithZeroPadding() {
        val samples = ShortArray(241) { (it * 2 - 240).toShort() }
        val frames = TxTailToneSynthesizer.sliceToFrames(samples)
        assertEquals(2, frames.size)
        assertEquals(480, frames[1].size)
        val second = ByteBuffer.wrap(frames[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(samples[240], second.short)
        for (i in 1 until 240) assertEquals("pad $i", 0.toShort(), second.short)
        assertEquals(samples[0], ByteBuffer.wrap(frames[0]).order(ByteOrder.LITTLE_ENDIAN).short)
        assertEquals(0x10, frames[0][0].toInt() and 0xFF) // -240 = 0xFF10
        assertEquals(0xFF, frames[0][1].toInt() and 0xFF)
    }

    // ---------- cacheLocalAudioFromPcm16Le ----------

    /** 44.1 kHz 立体声：左声道 [freqHz] 正弦（0.5 幅度），右声道静音。 */
    private fun stereo44k1(framesPerChannel: Int, freqHz: Double = 1000.0): ByteArray {
        val bb = ByteBuffer.allocate(framesPerChannel * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until framesPerChannel) {
            val l = (0.5 * sin(2.0 * PI * freqHz * i / 44_100.0) * Short.MAX_VALUE).roundToInt().toShort()
            bb.putShort(l)
            bb.putShort(0)
        }
        return bb.array()
    }

    @Test
    fun cacheLocalAudioFromPcm16Le_resamples44100StereoTo12kMono() {
        val cache = TxTailAudioCache()
        val frames = cache.cacheLocalAudioFromPcm16Le(stereo44k1(44_100), 44_100, 2, levelPercent = 80)

        assertValidFrames(frames, expectedFrames = 50) // 1.0 s -> 12000 samples -> 50 帧
        val s = framesToSamples(frames)
        assertTrue("重采样后应保留 1 kHz 正弦", goertzel(s, 0, s.size, 1000.0) > 0.12)

        val p = peak(frames)
        val expected = 0.25 * 32767.0 * 0.8
        assertTrue("幅度应按 80% 缩放: peak=$p expected≈$expected",
            p in (expected * 0.8).toInt()..(expected * 1.1).toInt())

        assertNotSame(frames, cache.getPreFrames())
        assertSame(cache.getPreFrames(), cache.getPostFrames())
        assertThrowsUnsupported { (cache.getPostFrames() as MutableList<ByteArray>).add(ByteArray(480)) }
    }

    @Test
    fun cacheLocalAudioFromPcm16Le_truncatesOver3SecondsTo150Frames() {
        val cache = TxTailAudioCache()
        val frames = cache.cacheLocalAudioFromPcm16Le(stereo44k1(44_100 * 4), 44_100, 2, levelPercent = 100)
        assertEquals(TxTailAudioCache.MAX_LOCAL_TAIL_FRAMES, frames.size)
        assertEquals(150, frames.size)
        assertEquals(TxTailAudioCache.MAX_LOCAL_TAIL_BYTES, frames.sumOf { it.size })
        assertEquals(72_000, frames.sumOf { it.size })
        assertTrue(frames.all { it.size == 480 })
        assertEquals(3000, TxTailAudioCache.MAX_LOCAL_TAIL_MS)

        // 12 kHz 立体声 5 秒输入同样截断到 150 帧
        val stereo12k = ByteBuffer.allocate(12_000 * 5 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(12_000 * 5) {
            stereo12k.putShort(10_000)
            stereo12k.putShort(10_000)
        }
        assertEquals(150, cache.cacheLocalAudioFromPcm16Le(stereo12k.array(), 12_000, 2, 55).size)
    }

    @Test
    fun cacheLocalAudioFromPcm16Le_levelScalingIsClampedAndNoClip() {
        val cache = TxTailAudioCache()
        val n = 24_000 // 0.5 s @ 12 kHz 单声道满幅方波
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) bb.putShort(if ((i / 10) % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE)
        val pcm = bb.array()

        val lowPeak = peak(cache.cacheLocalAudioFromPcm16Le(pcm, 12_000, 1, levelPercent = 0)) // clamp 20%
        assertTrue("levelPercent 下限 20%: $lowPeak", lowPeak in (32767 * 0.19).toInt()..(32767 * 0.21).toInt())

        val high = cache.cacheLocalAudioFromPcm16Le(pcm, 12_000, 1, levelPercent = 300) // clamp 90%
        val highPeak = peak(high)
        assertTrue("levelPercent 上限 90%: $highPeak", highPeak in (32767 * 0.89).toInt()..(32767 * 0.91).toInt())
        assertEquals(100, high.size)
        assertTrue(high.all { frame -> frame.size == 480 })
    }

    @Test
    fun cacheLocalAudioFromPcm16Le_emptyInputClearsCache() {
        val cache = TxTailAudioCache()
        assertTrue(cache.cacheLocalAudioFromPcm16Le(stereo44k1(4410), 44_100, 2, 55).isNotEmpty())
        assertTrue(cache.cacheLocalAudioFromPcm16Le(ByteArray(0), 44_100, 2, 55).isEmpty())
        assertTrue(cache.getPostFrames().isEmpty())
        assertTrue(cache.cacheLocalAudioFromPcm16Le(stereo44k1(4410), 0, 2, 55).isEmpty())
    }

    @Test
    fun clearLocalCache_releasesLocalFrames() {
        val cache = TxTailAudioCache()
        assertTrue(cache.cacheLocalAudioFromPcm16Le(stereo44k1(4410), 44_100, 2, 55).isNotEmpty())
        cache.clearLocalCache()
        assertTrue(cache.getPreFrames().isEmpty())
        assertTrue(cache.getPostFrames().isEmpty())
    }

    // ---------- buildFrames ----------

    @Test
    fun buildFrames_mdc1200_invokesInjectedEncoderWithLevelAndIsPostId() {
        val calls = mutableListOf<Triple<String, Boolean, Float>>()
        val postPayload = listOf(ByteArray(480) { (it and 0x7F).toByte() })
        val prePayload = listOf(ByteArray(480) { 0x11 })
        val cache = TxTailAudioCache(mdcEncoder = { unitIdHex, isPostId, amplitude ->
            calls.add(Triple(unitIdHex, isPostId, amplitude))
            if (isPostId) postPayload else prePayload
        })

        val returned = cache.buildFrames(
            mode = TxTailMode.MDC1200,
            mdcUnitIdHex = "0a1b",
            classicTone = ClassicTailTone.QUINDAR,
            callsign = "73",
            levelPercent = 70,
            isPostId = true
        )

        assertEquals(2, calls.size)
        assertEquals(Triple("0A1B", false, 0.70f), calls[0])
        assertEquals(Triple("0A1B", true, 0.70f), calls[1])
        assertEquals(0.7f, calls[1].third, 0f)
        assertEquals(postPayload.size, returned.size)
        assertArrayEquals(postPayload[0], returned[0])
        assertEquals(postPayload.size, cache.getPostFrames().size)
        assertArrayEquals(postPayload[0], cache.getPostFrames()[0])
        assertEquals(prePayload.size, cache.getPreFrames().size)
        assertArrayEquals(prePayload[0], cache.getPreFrames()[0])
    }

    @Test
    fun buildFrames_mdc1200_passesIsPostIdFalseForPreId() {
        val calls = mutableListOf<Pair<Boolean, Float>>()
        val cache = TxTailAudioCache(mdcEncoder = { _, isPostId, amplitude ->
            calls.add(isPostId to amplitude)
            emptyList()
        })
        val frames = cache.buildFrames(TxTailMode.MDC1200, "1234", ClassicTailTone.QUINDAR, "73", 55, isPostId = false)
        assertEquals(listOf(false to 0.55f, true to 0.55f), calls)
        assertTrue(frames.isEmpty())
        assertTrue(cache.getPostFrames().isEmpty())
    }

    @Test
    fun buildFrames_defaultEncoderYieldsEmptyMdcFrames() {
        val cache = TxTailAudioCache()
        assertTrue(cache.buildFrames(TxTailMode.MDC1200, "ABCD", ClassicTailTone.QUINDAR, "73", 55, true).isEmpty())
    }

    @Test
    fun buildFrames_classicTone_createsPreAndPostFrames() {
        val cache = TxTailAudioCache()
        val post = cache.buildFrames(TxTailMode.CLASSIC_TONE, "ABCD", ClassicTailTone.ROGER_BEEP, "73", 55, true)
        assertValidFrames(post)
        assertValidFrames(cache.getPreFrames())
        assertSame(cache.getPostFrames(), post)
        assertNotSame(cache.getPreFrames()[0], post[0])
    }

    @Test
    fun buildFrames_localFileMode_reusesCachedLocalAudio() {
        val cache = TxTailAudioCache()
        cache.cacheLocalAudioFromPcm16Le(stereo44k1(4410), 44_100, 2, 55)
        val returned = cache.buildFrames(TxTailMode.LOCAL_FILE, "ABCD", ClassicTailTone.QUINDAR, "73", 55, true)
        assertTrue(returned.isNotEmpty())
        assertSame(cache.getPreFrames(), cache.getPostFrames())
        assertEquals(returned, cache.getPostFrames())
        cache.clearLocalCache()
        assertTrue(cache.buildFrames(TxTailMode.LOCAL_FILE, "ABCD", ClassicTailTone.QUINDAR, "73", 55, true).isEmpty())
    }

    // ---------- enums ----------

    @Test
    fun enums_fromIdRoundTripAndFallback() {
        TxTailMode.entries.forEach { assertEquals(it, TxTailMode.fromId(it.id)) }
        TxTailTiming.entries.forEach { assertEquals(it, TxTailTiming.fromId(it.id)) }
        ClassicTailTone.entries.forEach { assertEquals(it, ClassicTailTone.fromId(it.id)) }
        assertEquals(TxTailMode.MDC1200, TxTailMode.fromId(null))
        assertEquals(TxTailMode.MDC1200, TxTailMode.fromId("bogus"))
        assertEquals(TxTailTiming.POST_ID, TxTailTiming.fromId(null))
        assertEquals(ClassicTailTone.QUINDAR, ClassicTailTone.fromId(null))
        assertEquals("本地短音频", TxTailMode.LOCAL_FILE.label)
        assertEquals("前导+尾音", TxTailTiming.BOTH.label)
    }
}
