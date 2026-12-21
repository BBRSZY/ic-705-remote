package com.ic705.protocol.scope

import com.ic705.protocol.scope.SpectrumSentinelEngine.Action
import com.ic705.protocol.scope.SpectrumSentinelEngine.RecorderEvent
import kotlin.math.PI
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 阶段 1 线 A：频谱自动寻峰（[SpectrumPeakDetector]）与静默抓台哨兵（[SpectrumSentinelEngine]）单测。
 *
 * 合成扫频约定：
 *  - 475 点，幅值 0..160；
 *  - 底噪 `noise` 格，叠加确定性的伪随机抖动（±2 格，不含扫描线边缘）；
 *  - 每个信号是 [halfWidth] 个点的升余弦小丘，峰高 `noise + height`；
 *  - 扫描线最左/最右两个边缘点总是最低（真实设备上典型的“边缘抬升”现象导致的噪声地平线）。
 */
class SpectrumPeakAndSentinelTest {

    private val n = ScopeSweep.IC705_POINTS

    // ------------------------------------------------------------------ 工具

    /** 频率 → 点下标（与 [ScopeSweep.indexAt] 同构，但用 Double 便于取整）。 */
    private fun indexOf(hz: Long, low: Long, high: Long): Double =
        (hz - low).toDouble() / (high - low).toDouble() * (n - 1)

    /**
     * 合成一帧扫频。
     *
     * @param peaks 三元组 (中心频率 Hz, 半宽点, 峰高格)
     */
    private fun wave(
        low: Long,
        high: Long,
        noise: Int = 20,
        peaks: List<Triple<Long, Int, Int>> = emptyList(),
        ripple: Boolean = true,
        seed: Int = 7,
        edgeDrop: Int = 2,
        overrides: Map<Int, Int> = emptyMap()
    ): ByteArray {
        val out = IntArray(n) { noise }
        for (i in 0 until n) {
            if (ripple && i > 0 && i < n - 1) {
                // 确定性抖动（-1/0/+1），不依赖 java.util.Random，测试可复现
                out[i] += ((i * 37 + seed * 101) % 3) - 1
            }
            if (i == 0 || i == n - 1) out[i] = (noise - edgeDrop).coerceAtLeast(0)
        }
        for ((hz, halfWidth, height) in peaks) {
            val c = indexOf(hz, low, high)
            val from = (c - halfWidth - 1).toInt().coerceAtLeast(0)
            val to = (c + halfWidth + 1).toInt().coerceAtMost(n - 1)
            for (i in from..to) {
                val d = (i - c) / halfWidth
                if (d < -1.0 || d > 1.0) continue
                val shape = 0.5 * (1.0 + cos(PI * d))
                // 取包络最大值（小丘边缘可能与底噪抖动重叠，不能用“叠加”造出台阶）
                out[i] = maxOf(out[i], noise + (height * shape).toInt())
            }
        }
        for ((i, v) in overrides) out[i] = v
        return ByteArray(n) { out[it].toByte() }
    }

    private fun sweep(low: Long, high: Long, amplitudes: ByteArray) =
        ScopeSweep(
            mode = if (low == (low + high) / 2 - (high - low) / 2) ScopeMode.CENTER else ScopeMode.FIXED,
            centerHz = (low + high) / 2,
            lowHz = low,
            highHz = high,
            outOfRange = false,
            amplitudes = amplitudes
        )

    /** 14 MHz 附近 ±50 kHz 的 Fixed 视图。 */
    private val low = 13_950_000L
    private val high = 14_050_000L

    private fun hzAt(index: Int): Long = low + (high - low) * index / (n - 1)

    // ================================================================== 自动寻峰

    @Test
    fun `strong signal 130 to 160 is detected unsigned`() {
        val detector = SpectrumPeakDetector()
        for (level in 130..160) {
            val c = hzAt(300)
            val amps = wave(low, high, noise = 20, peaks = listOf(Triple(c, 10, level - 20)))
            val highest = detector.selectHighestPeak(sweep(low, high, amps))
            assertNotNull(highest, "level=$level 必须被检出（无符号解包）")
                    // 平滑会把 4 点小丘的峰顶压低两三格，容差取 4
                    assertTrue(highest.amplitude >= level - 4, "level=$level 实际 amp=${highest.amplitude}")
            assertTrue(highest.amplitude <= 160)
            assertTrue(highest.rawAmplitude >= level - 2, "raw=${highest.rawAmplitude}")
            val err = kotlin.math.abs(highest.frequencyHz - c)
            assertTrue(err <= 2_000L, "level=$level 插值误差 $err Hz 过大")
        }
    }

    @Test
    fun `signed cast regression - bytes above 127 are never negative`() {
        // 若误用有符号 toInt()，160 / 150 / 130 会变成 -96 / -106 / -126，与 0 混在一起。
        val amps = ByteArray(n) { 0 }
        amps[200] = 130.toByte()
        amps[201] = 150.toByte()
        amps[202] = 160.toByte()
        amps[203] = 140.toByte()
        assertEquals(160, SpectrumPeakDetector.unpack(amps, 202))
        assertEquals(130, SpectrumPeakDetector.unpack(amps, 200))

        val detector = SpectrumPeakDetector(persistenceWindow = 1)
        val peaks = detector.detect(low, high, false, amps)
        assertTrue(peaks.isNotEmpty)
        val h = peaks.highest()
        assertNotNull(h)
        assertEquals(160, h.rawAmplitude)
        // 2 点近邻的 1:2:1 平滑本来就会把峰顶压到 ~152；关键是它必须远高于噪声底，
        // 而不是被有符号转换吃成“负信号”。
        assertTrue(h.amplitude >= 140, "平滑后仍应远高于噪声底：${h.amplitude}")
        assertEquals(0, detector.noiseFloor, "中位数底噪应为 0（大部分点）")

        // 原始幅值（未平滑）必须原样读出，129..160 一个都不能错位
        val zeroFloor = SpectrumPeakDetector(persistenceWindow = 1)
        for (level in intArrayOf(129, 130, 140, 150, 160)) {
            val pulse = ByteArray(n) { 0 }
            pulse[200] = (level - 1).toByte()
            pulse[201] = (level - 4).toByte()
            pulse[202] = level.toByte()
            pulse[203] = (level - 6).toByte()
            val top = zeroFloor.selectHighestPeak(low, high, false, pulse)
            assertNotNull(top, "level=$level")
            assertEquals(level, top.rawAmplitude, "原始幅值必须原样等于 $level")
        }
    }

    @Test
    fun `parabolic interpolation lands between points`() {
        // 手工构造三点：50, 60, 40 → 右边更低，抛物线顶点偏向右侧（i+δ，δ>0）
        val amps = ByteArray(n) { 10 }
        amps[230] = 50
        amps[231] = 60
        amps[232] = 40
        val detector = SpectrumPeakDetector(smoothing = 0, persistenceWindow = 1)
        val h = detector.selectHighestPeak(low, high, false, amps)
        assertNotNull(h)
        assertEquals(231, h.index)
        // x = i + 0.5*(y_- - y_+)/(y_- - 2y0 + y_+) = 231 + 0.5*(50-40)/(50-120+40) = 231 - 1/6
        assertEquals(230.8333, h.subIndex, 0.01, "顶点应在 231 左侧约 0.17 点：${h.subIndex}")
        // 对称的 40,60,40 顶点应精确落在 0.5 或整数点附近
        val sym = ByteArray(n) { 10 }
        sym[100] = 40
        sym[101] = 60
        sym[102] = 40
        val h2 = detector.selectHighestPeak(low, high, false, sym)
        assertNotNull(h2)
        assertEquals(101.0, h2.subIndex, 1e-9)

        // 镜像：40,60,50 → 必须落在 301 右侧（符号不能写反）
        val mirrored = ByteArray(n) { 10 }
        mirrored[300] = 40
        mirrored[301] = 60
        mirrored[302] = 50
        // 与上面 50,60,40 恰好互为镜像
        val h3 = detector.selectHighestPeak(low, high, false, mirrored)
        assertNotNull(h3)
        assertEquals(301.1667, h3.subIndex, 0.01, "顶点应在 301 右侧约 0.17 点：${h3.subIndex}")
    }

    @Test
    fun `stepAlign snaps frequency to grid`() {
        // 峰值刻意落在 14_012_000（不是 5 kHz 栅格点），又宽又平，平滑不会把它拉回栅格
        val c = 14_012_000L
        val amps = wave(low, high, peaks = listOf(Triple(c, 6, 50)))
        val detector = SpectrumPeakDetector(stepAlignHz = 5_000L, persistenceWindow = 1)
        val h = detector.selectHighestPeak(sweep(low, high, amps))
        assertNotNull(h)
        assertEquals(0L, h.frequencyHz % 5_000L, "频率 ${h.frequencyHz} 未对齐 5 kHz")
        assertEquals(14_010_000L, h.frequencyHz, "14_012_000 应就近对齐到 14_010_000")
    }

    @Test
    fun `axis is clamped and center mode expands symmetrically`() {
        val detector = SpectrumPeakDetector(persistenceWindow = 1)
        val amps = wave(13_950_000, 14_050_000, peaks = listOf(Triple(14_000_000, 3, 60)))

        // Center：start=14_000_000 是中心，end=50_000 是半跨度
        val v = detector.detect(SpectrumPeakDetector.MODE_WIRE_CENTER, 14_000_000, 50_000, false, amps)
        assertEquals(13_950_000L, detector.lastLowHz)
        assertEquals(14_050_000L, detector.lastHighHz)
        val h = v.highest()
        assertNotNull(h)
        assertTrue(kotlin.math.abs(h.frequencyHz - 14_000_000) <= 2_000L)

        // Fixed / SCROLL-C / SCROLL-F：start/end 即左右边缘
        for (mode in intArrayOf(0x01, 0x02, 0x03)) {
            detector.detect(mode, 13_950_000, 14_050_000, false, amps)
            assertEquals(13_950_000L, detector.lastLowHz, "mode=$mode")
            assertEquals(14_050_000L, detector.lastHighHz, "mode=$mode")
        }

        // 未知 mode：不猜测
        val none = detector.detect(0x07, 13_950_000, 14_050_000, false, amps)
        assertTrue(none.isEmpty)

        // 下限会被钳到 30 kHz，永不出现负频率
        val edges = detector.frequencyEdges(SpectrumPeakDetector.MODE_WIRE_CENTER, 100_000, 500_000)
        assertNotNull(edges)
        assertEquals(SpectrumPeakDetector.MIN_FREQ_HZ, edges.first)
        assertEquals(600_000L, edges.second)
        detector.detect(SpectrumPeakDetector.MODE_WIRE_CENTER, 100_000, 500_000, false, amps)
        assertEquals(SpectrumPeakDetector.MIN_FREQ_HZ, detector.lastLowHz)
        val v2 = detector.lastPeaks()
        for (i in 0 until v2.size) {
            assertTrue(v2[i].frequencyHz >= SpectrumPeakDetector.MIN_FREQ_HZ)
        }
        // 上限钳位
        detector.detect(0x01, 100_000_000L, 900_000_000L, false, amps)
        assertEquals(SpectrumPeakDetector.MAX_FREQ_HZ, detector.lastHighHz)
    }

    @Test
    fun `out of range and wrong point count are skipped without clearing state`() {
        val detector = SpectrumPeakDetector(persistenceWindow = 1)
        val c = hzAt(180)
        val good = wave(low, high, peaks = listOf(Triple(c, 3, 70)))
        val first = detector.detect(low, high, false, good)
        assertTrue(first.isNotEmpty, "有效帧应有峰")
        val count = first.size
        val floor = detector.noiseFloor

        val oor = detector.detect(low, high, true, good)
        assertTrue(oor.isEmpty)
        val short = detector.detect(low, high, false, ByteArray(100))
        assertTrue(short.isEmpty)
        val rawShort = detector.detect(0x00, 14_000_000, 50_000, false, ByteArray(100))
        assertTrue(rawShort.isEmpty)

        // 状态未被清空
        assertEquals(count, detector.peakCount(), "未清空已有峰状态")
        assertEquals(floor, detector.noiseFloor)
        assertEquals(13_950_000L, detector.lastLowHz)
        assertSame(first, detector.lastPeaks())
        val again = detector.detect(low, high, false, good)
        assertEquals(count, again.size)
    }

    @Test
    fun `findPeaks returns descending top n and next peak navigation`() {
        val a = hzAt(120)
        val b = hzAt(300)
        val d = hzAt(420)
        val amps = wave(
            low, high, noise = 15,
            peaks = listOf(Triple(a, 3, 40), Triple(b, 3, 90), Triple(d, 3, 50))
        )
        val detector = SpectrumPeakDetector(persistenceWindow = 3)
        val top = detector.findPeaks(sweep(low, high, amps), maxPeaks = 3)
        assertTrue(top.size >= 3, "应找到 3 个台，实际 ${top.toList()}")
        for (i in 1 until top.size) {
            assertTrue(top[i - 1].amplitude >= top[i].amplitude, "Top-N 必须幅值降序")
        }
        assertTrue(kotlin.math.abs(top[0].frequencyHz - b) <= 3_000L, "最高峰应在 b：${top[0]}")
        assertEquals(2, detector.findPeaks(sweep(low, high, amps), maxPeaks = 2).size)

        // nextPeak / peakLeft / peakRight
        val all = detector.detect(sweep(low, high, amps))
        val mid = (a + b) / 2
        val right = detector.nextPeak(all, mid, SpectrumPeakDetector.DIRECTION_UP)
        assertNotNull(right)
        assertTrue(kotlin.math.abs(right.frequencyHz - b) <= 3_000L)
        val left = detector.nextPeak(all, mid, SpectrumPeakDetector.DIRECTION_DOWN)
        assertNotNull(left)
        assertTrue(kotlin.math.abs(left.frequencyHz - a) <= 3_000L)
        assertNull(detector.nextPeak(all, hzAt(470), SpectrumPeakDetector.DIRECTION_UP))
        assertTrue(all.size >= 3)

        val pl = detector.peakLeft(sweep(low, high, amps), b)
        assertNotNull(pl)
        assertTrue(pl.frequencyHz <= b + 3_000L)
        val pr = detector.peakRight(sweep(low, high, amps), b)
        assertNotNull(pr)
        // 恰好落在某个峰上时（inclusive）返回该峰本身
        assertTrue(kotlin.math.abs(pr.frequencyHz - b) <= 3_000L)
        val prStrict = detector.peakRight(sweep(low, high, amps), b, inclusive = false)
        assertNotNull(prStrict)
        assertTrue(kotlin.math.abs(prStrict.frequencyHz - d) <= 3_000L)

        // 排除半径：跳过当前 VFO 附近的峰
        val skip = detector.nextPeak(all, a, SpectrumPeakDetector.DIRECTION_UP, excludeRadiusHz = 5_000L)
        assertNotNull(skip)
        assertTrue(kotlin.math.abs(skip.frequencyHz - b) <= 3_000L)
    }

    @Test
    fun `min separation merges split wide signal`() {
        fun peaksWith(sepHz: Long) = SpectrumPeakDetector(minSeparationHz = sepHz, persistenceWindow = 1)

        // 近邻（约 6.2 kHz）：15 kHz 合并距离 → 一个峰
        val near = wave(low, high, noise = 15, ripple = false,
            peaks = listOf(Triple(hzAt(200), 1, 40), Triple(hzAt(230), 1, 40)))
        val merged = peaksWith(15_000L).detect(low, high, false, near)
        assertEquals(1, merged.size, "近邻峰应合并，实际 $merged")

        // 同一波形放开到 1 kHz → 两个峰
        val split = peaksWith(1_000L).detect(low, high, false, near)
        assertEquals(2, split.size, "放开合并距离后应保持两个，实际 $split")

        // 宽带台分裂出来的两个“凸起”（约 50 kHz）：80 kHz 合并距离 → 一个峰
        val c1 = hzAt(150)
        val c2 = hzAt(350)
        val wide = wave(low, high, noise = 15, ripple = false, peaks = listOf(Triple(c1, 3, 60), Triple(c2, 3, 60)))
        assertEquals(2, peaksWith(1_000L).detect(low, high, false, wide).size)
        val mergedWide = peaksWith(80_000L).detect(low, high, false, wide)
        assertEquals(1, mergedWide.size, "宽带分裂峰应按 minSeparationHz 合并，实际 $mergedWide")
    }

    @Test
    fun `noise only sweep yields no peaks`() {
        val detector = SpectrumPeakDetector(persistenceWindow = 4)
        for (seed in 0..9) {
            val amps = wave(low, high, noise = 24, ripple = true, seed = seed)
            val v = detector.detect(low, high, false, amps)
            assertTrue(v.isEmpty, "纯噪声不应出峰（seed=$seed）实际 $v")
            assertTrue(detector.noiseFloor in 20..28)
            assertTrue(detector.noiseP25 <= detector.noiseFloor)
        }
    }

    @Test
    fun `single point spike is rejected but sustained signal is accepted`() {
        val detector = SpectrumPeakDetector(persistenceWindow = 4, thresholdDelta = 8)

        // 单点毛刺：底噪 20 上孤立单点 30（底噪+10，低于突起闸门 32）→ 拒绝
        val spike = wave(low, high, noise = 20, ripple = false)
        spike[148] = 16
        spike[149] = 16
        spike[150] = 30
        spike[151] = 16
        spike[152] = 16
        assertTrue(spike[149] < 20 && spike[151] < 20, "尖刺两侧应回到 20 以下：${spike[148]},${spike[149]},${spike[150]},${spike[151]},${spike[152]}")
        val spikePeaks = detector.detect(low, high, false, spike)
        assertEquals(32, SpectrumPeakDetector.SPIKE_MIN_PROMINENCE, "编译产物里的突起闸门应为 32")
        assertEquals(28, detector.noiseFloor + detector.thresholdDelta, "门限应为 20+8=28")
        assertTrue(spikePeaks.isEmpty, "底噪中的单根尖刺不应出峰 -> $spikePeaks floor=${detector.noiseFloor}")
        assertEquals(1, detector.rejectedSpikes, "应恰有 1 个候选段被突起闸门拒绝 -> $spikePeaks")

        // 带噪声抖动的典型毛刺：同样只比底噪高十几格
        val noisySpike = wave(low, high, noise = 20, ripple = true)
        noisySpike[150] = 32
        val noisySpikePeaks = detector.detect(low, high, false, noisySpike)
        assertTrue(noisySpikePeaks.isEmpty, "带抖动的单点毛刺不应出峰：$noisySpikePeaks")

        // 单点方波“台阶”（底噪 20 → 40 → 20）：平滑后被增宽到 3 点，但突起只有 20 格 → 拒绝
        val square = wave(low, high, noise = 20, ripple = false)
        square[349] = 16
        square[351] = 16
        square[350] = 40
        assertTrue(detector.detect(low, high, false, square).isEmpty, "方波单点毛刺不应出峰")

        // 边界：刚好越过闸门的窄信号（底噪+36 > 32）必须保留，闸门不能一刀切
        val nearGate = wave(low, high, noise = 20, ripple = false)
        nearGate[419] = 16
        nearGate[420] = (20 + 36).toByte()
        nearGate[421] = 16
        val nearGatePeaks = detector.detect(low, high, false, nearGate)
        assertTrue(nearGatePeaks.isNotEmpty, "高出底噪 36 格的窄信号不应被吞掉：$nearGatePeaks")

        // 闸门可配置：把它调低到 10 格时，同一个单点毛刺就应被接受（说明闸门而不是别的逻辑在起作用）
        val lenient = SpectrumPeakDetector(persistenceWindow = 4, thresholdDelta = 8, minPeakDelta = 10)
        assertFalse(lenient.detect(low, high, false, spike).isEmpty, "调低 minPeakDelta 后同一毛刺应被接受")

        // 真实窄带台：孤立、3 点、明显高出底噪（120）→ 不能为了防毛刺而吞掉
        val realNarrow = wave(low, high, noise = 20, ripple = false)
        realNarrow[348] = 16
        realNarrow[352] = 16
        realNarrow[349] = 120.toByte()
        realNarrow[350] = 120.toByte()
        realNarrow[351] = 120.toByte()
        val narrowPeaks = detector.detect(low, high, false, realNarrow)
        assertTrue(narrowPeaks.isNotEmpty, "真实窄带台不应被毛刺闸门吞掉：$narrowPeaks")
        assertEquals(120, narrowPeaks[0].rawAmplitude)

        // 持续 3 点宽的信号应被接受
        val wide = wave(low, high, noise = 20, ripple = false, peaks = listOf(Triple(hzAt(250), 3, 60)))
        assertFalse(detector.detect(low, high, false, wide).isEmpty, "持续信号应出峰")
    }

    @Test
    fun `steady state detection does not allocate peak objects`() {
        val detector = SpectrumPeakDetector(persistenceWindow = 2)
        val amps = wave(low, high, peaks = listOf(Triple(hzAt(250), 4, 60), Triple(hzAt(400), 3, 30)))
        detector.detect(low, high, false, amps)
        val first = detector.detect(low, high, false, amps)
        assertTrue(first.isNotEmpty)
        val firstObjects = (0 until first.size).map { first[it] }
        repeat(50) {
            detector.detect(low, high, false, amps)
        }
        val later = detector.detect(low, high, false, amps)
        assertEquals(first.size, later.size)
        for (i in 0 until later.size) {
            assertSame(firstObjects[i], later[i], "稳态下应复用 Peak 对象（零高频分配）")
            assertEquals(firstObjects[i].frequencyHz, later[i].frequencyHz)
        }
    }

    // ================================================================== 哨兵

    private val now0 = 1_000_000L

    private fun sentinel(
        exclude: Long = 5_000L,
        cooldown: Long = 700L,
        hold: Long = 300L,
        hang: Long = 4_000L,
        maxSegment: Long = 180_000L,
        recCooldown: Long = 3_000L,
        autoJump: Boolean = true
    ) = SpectrumSentinelEngine(
        detector = SpectrumPeakDetector(thresholdDelta = 6, persistenceWindow = 3),
        excludeVfoRadiusHz = exclude,
        jumpCooldownMs = cooldown,
        jumpDebounceMs = 0L,
        autoJumpEnabled = autoJump,
        signalHoldMs = hold,
        recorderHangMs = hang,
        recorderMaxSegmentMs = maxSegment,
        recorderCooldownMs = recCooldown
    )

    /** 频率轴 ±50 kHz、中心 14 MHz 的 Fixed 扫频（getSubCommand 0x01 语义）。 */
    private val sLow = 13_950_000L
    private val sHigh = 14_050_000L
    private fun sHz(i: Int): Long = sLow + (sHigh - sLow) * i / (n - 1)

    @Test
    fun `transmission blocks detection`() {
        val engine = sentinel()
        val amps = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(350), 4, 80)))
        // 先喂一帧建立状态
        val rx = engine.onSweep(sweep(sLow, sHigh, amps), now0, isTransmitting = false, currentVfoHz = sHz(100))
        assertTrue(rx.shouldJump || rx.isSilent.not())

        val tx = engine.onSweep(sweep(sLow, sHigh, amps), now0 + 100, isTransmitting = true, currentVfoHz = sHz(100))
        assertNull(tx.action)
        assertFalse(tx.shouldJump)
        assertNull(tx.recorderEvent)
        assertEquals(0, tx.peakCount)

        // TX 中的帧不推进录音状态
        assertFalse(engine.isRecording)
    }

    @Test
    fun `exclude radius prevents jumping onto nearby peak and cooldown suppresses repeat`() {
        val engine = sentinel(exclude = 5_000L, cooldown = 700L)
        val target = sHz(300)
        // 当前 VFO 恰在目标上 → 目标在排除半径内，不应建议跳台
        val amps = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(target, 4, 80)))
        val onTarget = engine.onSweep(sweep(sLow, sHigh, amps), now0, false, currentVfoHz = target)
        assertFalse(onTarget.shouldJump, "当前 VFO 附近的峰必须被排除：$onTarget")

        // VFO 在远处 → 建议跳到目标
        val far = engine.onSweep(sweep(sLow, sHigh, amps), now0 + 200, false, currentVfoHz = sHz(30))
        assertTrue(far.shouldJump, "应建议跳台：$far")
        assertEquals(target, far.targetHz)

        // 回告已跳台 → 冷却期内不再建议
        engine.onAutoJumped(now0 + 200)
        val duringCooldown = engine.onSweep(sweep(sLow, sHigh, amps), now0 + 400, false, currentVfoHz = sHz(30))
        assertFalse(duringCooldown.shouldJump, "冷却期内不应跳台：$duringCooldown")
        assertTrue(engine.inJumpCooldown(now0 + 400))

        // 冷却期满 → 可再次建议
        val afterCooldown = engine.onSweep(sweep(sLow, sHigh, amps), now0 + 950, false, currentVfoHz = sHz(30))
        assertTrue(afterCooldown.shouldJump, "冷却期满后应恢复跳台：$afterCooldown")
    }

    @Test
    fun `recorder hang stops after 4 seconds of silence`() {
        val engine = sentinel(hold = 300L, hang = 4_000L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(350), 4, 80)))
        val silentWave = wave(sLow, sHigh, noise = 20)

        // 持续信号 300ms 后开录
        assertNull(engine.onSweep(sweep(sLow, sHigh, signalWave), now0, false).recorderEvent)
        assertNull(engine.onSweep(sweep(sLow, sHigh, signalWave), now0 + 150, false).recorderEvent)
        assertEquals(RecorderEvent.START, engine.onSweep(sweep(sLow, sHigh, signalWave), now0 + 320, false).recorderEvent)
        assertTrue(engine.isRecording)

        // 静默：静噪关闭延时 4s（从最后一次有信号 now0+320 起算）内不停
        val silenceStart = now0 + 400
        var last: RecorderEvent? = null
        for (t in longArrayOf(500, 1_500, 2_500, 3_500)) {
            last = engine.onSweep(sweep(sLow, sHigh, silentWave), silenceStart + t, false).recorderEvent
        }
        assertNull(last, "静默未满 4s 不应停录（before=${now0 + 3_900}）")
        assertTrue(engine.isRecording)

        // 220ms（< 4s）仍在录，400ms（= 4.0s）应停录
        val early = engine.onSweep(sweep(sLow, sHigh, silentWave), now0 + 4_200, false).recorderEvent
        assertNull(early, "静默 3.88s 不应停录")
        val stop = engine.onSweep(sweep(sLow, sHigh, silentWave), now0 + 4_400, false).recorderEvent
        assertEquals(RecorderEvent.STOP_SILENT, stop)
        assertFalse(engine.isRecording)
        assertEquals(RecorderEvent.STOP_SILENT, engine.lastStopReason())
        assertEquals(1L, engine.recordingSessions)
        assertTrue(engine.recordedTotalMs >= 4_000L)
    }

    @Test
    fun `recorder segment cap forces stop at 180 seconds`() {
        val engine = sentinel(hold = 0L, hang = 10_000L, maxSegment = 180_000L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(200), 4, 70)))
        var t = now0
        var startAt = -1L
        var stopAt = -1L
        // 1 Hz 周期地喂信号，模拟连续扫频
        while (t < now0 + 200_000L) {
            val ev = engine.onSweep(sweep(sLow, sHigh, signalWave), t, false).recorderEvent
            if (ev == RecorderEvent.START) startAt = t else if (ev == RecorderEvent.STOP_MAX_SEGMENT) {
                stopAt = t
                break
            }
            t += 50
        }
        assertTrue(startAt >= now0)
        assertTrue(stopAt - startAt >= 180_000L, "单段应在 180s 处被截断（start=$startAt stop=$stopAt）")
        assertFalse(engine.isRecording)
        assertEquals(RecorderEvent.STOP_MAX_SEGMENT, engine.lastStopReason())
    }

    @Test
    fun `recorder cooldown prevents retrigger`() {
        val engine = sentinel(hold = 0L, hang = 100L, maxSegment = 10_000L, recCooldown = 3_000L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(200), 4, 70)))
        val silentWave = wave(sLow, sHigh, noise = 20)

        assertEquals(RecorderEvent.START, engine.onSweep(sweep(sLow, sHigh, signalWave), now0, false).recorderEvent)
        assertEquals(RecorderEvent.STOP_SILENT, engine.onSweep(sweep(sLow, sHigh, silentWave), now0 + 200, false).recorderEvent)

        // 冷却期内信号回来：不重启
        val inCooldown = engine.onSweep(sweep(sLow, sHigh, signalWave), now0 + 1_000, false)
        assertNull(inCooldown.recorderEvent, "冷却期内不应重启：$inCooldown")
        assertFalse(engine.isRecording)

        // 冷却期满：重启
        val afterCooldown = engine.onSweep(sweep(sLow, sHigh, signalWave), now0 + 3_300, false)
        assertEquals(RecorderEvent.START, afterCooldown.recorderEvent)
        assertEquals(2L, engine.recordingSessions)

        // 手动停录
        assertEquals(RecorderEvent.STOP_MANUAL, engine.releaseManualPtt(now0 + 3_500))
        assertFalse(engine.isRecording)
        assertNull(engine.releaseManualPtt(now0 + 3_600))
    }

    @Test
    fun `recorder can be disabled and reset clears it`() {
        val engine = sentinel(hold = 0L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(200), 4, 70)))
        assertEquals(RecorderEvent.START, engine.onSweep(sweep(sLow, sHigh, signalWave), now0, false).recorderEvent)
        assertEquals(RecorderEvent.STOP_MANUAL, engine.setRecorderEnabled(false, now0 + 10))
        assertNull(engine.onSweep(sweep(sLow, sHigh, signalWave), now0 + 20, false).recorderEvent)
        assertFalse(engine.isRecording)

        engine.reset()
        // reset 清运行时状态，不清累计统计（供“本次会话录音总览”使用）
        assertNull(engine.lastStopReason())
        assertFalse(engine.isRecording)
        assertEquals(1L, engine.recordingSessions)
        assertTrue(engine.recordedTotalMs > 0L)
    }

    @Test
    fun `sentinel raw entry uses center mode expansion and skips out of range`() {
        val engine = sentinel(exclude = 2_000L)
        val amps = wave(13_950_000, 14_050_000, noise = 20, peaks = listOf(Triple(14_000_000, 4, 80)))

        // Center 入口：start=14_000_000, end=50_000
        // 目标在扫描线右边缘（14.05 MHz）附近：当前 VFO 离它远，排除半径不生效
        val v = engine.onSweep(0x00, 14_000_000, 50_000, false, amps, now0, false, currentVfoHz = 13_951_000)
        assertTrue(v.shouldJump, "Center 入口应建议跳台：$v")
        val target = v.targetHz
        assertNotNull(target)
        assertTrue(kotlin.math.abs(target - 14_000_000) <= 2_500L, "target=$target")

        // 预热只推进有效扫频序列
        val warm = sentinel()
        warm.warmupSweeps = 2
        warm.onSweep(0x00, 14_000_000, 50_000, true, ByteArray(0), now0, false, currentVfoHz = 13_951_000)
        assertTrue(warm.inWarmup())

        // 出界帧：不跳台、不清状态
        engine.onAutoJumped(now0 + 100)
        // 冷却窗口 [now0+100, now0+800)：取中间的 now0+500
        val oor = engine.onSweep(0x00, 14_000_000, 50_000, true, ByteArray(0), now0 + 500, false, currentVfoHz = 13_953_000)
        assertFalse(oor.shouldJump)
        assertEquals(Action.HOLD, oor.action)
        assertNull(oor.targetHz)
        // 冷却仍在计时（出界帧不算新扫频）
        assertTrue(engine.inJumpCooldown(now0 + 500))
        // 冷却到期后，出界帧依然不会跳台（出界帧无波形）
        val afterCooldown = engine.onSweep(0x00, 14_000_000, 50_000, true, ByteArray(0), now0 + 1_500, false, currentVfoHz = 13_951_000)
        assertFalse(afterCooldown.shouldJump)
        assertEquals(Action.HOLD, afterCooldown.action)
        assertFalse(engine.inJumpCooldown(now0 + 1_500))
    }

    @Test
    fun `sentinel plain noise sweep is silent and no jump`() {
        val engine = sentinel()
        val noise = wave(sLow, sHigh, noise = 22, ripple = true, seed = 3)
        var t = now0
        repeat(6) {
            val v = engine.onSweep(sweep(sLow, sHigh, noise), t, false, currentVfoHz = sHz(240))
            assertTrue(v.isSilent, "纯噪声应静默：$v")
            assertFalse(v.shouldJump)
            t += 120
        }
    }

    @Test
    fun `warmup collects baseline without jumping and slow baseline protects edge`() {
        // 默认无预热：第一帧即可跳台
        val engine = sentinel()
        val amps = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(380), 4, 80)))
        assertTrue(engine.onSweep(sweep(sLow, sHigh, amps), now0, false, currentVfoHz = sHz(100)).shouldJump)

        // 开启预热：前 2 帧只采底噪；VFO 固定在 13_953_000（离 14 MHz 台 47 kHz，排除半径不生效）
        // 注意最后一帧也是预热内的帧：到第 warmupSweeps+1 帧起才允许跳台
        val warm = sentinel()
        warm.warmupSweeps = 2
        assertTrue(warm.inWarmup())
        assertFalse(warm.onSweep(sweep(sLow, sHigh, amps), now0, false, currentVfoHz = 13_953_000).shouldJump)

        // inWarmup() 描述的是“下一帧是否仍要预热”：处理 1 帧后、第 2 帧开始前仍为 true
        assertTrue(warm.inWarmup(), "第 2 帧尚未处理，仍处于预热")
        assertFalse(warm.onSweep(sweep(sLow, sHigh, amps), now0 + 120, false, currentVfoHz = 13_953_000).shouldJump)
        assertFalse(warm.inWarmup(), "两帧预热已完成，下一帧应恢复跳台")
        val afterWarmup = warm.onSweep(sweep(sLow, sHigh, amps), now0 + 240, false, currentVfoHz = 13_953_000)
        assertFalse(warm.inWarmup(), "第 3 帧预热应结束")
        assertTrue(afterWarmup.shouldJump, "预热结束后应跳台：$afterWarmup")

        // 边缘保护：正常波形基线 ≈ 内部最低点（18 左右）
        val normal = wave(sLow, sHigh, noise = 20, ripple = false)
        val e = sentinel()
        e.onSweep(sweep(sLow, sHigh, normal), now0, false)
        val baseline = e.edgeBaseline()
        assertTrue(baseline <= 20.0, "正常扫描线基线应接近底噪，实际 $baseline")

        // 内部整体抬高：两端 40、中间 20 → 基线随帧缓慢升高
        val raised = wave(sLow, sHigh, noise = 20, ripple = false, edgeDrop = -20)
        var t = now0
        repeat(40) {
            e.onSweep(sweep(sLow, sHigh, raised), t, false)
            t += 100
        }
        assertTrue(e.edgeBaseline() >= 35.0, "抬高扫描线的基线应缓慢跟到 40 附近，实际 ${e.edgeBaseline()}")
    }

    @Test
    fun `monotonic clock never rewinds the hang timer`() {
        val engine = sentinel(hold = 0L, hang = 4_000L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(300), 4, 70)))
        val silentWave = wave(sLow, sHigh, noise = 20)
        assertEquals(RecorderEvent.START, engine.onSweep(sweep(sLow, sHigh, signalWave), now0, false).recorderEvent)
        // 时间戳倒流（例如系统时钟回拨）：被折算为“未前进”，不得触发停录
        assertNull(engine.onSweep(sweep(sLow, sHigh, silentWave), now0 - 50_000, false).recorderEvent)
        assertEquals(now0, engine.lastProcessedMs)
        // 正常推进 4s 之后才停
        var ev: RecorderEvent? = null
        var t = now0 + 500
        while (t <= now0 + 4_000) {
            ev = engine.onSweep(sweep(sLow, sHigh, silentWave), t, false).recorderEvent
            t += 500
        }
        assertEquals(RecorderEvent.STOP_SILENT, ev)
    }

    @Test
    fun `last segment length is bounded after stop`() {
        val engine = sentinel(hold = 0L, hang = 1_000L, recCooldown = 0L)
        val signalWave = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(300), 4, 70)))
        val silentWave = wave(sLow, sHigh, noise = 20)
        assertEquals(RecorderEvent.START, engine.onSweep(sweep(sLow, sHigh, signalWave), now0, false).recorderEvent)
        assertEquals(0L, engine.currentSegmentMs(now0))
        assertEquals(500L, engine.currentSegmentMs(now0 + 500))
        assertEquals(RecorderEvent.STOP_SILENT, engine.onSweep(sweep(sLow, sHigh, silentWave), now0 + 1_200, false).recorderEvent)
        assertEquals(1_200L, engine.recordedTotalMs)
        assertEquals(0L, engine.currentSegmentMs(now0 + 2_000))
    }

    @Test
    fun `default autoJump is disabled and squelchHolding blocks jump`() {
        val defaultEngine = SpectrumSentinelEngine()
        assertFalse(defaultEngine.autoJumpEnabled)
        assertEquals(35, defaultEngine.detector.thresholdDelta)
        assertEquals(450L, defaultEngine.jumpCooldownMs)

        val amps = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(350), 4, 120)))
        val vDefault = defaultEngine.onSweep(sweep(sLow, sHigh, amps), now0, isTransmitting = false, currentVfoHz = sHz(50))
        assertFalse(vDefault.isSilent, "超过阈值 +35 的强台应被标峰")
        assertFalse(vDefault.shouldJump, "默认关闭自动跳频时仅标峰提示，不触发跳频")

        val holdingEngine = sentinel(autoJump = true)
        holdingEngine.squelchHolding = true
        val vHolding = holdingEngine.onSweep(sweep(sLow, sHigh, amps), now0, isTransmitting = false, currentVfoHz = sHz(50))
        assertFalse(vHolding.shouldJump, "静噪打开驻留时必须锁定收听，不得继续跳频")
    }

    @Test
    fun `high frequency continuous over-threshold sweeps trigger at most once within cooldown`() {
        // 默认 450ms 冷却：短时间 420ms 内连续 21 帧超阈值（每帧 20ms），最多只允许触发 1 次跳频事件
        val engine = SpectrumSentinelEngine(
            detector = SpectrumPeakDetector(thresholdDelta = SpectrumPeakDetector.DEFAULT_THRESHOLD_DELTA, persistenceWindow = 3),
            excludeVfoRadiusHz = 5_000L,
            autoJumpEnabled = true
        )
        val amps = wave(sLow, sHigh, noise = 20, peaks = listOf(Triple(sHz(350), 4, 120)))
        var jumpCount = 0
        var t = now0
        repeat(21) {
            val verdict = engine.onSweep(sweep(sLow, sHigh, amps), t, isTransmitting = false, currentVfoHz = sHz(50))
            if (verdict.shouldJump) {
                jumpCount++
            }
            t += 20L
        }
        assertEquals(1, jumpCount, "冷却期内连续超阈值最多只触发 1 次跳频，严禁雪崩")
    }
}
