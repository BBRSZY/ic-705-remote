package com.ic705.protocol.scope

import com.ic705.protocol.civ.Mode
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * 自动寻峰：从一次 [ScopeSweep]（或 27 00 原始字段）里找出若干个“像信号”的频点。
 *
 * 设计要点（阶段 1 线 A）：
 *  - **无符号解包**：[ScopeSweep.amplitudes] 是 ByteArray，原始值域 0..160。所有读取一律
 *    `toInt() and 0xFF` 再 `coerceIn(0, 160)`——直接有符号 `.toInt()` 会把 128..160 的强台
 *    读成 -128..-96，导致强信号反而漏检（本项目最不能接受的错误）。
 *  - **双入口频率语义**（27 00，字典 3.41）：mode=0x00（Center）的 start/end 字段是
 *    “中心频率 / 半跨度”，必须展开成 `[start - end, start + end]`；0x01/0x02/0x03
 *    （Fixed / SCROLL-C / SCROLL-F）的 start/end 就是左右边缘。展开结果一律钳位到
 *    [MIN_FREQ_HZ, MAX_FREQ_HZ]，下游永不看到负频率。
 *  - **底噪**：整帧幅值中位数（P50）作 [noiseFloor]（宽带噪声/干扰下很稳），P25 作辅助统计量
 *    [noiseP25]，对外暴露便于 UI 显示。
 *  - **持续台判定**：单帧“某点高于中位数”几乎必然成立（475 点里最高点通常高出十几格）。
 *    因此要求候选点在原始波形的窗口 `[i - window, i]` 上持续高出噪声底 thresholdDelta；
 *    再要求每个峰在原始波形上的最大幅值 ≥ 底噪 + [minPeakDelta]（默认 32 格），
 *    只比噪声高十几格的毛刺因此被拒绝，真实台不受影响。
 *    平滑值只用于区段内选峰与抛物线插值，不参与门限判定。
 *  - **合并防分裂**：一个连续“高于门限”的区段算一个峰（取区段内最大值），再按
 *    minSeparationHz 做二次合并，宽带台不会分裂成两个相邻峰。
 *  - **亚点插值 + 栅格对齐**：三点抛物线求极值点（限制在 ±0.5 点内），再按 stepAlignHz 对齐。
 *  - **零高频分配**：临时数组全部在构造期预分配（`raw/smoothed/persistent/peakFreq...` 等私有
 *    字段）；每帧只原地刷新对象池里的 [Peak]，只有池容量不足时才扩容新建。
 *
 * 纯 JVM：不依赖 android.*，不读时钟，不加锁。单实例可被 UI 线程逐帧喂入。
 */
/**
 * 按工作模式自适应的频谱寻峰参数档位（纯 JVM，无 Android 依赖）。
 * - `FM` 维持既有对称宽带参数不变，确保单测与实测零回归；
 * - `USB`/`LSB` 收窄峰距、去平滑/膨胀并附带单边带载波偏移修正；
 * - `CW`/`CW_R` 极窄带；`AM` 对称中宽带。
 */
data class PeakModeProfile(
    val modeLabel: String,
    val bandwidthLabel: String,
    val minSeparationHz: Long,
    val excludeVfoRadiusHz: Long,
    val ignoreToleranceHz: Long,
    val smoothing: Int,
    val persistenceWindow: Int,
    val carrierOffsetHz: Long = 0L,
    val stepAlignHz: Long = SpectrumPeakDetector.FREQ_QUANTUM_HZ
) {
    /** 将频谱能量中心换算为适合该模式收听的 VFO 调谐频率（USB 下偏 / LSB 上偏）。 */
    fun alignTuneFrequency(peakCenterHz: Long, quantizeHz: Long = stepAlignHz): Long {
        val shifted = (peakCenterHz + carrierOffsetHz)
            .coerceIn(SpectrumPeakDetector.MIN_FREQ_HZ, SpectrumPeakDetector.MAX_FREQ_HZ)
        if (quantizeHz <= 0L) return shifted
        return ((shifted + quantizeHz / 2L) / quantizeHz) * quantizeHz
    }

    /** 寻峰设置页一行模式档位说明文案。 */
    fun summaryLabel(): String = buildString {
        append("当前模式：").append(modeLabel).append('（').append(bandwidthLabel).append('）')
        if (carrierOffsetHz != 0L) {
            val dir = if (carrierOffsetHz < 0L) "下偏" else "上偏"
            val khz = kotlin.math.abs(carrierOffsetHz) / 1_000.0
            append(String.format(java.util.Locale.US, " · 载波%s%.1fk", dir, khz))
        }
    }

    fun toDetectConfig(thresholdDelta: Int? = null): SpectrumPeakDetector.DetectConfig =
        SpectrumPeakDetector.DetectConfig(
            thresholdDelta = thresholdDelta,
            minSeparationHz = minSeparationHz,
            stepAlignHz = stepAlignHz,
            smoothing = smoothing,
            persistenceWindow = persistenceWindow
        )
}

class SpectrumPeakDetector(
    /** 相对门限：平滑后幅值 ≥ noiseFloor + thresholdDelta 才可能是峰（原始格，满格 160）。 */
    var thresholdDelta: Int = DEFAULT_THRESHOLD_DELTA,
    /** 防分裂合并距离；不同模式带宽差异极大，可按跨度换算后通过 [DetectConfig] 每帧覆盖。 */
    var minSeparationHz: Long = DEFAULT_MIN_SEPARATION_HZ,
    /** 可选栅格对齐（如 5 kHz / 12.5 kHz 频道步进）；null 或 ≤0 表示不对齐。 */
    var stepAlignHz: Long? = null,
    /** 三点平滑强度：0 不平滑；1 = 轻度平滑（默认，权重 1:2:1）。 */
    var smoothing: Int = DEFAULT_SMOOTHING,
    /** 持续判定窗口长度（点），默认 [DEFAULT_PERSISTENCE_WINDOW]。 */
    var persistenceWindow: Int = DEFAULT_PERSISTENCE_WINDOW,
    /**
     * 突起闸门：峰在原始波形上的最大幅值必须 ≥ 底噪 + minPeakDelta，否则视为噪声毛刺。
     * 它比 [thresholdDelta] 严格得多，用于把“比噪声高一点点”的单帧毛刺挡在门外；
     * 真实台（哪怕窄到只有 2 个点）通常高出一半量程以上，不会被误杀。
     */
    var minPeakDelta: Int = SPIKE_MIN_PROMINENCE
) {

    /**
     * 单个峰。[amplitude] 为平滑后幅值，[rawAmplitude] 为峰点原始幅值（0..160）。
     *
     * 字段对外只读（`val` 语义）；检测器内部复用对象池时经 [update] 原地刷新，
     * 因此**不要跨帧持有** [Peak]，需要保存请拷贝字段值。
     */
    class Peak(
        frequencyHz: Long,
        amplitude: Int,
        rawAmplitude: Int,
        /** 峰所在原始点下标。 */
        index: Int,
        /** 抛物线插值后的亚点位置（点下标坐标系）。 */
        subIndex: Double
    ) {
        var frequencyHz: Long = frequencyHz
            private set
        var amplitude: Int = amplitude
            private set
        var rawAmplitude: Int = rawAmplitude
            private set
        var index: Int = index
            private set
        var subIndex: Double = subIndex
            private set

        internal fun update(freq: Long, amp: Int, rawAmp: Int, i: Int, sub: Double) {
            frequencyHz = freq
            amplitude = amp
            rawAmplitude = rawAmp
            index = i
            subIndex = sub
        }

        override fun toString(): String =
            "Peak(freq=$frequencyHz, amp=$amplitude, raw=$rawAmplitude, idx=$index, sub=${"%.2f".format(subIndex)})"
    }

    /** 每帧配置覆盖，避免为了改参数去动共享字段（线程/UI 并发时更安全）。 */
    data class DetectConfig(
        val thresholdDelta: Int? = null,
        val minSeparationHz: Long? = null,
        val stepAlignHz: Long? = null,
        val smoothing: Int? = null,
        val persistenceWindow: Int? = null
    )

    /** 最近一次有效 [detect] 的噪声底（中位数）。 */
    var noiseFloor: Int = 0
        private set

    /** 最近一次有效 [detect] 的 P25 幅值。 */
    var noiseP25: Int = 0
        private set

    /** 最近一次有效 [detect] 的钳位后频率轴。 */
    var lastLowHz: Long = Long.MIN_VALUE
        private set
    var lastHighHz: Long = Long.MIN_VALUE
        private set

    /** 最近一次 [detect] 中被突起闸门拒绝的候选段数量（诊断用）。 */
    var rejectedSpikes: Int = 0
        private set

    /** 最近一次 [detect] 的 P75 幅值（诊断用）。 */
    var lastPeakP75: Int = 0
        private set

    // ---------------------------------------------------------------- 预分配工作区
    private val raw = IntArray(SCOPE_POINTS)
    private val smoothed = IntArray(SCOPE_POINTS)
    private val persistent = IntArray(SCOPE_POINTS)
    private val histogram = IntArray(AMPLITUDE_MAX + 2)
    private val monoQueue = IntArray(SCOPE_POINTS)
    private val segStart = IntArray(SCOPE_POINTS)
    private val segEnd = IntArray(SCOPE_POINTS)
    private val peakIdx = IntArray(SCOPE_POINTS)
    private val peakAmp = IntArray(SCOPE_POINTS)
    private val peakSub = DoubleArray(SCOPE_POINTS)
    private val peakRawAmp = IntArray(SCOPE_POINTS)
    private val peakFreq = LongArray(SCOPE_POINTS)

    /** 峰对象池：下标 0..[peakCount]-1 为本次结果；只在扩容时 new。 */
    private var peakPool = arrayOfNulls<Peak>(16)
    private var peakCount = 0

    /** 本次结果快照。为了避免跨帧被改写，[detect] 返回的是复用数组的只读视图。 */
    private var lastResult: PeakList = PeakList.EMPTY

    // ---------------------------------------------------------------- 扫频入口

    /**
     * [ScopeSweep] 入口：直接使用 `sweep.lowHz` / `sweep.highHz`（横轴已归一化）。
     * 出界帧或点数不为 475 时返回 [PeakList.EMPTY]，**不改动任何已有状态**。
     */
    @JvmOverloads
    fun detect(sweep: ScopeSweep, config: DetectConfig = DetectConfig()): PeakList =
        detect(sweep.lowHz, sweep.highHz, sweep.outOfRange, sweep.amplitudes, config)

    // ---------------------------------------------------------------- 27 00 原始字段入口

    /**
     * 27 00 原始字段入口。
     *
     * - modeWire == 0x00：`[startHz - endHz, startHz + endHz]`
     * - modeWire ∈ {0x01, 0x02, 0x03}：`[startHz, endHz]`
     * - 其他 modeWire：语义未知，返回 [PeakList.EMPTY]（不做猜测）。
     *
     * [outOfRange] 为 true 或 [amplitudes] 不是 475 点时直接跳过，不清空已有状态。
     */
    @JvmOverloads
    fun detect(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        config: DetectConfig = DetectConfig()
    ): PeakList {
        if (outOfRange || amplitudes.size != SCOPE_POINTS) return PeakList.EMPTY
        val edges = frequencyEdges(modeWire, startHz, endHz) ?: return PeakList.EMPTY
        return detect(edges.first, edges.second, outOfRange = false, amplitudes = amplitudes, config = config)
    }

    // ---------------------------------------------------------------- 便捷操作

    /** `findPeaks()`：幅值降序 Top-[maxPeaks]。 */
    @JvmOverloads
    fun findPeaks(sweep: ScopeSweep, maxPeaks: Int = DEFAULT_MAX_PEAKS, config: DetectConfig = DetectConfig()): PeakList =
        detect(sweep, config).top(maxPeaks)

    @JvmOverloads
    fun findPeaks(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        maxPeaks: Int = DEFAULT_MAX_PEAKS,
        config: DetectConfig = DetectConfig()
    ): PeakList = detect(modeWire, startHz, endHz, outOfRange, amplitudes, config).top(maxPeaks)

    /** 频率轴（已展开边界）版本。 */
    @JvmOverloads
    fun findPeaks(
        lowHz: Long,
        highHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        maxPeaks: Int = DEFAULT_MAX_PEAKS,
        config: DetectConfig = DetectConfig()
    ): PeakList = detect(lowHz, highHz, outOfRange, amplitudes, config).top(maxPeaks)

    /** `selectHighestPeak()`：最高峰，没有峰返回 null。 */
    @JvmOverloads
    fun selectHighestPeak(sweep: ScopeSweep, config: DetectConfig = DetectConfig()): Peak? =
        detect(sweep, config).highest()

    @JvmOverloads
    fun selectHighestPeak(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        config: DetectConfig = DetectConfig()
    ): Peak? = detect(modeWire, startHz, endHz, outOfRange, amplitudes, config).highest()

    /** 频率轴（已展开边界）版本。 */
    @JvmOverloads
    fun selectHighestPeak(
        lowHz: Long,
        highHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        config: DetectConfig = DetectConfig()
    ): Peak? = detect(lowHz, highHz, outOfRange, amplitudes, config).highest()

    /**
     * `nextPeak()`：从 [curHz] 出发沿 [direction]（[DIRECTION_UP]/[DIRECTION_DOWN]）找最近的峰。
     * [excludeRadiusHz] > 0 时跳过距 curHz 不超过该半径的峰（哨兵用来排除当前 VFO 附近）。
     */
    @JvmOverloads
    fun nextPeak(
        sweep: ScopeSweep,
        curHz: Long,
        direction: Int = DIRECTION_UP,
        excludeRadiusHz: Long = 0L,
        config: DetectConfig = DetectConfig()
    ): Peak? = nextPeak(detect(sweep, config), curHz, direction, excludeRadiusHz)

    @JvmOverloads
    fun nextPeak(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        curHz: Long,
        direction: Int = DIRECTION_UP,
        excludeRadiusHz: Long = 0L,
        config: DetectConfig = DetectConfig()
    ): Peak? = nextPeak(detect(modeWire, startHz, endHz, outOfRange, amplitudes, config), curHz, direction, excludeRadiusHz)

    /** `nextPeak()` 的集合级版本（复用已算好的峰表）。 */
    fun nextPeak(peaks: PeakList, curHz: Long, direction: Int = DIRECTION_UP, excludeRadiusHz: Long = 0L): Peak? {
        val up = direction >= 0
        var best: Peak? = null
        for (i in 0 until peaks.size) {
            val p = peaks[i]
            if (excludeRadiusHz > 0L && abs(p.frequencyHz - curHz) <= excludeRadiusHz) continue
            if (up && p.frequencyHz <= curHz) continue
            if (!up && p.frequencyHz >= curHz) continue
            if (best == null) {
                best = p
            } else if (up) {
                if (p.frequencyHz < best.frequencyHz) best = p
            } else {
                if (p.frequencyHz > best.frequencyHz) best = p
            }
        }
        return best
    }

    /**
     * `peakLeft(curHz)`：curHz 左侧最近的峰。[inclusive] 为 true 时包含恰好等于 curHz 的峰。
     */
    @JvmOverloads
    fun peakLeft(sweep: ScopeSweep, curHz: Long, inclusive: Boolean = true, config: DetectConfig = DetectConfig()): Peak? =
        peakLeft(detect(sweep, config), curHz, inclusive)

    @JvmOverloads
    fun peakLeft(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        curHz: Long,
        inclusive: Boolean = true,
        config: DetectConfig = DetectConfig()
    ): Peak? = peakLeft(detect(modeWire, startHz, endHz, outOfRange, amplitudes, config), curHz, inclusive)

    fun peakLeft(peaks: PeakList, curHz: Long, inclusive: Boolean = true): Peak? {
        var best: Peak? = null
        for (i in 0 until peaks.size) {
            val p = peaks[i]
            val ok = if (inclusive) p.frequencyHz <= curHz else p.frequencyHz < curHz
            if (!ok) continue
            if (best == null || p.frequencyHz > best.frequencyHz) best = p
        }
        return best
    }

    /**
     * `peakRight(curHz)`：curHz 右侧最近的峰。[inclusive] 为 true 时包含恰好等于 curHz 的峰。
     */
    @JvmOverloads
    fun peakRight(sweep: ScopeSweep, curHz: Long, inclusive: Boolean = true, config: DetectConfig = DetectConfig()): Peak? =
        peakRight(detect(sweep, config), curHz, inclusive)

    @JvmOverloads
    fun peakRight(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        curHz: Long,
        inclusive: Boolean = true,
        config: DetectConfig = DetectConfig()
    ): Peak? = peakRight(detect(modeWire, startHz, endHz, outOfRange, amplitudes, config), curHz, inclusive)

    fun peakRight(peaks: PeakList, curHz: Long, inclusive: Boolean = true): Peak? {
        var best: Peak? = null
        for (i in 0 until peaks.size) {
            val p = peaks[i]
            val ok = if (inclusive) p.frequencyHz >= curHz else p.frequencyHz > curHz
            if (!ok) continue
            if (best == null || p.frequencyHz < best.frequencyHz) best = p
        }
        return best
    }

    // ---------------------------------------------------------------- 核心

    /**
     * 频率轴入口：[lowHz]/[highHz] 为已展开的绝对边缘，本方法再安全钳位。
     * [outOfRange] 为 true 或 [amplitudes] 不是 475 点 → [PeakList.EMPTY]，不改动状态。
     */
    @JvmOverloads
    fun detect(
        lowHz: Long,
        highHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        config: DetectConfig = DetectConfig()
    ): PeakList {
        if (outOfRange || amplitudes.size != SCOPE_POINTS) return PeakList.EMPTY
        val n = SCOPE_POINTS

        val lo = lowHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
        val hi = highHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
        val span = hi - lo

        // 1) 无符号解包 + 中位数/P25 底噪
        val hist = histogram
        java.util.Arrays.fill(hist, 0)
        for (i in 0 until n) {
            val v = unpack(amplitudes, i)
            raw[i] = v
            hist[v]++
        }
        val floorV = percentile(hist, n, 50)
        val p25 = percentile(hist, n, 25)
        val p75 = percentile(hist, n, 75)
        rejectedSpikes = 0
        lastPeakP75 = p75

        // 2) 平滑 + 持续判定
        //    注意：平滑后的上升沿会把单点毛刺“增宽”，所以候选判定必须看原始波形（见第 5 步），
        //    平滑值只用于区段内选峰与插值。
        val smoothStrength = (config.smoothing ?: smoothing).coerceAtLeast(0)
        val window = (config.persistenceWindow ?: persistenceWindow).coerceIn(1, PERSISTENCE_WINDOW_MAX)
        smoothInto(raw, smoothed, n, smoothStrength)
        persistenceInto(raw, persistent, n, window)

        // 3) 相对门限
        val delta = (config.thresholdDelta ?: thresholdDelta).coerceAtLeast(0)
        val gate = (floorV + delta).coerceAtMost(AMPLITUDE_MAX)
        val minPeak = (floorV + minPeakDelta.coerceAtLeast(delta)).coerceAtMost(AMPLITUDE_MAX)

        // 4) 原始波形上连续“过门”的区段 = 候选信号，记录 [start, end]
        var segments = 0
        var i = 0
        while (i < n) {
            if (persistent[i] < gate) {
                i++
                continue
            }
            var end = i
            while (end + 1 < n && persistent[end + 1] >= gate) end++
            segStart[segments] = i
            segEnd[segments] = end
            segments++
            i = end + 1
        }

        // 5) 突起闸门：区段在原始波形上的最大值必须够高（≥ 底噪 + minPeakDelta）。
        //    扫描线最左/最右点天然偏高、单帧噪声尖峰也很容易比中位数高出十几格，这一层把它们过滤掉；
        //    真实台（含很窄的台）的原始幅度远高于该门限，不会被吞掉。
        var cand = 0
        for (s in 0 until segments) {
            val a = segStart[s]
            val b = segEnd[s]
            var segMax = 0
            for (q in a..b) segMax = maxOf(segMax, raw[q])
            if (segMax < minPeak) {
                rejectedSpikes++
                continue
            }
            // 区段内取平滑最大值作为峰点（并列取先出现者）
            var bestI = a
            var bestV = persistent[a]
            for (q in a + 1..b) {
                if (persistent[q] > bestV) {
                    bestV = persistent[q]
                    bestI = q
                }
            }
            peakIdx[cand] = bestI
            peakAmp[cand] = bestV
            cand++
        }

        // 5) 亚点插值 + 频率换算 + 栅格对齐 + 合并
        val align = (config.stepAlignHz ?: stepAlignHz)?.takeIf { it > 0L }
        val sep = (config.minSeparationHz ?: minSeparationHz).coerceAtLeast(0L)
        val hzPerPoint = if (n > 1) span.toDouble() / (n - 1) else 0.0

        var accepted = 0
        for (c in 0 until cand) {
            val idx = peakIdx[c]
            val amp = peakAmp[c]
            val sub = parabolicVertex(smoothed, idx, n)
            val freq = alignTo(lo + (sub * hzPerPoint).roundToLong(), align).coerceIn(lo, hi)
            var take = true
            while (accepted > 0 && accepted <= cand) {
                val prevFreq = peakFreq[accepted - 1]
                val prevAmp = peakAmp[accepted - 1]
                val distance = if (freq >= prevFreq) freq - prevFreq else prevFreq - freq
                if (distance >= sep) break
                // 太近：保留幅值更高者
                if (amp > prevAmp) {
                    accepted-- // 丢弃上一个，继续和再上一个比较
                } else {
                    take = false
                    break
                }
            }
            if (!take) continue
            peakIdx[accepted] = idx
            peakAmp[accepted] = amp
            peakSub[accepted] = sub
            peakRawAmp[accepted] = raw[idx]
            peakFreq[accepted] = freq
            accepted++
        }

        // 6) 提交状态 + 复用 Peak 对象（池中前 peakCount 个原地刷新，其余按需新建）
        noiseFloor = floorV
        noiseP25 = p25
        lastLowHz = lo
        lastHighHz = hi
        ensurePool(accepted)
        val pool = peakPool
        val reuse = peakCount.coerceAtMost(accepted)
        for (k in 0 until reuse) {
            pool[k]!!.update(peakFreq[k], peakAmp[k], peakRawAmp[k], peakIdx[k], peakSub[k])
        }
        for (k in reuse until accepted) {
            pool[k] = Peak(peakFreq[k], peakAmp[k], peakRawAmp[k], peakIdx[k], peakSub[k])
        }
        peakCount = accepted
        lastResult = PeakList.wrap(peakPool, accepted)
        return lastResult
    }

    /** 最近一次 [detect] 返回的同一个只读视图（无新帧时复用，不重新计算）。 */
    fun lastPeaks(): PeakList = lastResult

    /** 当前峰数量（最近一次有效 detect 的结果）。 */
    fun peakCount(): Int = peakCount

    // ---------------------------------------------------------------- 工具

    /** 27 00 频率字段 → [低, 高]（已钳位、已排序）；未知 mode 返回 null。 */
    fun frequencyEdges(modeWire: Int, startHz: Long, endHz: Long): Pair<Long, Long>? {
        val a: Long
        val b: Long
        when (modeWire) {
            MODE_WIRE_CENTER -> {
                a = startHz - endHz
                b = startHz + endHz
            }
            MODE_WIRE_FIXED, MODE_WIRE_SCROLL_CENTER, MODE_WIRE_SCROLL_FIXED -> {
                a = startHz
                b = endHz
            }
            else -> return null
        }
        val lo = a.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
        val hi = b.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
        return if (hi < lo) hi to lo else lo to hi
    }

    private fun ensurePool(n: Int) {
        if (peakPool.size < n) {
            val grown = arrayOfNulls<Peak>(Integer.highestOneBit(maxOf(n, 1) * 2 - 1))
            peakPool = grown
        }
    }

    /** 三点平滑（权重 1:s*2:1），边界点保持原值。 */
    private fun smoothInto(src: IntArray, dst: IntArray, n: Int, strength: Int) {
        if (strength <= 0 || n < 3) {
            System.arraycopy(src, 0, dst, 0, n)
            return
        }
        val s = strength.coerceAtMost(8)
        dst[0] = src[0]
        dst[n - 1] = src[n - 1]
        for (j in 1 until n - 1) {
            dst[j] = (src[j - 1] + s * 2 * src[j] + src[j + 1]) / (2 + s * 2)
        }
    }

    /** 持续判定：dst[i] = max(src[i-w+1 .. i])，滑动最大值用单调队列（O(n)）。 */
    private fun persistenceInto(src: IntArray, dst: IntArray, n: Int, window: Int) {
        if (window <= 1) {
            System.arraycopy(src, 0, dst, 0, n)
            return
        }
        val w = window.coerceAtMost(n)
        val q = monoQueue
        var head = 0
        var tail = 0
        for (j in 0 until n) {
            while (tail > head && src[q[tail - 1]] <= src[j]) tail--
            q[tail++] = j
            if (q[head] <= j - w) head++
            dst[j] = src[q[head]]
        }
    }

    /** 三点抛物线顶点：x = 0.5 * (y_- - y_+) / (y_- - 2y0 + y_+)，限制在 ±0.5 点。 */
    private fun parabolicVertex(y: IntArray, idx: Int, n: Int): Double {
        if (idx <= 0 || idx >= n - 1) return idx.toDouble()
        val a = y[idx - 1]
        val b = y[idx]
        val c = y[idx + 1]
        val denom = (a - 2 * b + c).toDouble()
        if (abs(denom) < 1e-9) return idx.toDouble()
        val offset = 0.5 * (a - c).toDouble() / denom
        return idx + offset.coerceIn(-0.5, 0.5)
    }

    private fun percentile(hist: IntArray, n: Int, pct: Int): Int {
        if (n <= 0) return 0
        val target = (n - 1).toLong() * pct / 100L
        var acc = 0L
        for (v in 0..AMPLITUDE_MAX) {
            acc += hist[v]
            if (acc > target) return v
        }
        return AMPLITUDE_MAX
    }

    private fun alignTo(freq: Long, step: Long?): Long {
        if (step == null || step <= 0L) return freq
        return floor((freq + step / 2).toDouble() / step.toDouble()).toLong() * step
    }

    companion object {
        const val SCOPE_POINTS = ScopeSweep.IC705_POINTS
        const val AMPLITUDE_MAX = ScopeSweep.WAVEFORM_MAX
        const val MIN_FREQ_HZ = 30_000L
        const val MAX_FREQ_HZ = 470_000_000L

        const val MODE_WIRE_CENTER = 0x00
        const val MODE_WIRE_FIXED = 0x01
        const val MODE_WIRE_SCROLL_CENTER = 0x02
        const val MODE_WIRE_SCROLL_FIXED = 0x03

        const val DIRECTION_UP = 1
        const val DIRECTION_DOWN = -1

        const val DEFAULT_THRESHOLD_DELTA = 35
        const val MIN_THRESHOLD_DELTA = 10
        const val MAX_THRESHOLD_DELTA = 100
        const val THRESHOLD_DELTA_STEP = 5
        const val DEFAULT_MIN_SEPARATION_HZ = 8_000L
        const val DEFAULT_SMOOTHING = 1
        const val DEFAULT_PERSISTENCE_WINDOW = 4
        const val DEFAULT_MAX_PEAKS = 8
        const val PERSISTENCE_WINDOW_MAX = 16

        /**
         * 突起闸门：每个峰在原始波形上的最大幅值，必须至少比 P75 高这么多格，才视为真实信号。
         * 典型噪声毛刺只比中位底噪高一二十格，而真实台通常高出一半量程以上。
         */
        const val SPIKE_MIN_PROMINENCE = 32

        /** 无符号解包（硬约束）：ByteArray 原始值域 0..160，越界下标返回 0。 */
        @JvmStatic
        fun unpack(amplitudes: ByteArray, index: Int): Int {
            if (index !in amplitudes.indices) return 0
            return (amplitudes[index].toInt() and 0xFF).coerceIn(0, AMPLITUDE_MAX)
        }

        /** 典型带宽下“点间距”（Hz），供上层把 minSeparationHz 换算成点。 */
        @JvmStatic
        fun hzPerPoint(lowHz: Long, highHz: Long): Double =
            (highHz - lowHz).toDouble() / (SCOPE_POINTS - 1)

        const val FREQ_QUANTUM_HZ = 1_000L

        /** 将频点按 1 kHz (0.001 MHz) 四舍五入量化，消除亚千赫兹抖动。 */
        @JvmStatic
        fun quantizeFreqHz(freqHz: Long): Long =
            ((freqHz + FREQ_QUANTUM_HZ / 2L) / FREQ_QUANTUM_HZ) * FREQ_QUANTUM_HZ

        /** 按接收模式返回常用占用带宽半宽（Hz），用于峰聚类、VFO 排除带与忽略容差。 */
        @JvmStatic
        fun modeBandwidthHalfHz(mode: Mode): Long = when (mode) {
            Mode.WFM -> 50_000L
            Mode.FM -> 12_500L
            Mode.AM -> 6_000L
            Mode.USB, Mode.LSB, Mode.CW, Mode.CW_R, Mode.RTTY, Mode.RTTY_R, Mode.DV -> 3_000L
        }

        /** 按接收模式返回自适应寻峰档位（纯 JVM 参数表）。 */
        @JvmStatic
        fun modeProfile(mode: Mode): PeakModeProfile = when (mode) {
            Mode.FM -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "宽带 15kHz",
                minSeparationHz = 12_500L,
                excludeVfoRadiusHz = 12_500L,
                ignoreToleranceHz = 12_500L,
                smoothing = DEFAULT_SMOOTHING,
                persistenceWindow = DEFAULT_PERSISTENCE_WINDOW,
                carrierOffsetHz = 0L,
                stepAlignHz = FREQ_QUANTUM_HZ
            )
            Mode.WFM -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "超宽带 100kHz",
                minSeparationHz = 50_000L,
                excludeVfoRadiusHz = 50_000L,
                ignoreToleranceHz = 50_000L,
                smoothing = 2,
                persistenceWindow = DEFAULT_PERSISTENCE_WINDOW,
                carrierOffsetHz = 0L,
                stepAlignHz = FREQ_QUANTUM_HZ
            )
            Mode.USB -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "窄带 3kHz",
                minSeparationHz = 1_800L,
                excludeVfoRadiusHz = 2_400L,
                ignoreToleranceHz = 2_400L,
                smoothing = 0,
                persistenceWindow = 1,
                carrierOffsetHz = -1_300L,
                stepAlignHz = SSB_ALIGN_STEP_HZ
            )
            Mode.LSB -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "窄带 3kHz",
                minSeparationHz = 1_800L,
                excludeVfoRadiusHz = 2_400L,
                ignoreToleranceHz = 2_400L,
                smoothing = 0,
                persistenceWindow = 1,
                carrierOffsetHz = 1_300L,
                stepAlignHz = SSB_ALIGN_STEP_HZ
            )
            Mode.CW, Mode.CW_R -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "极窄带 500Hz",
                minSeparationHz = 800L,
                excludeVfoRadiusHz = 1_000L,
                ignoreToleranceHz = 1_000L,
                smoothing = 0,
                persistenceWindow = 1,
                carrierOffsetHz = 0L,
                stepAlignHz = SSB_ALIGN_STEP_HZ
            )
            Mode.AM -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "中宽带 6kHz",
                minSeparationHz = 5_000L,
                excludeVfoRadiusHz = 6_000L,
                ignoreToleranceHz = 6_000L,
                smoothing = 1,
                persistenceWindow = 3,
                carrierOffsetHz = 0L,
                stepAlignHz = FREQ_QUANTUM_HZ
            )
            Mode.RTTY, Mode.RTTY_R, Mode.DV -> PeakModeProfile(
                modeLabel = mode.label,
                bandwidthLabel = "数字窄带 2.5kHz",
                minSeparationHz = 1_800L,
                excludeVfoRadiusHz = 2_500L,
                ignoreToleranceHz = 2_500L,
                smoothing = 0,
                persistenceWindow = 1,
                carrierOffsetHz = 0L,
                stepAlignHz = SSB_ALIGN_STEP_HZ
            )
        }

        const val SSB_ALIGN_STEP_HZ = 100L
    }

    /**
     * 只读峰集合视图（不分配、不可变）。持有 [backing] 的引用；[SpectrumPeakDetector] 每帧会
     * 换一批 [Peak] 对象写回同一数组槽位，因此**跨帧持有**本视图再读会被后续帧覆盖——
     * 需要跨帧保存时用 [toList] 拷贝。
     */
    class PeakList internal constructor(
        private val backing: Array<Peak?>,
        val size: Int
    ) : Iterable<SpectrumPeakDetector.Peak> {
        val isEmpty: Boolean get() = size == 0
        val isNotEmpty: Boolean get() = size > 0

        operator fun get(index: Int): Peak {
            require(index in 0 until size) { "index $index out of [0, $size)" }
            return backing[index]!!
        }

        /**
         * 原地选择排序的 Top-[n]，返回**独立的**数组（每次调用分配一个小数组，
         * 仅在 UI 需要降序展示时使用；热路径请直接用 [nextPeak] 等遍历接口）。
         */
        fun top(n: Int): PeakList {
            val k = n.coerceIn(0, size)
            if (k == 0) return EMPTY
            val order = (0 until size).sortedByDescending { backing[it]!!.amplitude }
            val out = arrayOfNulls<Peak>(k)
            for (j in 0 until k) out[j] = backing[order[j]]
            return PeakList(out, k)
        }

        fun highest(): Peak? {
            var best: Peak? = null
            for (j in 0 until size) {
                val p = backing[j]!!
                if (best == null || p.amplitude > best.amplitude || (p.amplitude == best.amplitude && p.frequencyHz < best.frequencyHz)) {
                    best = p
                }
            }
            return best
        }

        fun toList(): List<Peak> = ArrayList<Peak>(size).also { list -> for (j in 0 until size) list.add(backing[j]!!) }

        override fun iterator(): Iterator<Peak> = object : Iterator<Peak> {
            private var cursor = 0
            override fun hasNext(): Boolean = cursor < size
            override fun next(): Peak = backing[cursor++]!!
        }

        override fun toString(): String = "PeakList(${toList()})"

        companion object {
            @JvmField
            val EMPTY: PeakList = PeakList(emptyArray(), 0)

            internal fun wrap(backing: Array<Peak?>, size: Int): PeakList = PeakList(backing, size)
        }
    }
}
