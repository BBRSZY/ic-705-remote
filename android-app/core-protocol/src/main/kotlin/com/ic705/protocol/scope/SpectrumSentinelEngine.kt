package com.ic705.protocol.scope

import kotlin.math.roundToLong

/**
 * 静默抓台哨兵（纯 JVM 状态机）。
 *
 * 职责：
 *  1. **喂扫频**：接收 [ScopeSweep]（或 27 00 原始字段），内部复用 [SpectrumPeakDetector] 寻峰；
 *  2. **抓台建议**：[onSweep] 返回“应当跳到哪个频点”（[Action.Jump]）；真正 QSY 成功后由上层
 *     回调 [onAutoJumped]（哨兵不直接控制电台，协议层零副作用、可单测）；
 *  3. **静默判定**：[SentinelVerdict.isSilent]；
 *  4. **F2 自动录音防爆盘状态机**：要求信号**持续存在**，静噪关闭延时停录、单段上限、触发冷却；
 *     全部基于调用方传入的**单调时间戳** [nowMs]（不读系统时钟，便于测试与冻结复现），
 *     产出 [RecorderEvent] 供录音机执行。
 *
 * **扫描线底部抬高（观察到的典型现象）**：在噪声环境下 “最低点” 天然落在扫描线两端（边缘点），
 * 所以底噪取 `min(内部 1..N-2)`；若某次扫频两端边缘明显高于内部最低点，说明内部整体被抬高了，取
 * `两端边缘均值`。边缘保护基线只随帧缓慢上升（慢跟随），在强台进入边缘时不跟进去，避免漏检。
 *
 * **防跳频回环自激**：
 *  - 每次自动跳台后进入 [jumpCooldownMs]（默认 700ms）冷却期，冷却内不给跳台建议；
 *  - 排除当前 VFO 附近 [excludeVfoRadiusHz] 内的峰，避免原地反复“跳”；
 *  - 同一目标在 [jumpDebounceMs] 内去抖；
 *  - 上线后 [warmupSweeps] 帧内只采集底噪、不跳台。
 *
 * **自动录音防爆盘**：[signalHoldMs] 内持续有信号才开录；静默（无信号）超过 [recorderHangMs]
 * 停录；单段到 [recorderMaxSegmentMs] 强制停录；停录后 [recorderCooldownMs] 内不再触发。
 *
 * 纯 JVM：不依赖 android.*，不持锁；同一实例的公开方法应由同一线程（或外部串行化）调用。
 */
class SpectrumSentinelEngine(
    val detector: SpectrumPeakDetector = SpectrumPeakDetector(),
    /** 当前 VFO 附近的排除半径（Hz）。 */
    var excludeVfoRadiusHz: Long = DEFAULT_EXCLUDE_VFO_RADIUS_HZ,
    /** 自动跳台后的冷却时长（ms），防跳频回环自激。 */
    var jumpCooldownMs: Long = DEFAULT_JUMP_COOLDOWN_MS,
    /** 同一目标频点重复建议的抑制窗口（ms）；0 表示不去抖。 */
    var jumpDebounceMs: Long = DEFAULT_JUMP_DEBOUNCE_MS,
    /** 是否允许自动跳频（默认关闭：开启哨兵默认仅标峰/提示，勾选后才自动跳频）。 */
    var autoJumpEnabled: Boolean = false,
    /** 静噪打开驻留标志（15 01 == 01 时锁定驻留收听，不继续跳频）。 */
    var squelchHolding: Boolean = false,
    /** 上线后先采集多少帧底噪（期间不跳台）；默认 0，生产环境建议 3~5。 */
    var warmupSweeps: Int = DEFAULT_WARMUP_SWEEPS,
    /** 自动录音：信号需持续多久才开录（ms）。 */
    var signalHoldMs: Long = DEFAULT_SIGNAL_HOLD_MS,
    /** 自动录音：静噪关闭（静默）后延时多少毫秒停录。 */
    var recorderHangMs: Long = DEFAULT_RECORDER_HANG_MS,
    /** 自动录音：单段最长时长（ms），到点强制停录。 */
    var recorderMaxSegmentMs: Long = DEFAULT_RECORDER_MAX_SEGMENT_MS,
    /** 自动录音：停录后再次触发的冷却时长（ms）。 */
    var recorderCooldownMs: Long = DEFAULT_RECORDER_COOLDOWN_MS,
    /** 是否启用自动录音（用户可在设置中关闭）。 */
    var recorderEnabled: Boolean = true,
    /** 定时忽略频点列表（用于屏蔽持续干扰峰）。 */
    val ignoreList: TimedPeakIgnoreList = TimedPeakIgnoreList()
) {

    /** 录音动作：调用方据此驱动录音机。 */
    enum class RecorderEvent {
        /** 开始录音（新段）。 */
        START,

        /** 停录：静默超时（静噪关闭延时到期）。 */
        STOP_SILENT,

        /** 停录：单段达到 [recorderMaxSegmentMs]。 */
        STOP_MAX_SEGMENT,

        /** 停录：外部要求（用户手动停止 / 关闭自动录音 / 电源事件等）。 */
        STOP_MANUAL
    }

    /** 建议动作。 */
    enum class Action {
        /** 检测到可跳的台，[SentinelVerdict.targetHz] 有效。 */
        JUMP,

        /** 本帧不建议跳台（TX 中 / 无效帧 / 冷却 / 预热 / 无候选）。 */
        HOLD
    }

    /** 一次 [onSweep] 的处理结论。 */
    class SentinelVerdict internal constructor(
        /** 建议动作；无效帧/TX 帧为 null。 */
        val action: Action?,
        /** 是否建议自动跳台。 */
        val shouldJump: Boolean,
        /** 本帧是否被判为“静默”（无有效信号）。 */
        val isSilent: Boolean,
        /** 本帧峰数。 */
        val peakCount: Int,
        /** 本帧动态底噪（中位数门限）。 */
        val noiseFloor: Int,
        /** 目标频点（仅 [shouldJump] 时非空）。 */
        val targetHz: Long?,
        /** 本帧录音动作（无动作为 null）。 */
        val recorderEvent: RecorderEvent?
    ) {
        override fun toString(): String =
            "SentinelVerdict(action=$action, silent=$isSilent, peaks=$peakCount, floor=$noiseFloor, " +
                "target=$targetHz, recorder=$recorderEvent)"
    }

    // ------------------------------------------------------------------ 状态

    private var lastNowMs: Long = Long.MIN_VALUE
    private var sweepSeq: Long = 0L

    /** 跳台冷却起点：上次 [onAutoJumped] 的时间。 */
    private var lastJumpMs: Long = Long.MIN_VALUE
    private var lastSuggestedHz: Long = Long.MIN_VALUE
    private var lastSuggestedMs: Long = Long.MIN_VALUE

    /** 边缘保护基线（0..160）；-1 表示尚未初始化。 */
    private var edgeBaseline: Double = -1.0

    // 信号持续判定
    private var signalFirstMs: Long = Long.MIN_VALUE
    private var lastSignalMs: Long = Long.MIN_VALUE

    // 录音状态机
    private var recording: Boolean = false
    private var recStartedMs: Long = 0L
    private var lastActiveMs: Long = Long.MIN_VALUE
    private var recStoppedMs: Long = Long.MIN_VALUE
    private var stopReason: RecorderEvent? = null

    /** 累计录音段数。 */
    var recordingSessions: Long = 0
        private set

    /** 累计录音时长（ms，按段结算）。 */
    var recordedTotalMs: Long = 0
        private set

    /** 最近一次 [onSweep] 的时间戳（单调轴）。 */
    val lastProcessedMs: Long get() = lastNowMs

    val isRecording: Boolean get() = recording

    /** 最近一次停录原因。 */
    fun lastStopReason(): RecorderEvent? = stopReason

    /** 当前段已录制时长（ms）；未在录返回 0。 */
    fun currentSegmentMs(nowMs: Long = lastNowMs): Long =
        if (recording) (nowMs - recStartedMs).coerceAtLeast(0L) else 0L

    /** 是否处于跳台冷却期。 */
    fun inJumpCooldown(nowMs: Long = lastNowMs): Boolean =
        lastJumpMs != Long.MIN_VALUE && nowMs - lastJumpMs < jumpCooldownMs

    /**
     * 下一帧是否仍处于预热（只采集底噪、不跳台）。
     * 已处理过 k 帧时为真 ⇔ k+1 ≤ warmupSweeps，即第 1..warmupSweeps 帧都只采底噪。
     */
    fun inWarmup(): Boolean = warmupSweeps > 0 && sweepSeq + 1 <= warmupSweeps

    // ------------------------------------------------------------------ 输入

    /**
     * 喂一帧 [ScopeSweep]。
     *
     * @param isTransmitting TX 期间屏蔽检测：不寻峰、不更新信号/录音计时、不给建议。
     * @param currentVfoHz 当前 VFO（用于排除近旁峰与选择“最近更强”台）；null 时取扫描线中心。
     * @param config 本帧寻峰参数覆盖。
     */
    @JvmOverloads
    fun onSweep(
        sweep: ScopeSweep,
        nowMs: Long,
        isTransmitting: Boolean,
        currentVfoHz: Long? = null,
        config: SpectrumPeakDetector.DetectConfig = SpectrumPeakDetector.DetectConfig()
    ): SentinelVerdict {
        val t = advanceClock(nowMs)
        if (isTransmitting) return txVerdict()

        val low = clampFreq(sweep.lowHz)
        val high = clampFreq(sweep.highHz)
        val peaks = detector.detect(low, high, sweep.outOfRange, sweep.amplitudes, effectiveConfig(config, sweep.amplitudes))
        return finish(peaks, low, high, t, currentVfoHz)
    }

    /**
     * 27 00 原始字段入口（频率语义见 [SpectrumPeakDetector.detect]）。
     */
    @JvmOverloads
    fun onSweep(
        modeWire: Int,
        startHz: Long,
        endHz: Long,
        outOfRange: Boolean,
        amplitudes: ByteArray,
        nowMs: Long,
        isTransmitting: Boolean,
        currentVfoHz: Long? = null,
        config: SpectrumPeakDetector.DetectConfig = SpectrumPeakDetector.DetectConfig()
    ): SentinelVerdict {
        val t = advanceClock(nowMs)
        if (isTransmitting) return txVerdict()

        if (detector.frequencyEdges(modeWire, startHz, endHz) == null) return invalidVerdict()
        if (outOfRange || amplitudes.size != SpectrumPeakDetector.SCOPE_POINTS) {
            // 出界/坏帧：不改动信号与跳台状态（录音延时继续按“未知=非静默”保守处理）
            return invalidVerdict(recorderEvent = updateRecorder(signalPresent = true, nowMs = t))
        }
        val edges = detector.frequencyEdges(modeWire, startHz, endHz)!!
        val peaks = detector.detect(edges.first, edges.second, outOfRange = false, amplitudes = amplitudes,
            config = effectiveConfig(config, amplitudes))
        return finish(peaks, edges.first, edges.second, t, currentVfoHz)
    }

    /** 在已检测好的峰表上做判定（UI 复用同一帧峰表时使用）。 */
    @JvmOverloads
    fun onPeaks(
        peaks: SpectrumPeakDetector.PeakList,
        lowHz: Long,
        highHz: Long,
        nowMs: Long,
        isTransmitting: Boolean,
        currentVfoHz: Long? = null
    ): SentinelVerdict {
        val t = advanceClock(nowMs)
        if (isTransmitting) return txVerdict()
        return finish(peaks, clampFreq(lowHz), clampFreq(highHz), t, currentVfoHz)
    }

    /** 上层真正完成自动跳台（QSY 成功）后调用：开启冷却。 */
    @JvmOverloads
    fun onAutoJumped(nowMs: Long = lastNowMs) {
        lastJumpMs = advanceClock(nowMs)
        lastSuggestedHz = Long.MIN_VALUE
        lastSuggestedMs = Long.MIN_VALUE
    }

    /** 静噪从打开变为闭合时调用：清零跳台冷却以便立即恢复巡航。 */
    fun clearJumpCooldown() {
        lastJumpMs = Long.MIN_VALUE
        lastSuggestedHz = Long.MIN_VALUE
        lastSuggestedMs = Long.MIN_VALUE
    }

    /** 用户手动停止录音（或断电等外部原因）；未在录返回 null。 */
    @JvmOverloads
    fun releaseManualPtt(nowMs: Long = lastNowMs): RecorderEvent? {
        val t = advanceClock(nowMs)
        if (!recording) return null
        return stopRecording(t, RecorderEvent.STOP_MANUAL)
    }

    /** 关闭/开启自动录音；关闭时若在录立即停录。 */
    @JvmOverloads
    fun setRecorderEnabled(enabled: Boolean, nowMs: Long = lastNowMs): RecorderEvent? {
        val t = advanceClock(nowMs)
        val was = recorderEnabled
        recorderEnabled = enabled
        if (was && !enabled && recording) return stopRecording(t, RecorderEvent.STOP_MANUAL)
        return null
    }

    /** 复位全部状态（新会话 / 换频段时调用）。 */
    fun reset() {
        lastNowMs = Long.MIN_VALUE
        sweepSeq = 0L
        lastJumpMs = Long.MIN_VALUE
        lastSuggestedHz = Long.MIN_VALUE
        lastSuggestedMs = Long.MIN_VALUE
        edgeBaseline = -1.0
        signalFirstMs = Long.MIN_VALUE
        lastSignalMs = Long.MIN_VALUE
        recording = false
        recStartedMs = 0L
        lastActiveMs = Long.MIN_VALUE
        recStoppedMs = Long.MIN_VALUE
        stopReason = null
    }

    /** 最近一次有效帧的“边缘保护基线”（调试/日志用；-1 表示未建立）。 */
    fun edgeBaseline(): Double = edgeBaseline

    // ------------------------------------------------------------------ 内部：判定

    private fun finish(
        peaks: SpectrumPeakDetector.PeakList,
        lowHz: Long,
        highHz: Long,
        nowMs: Long,
        currentVfoHz: Long?
    ): SentinelVerdict {
        val silent = peaks.size == 0
        val recorderEvent = updateRecorder(signalPresent = !silent, nowMs = nowMs)

        var shouldJump = false
        var target: Long? = null

        // 预热判断使用“本帧是第几帧”（从 1 起算），因此必须在自增之前判断
        if (autoJumpEnabled && !squelchHolding && !inJumpCooldown(nowMs) && !inWarmup()) {
            val cur = currentVfoHz ?: ((lowHz + highHz) / 2)
            val candidate = pickJumpTarget(peaks, cur, nowMs)
            if (candidate != null && !debounced(candidate.frequencyHz, nowMs)) {
                shouldJump = true
                target = candidate.frequencyHz
                lastSuggestedHz = candidate.frequencyHz
                lastSuggestedMs = nowMs
                // 派发前立即立锁开启冷却，防止高频连续超阈值导致雪崩跳频
                lastJumpMs = nowMs
            }
        }
        sweepSeq++

        return SentinelVerdict(
            action = if (shouldJump) Action.JUMP else Action.HOLD,
            shouldJump = shouldJump,
            isSilent = silent,
            peakCount = peaks.size,
            noiseFloor = detector.noiseFloor,
            targetHz = target,
            recorderEvent = recorderEvent
        )
    }

    /**
     * 跳台目标：排除当前 VFO 附近 [excludeVfoRadiusHz] 的峰，在其余峰中选幅值最高者；
     * 幅值相同时取离当前 VFO 更近者；再相同取更低频（稳定）。没有候选返回 null。
     */
    private fun pickJumpTarget(
        peaks: SpectrumPeakDetector.PeakList,
        cur: Long,
        nowMs: Long
    ): SpectrumPeakDetector.Peak? {
        var best: SpectrumPeakDetector.Peak? = null
        for (j in 0 until peaks.size) {
            val p = peaks[j]
            if (absLong(p.frequencyHz - cur) <= excludeVfoRadiusHz) continue
            if (ignoreList.isIgnored(p.frequencyHz, nowMs)) continue
            if (best == null) {
                best = p
                continue
            }
            val dP = absLong(p.frequencyHz - cur)
            val dB = absLong(best.frequencyHz - cur)
            if (p.amplitude > best.amplitude ||
                (p.amplitude == best.amplitude && (dP < dB || (dP == dB && p.frequencyHz < best.frequencyHz)))
            ) {
                best = p
            }
        }
        return best
    }

    private fun debounced(freqHz: Long, nowMs: Long): Boolean =
        jumpDebounceMs > 0L && freqHz == lastSuggestedHz && lastSuggestedMs != Long.MIN_VALUE &&
            nowMs - lastSuggestedMs < jumpDebounceMs

    // ------------------------------------------------------------------ 内部：边缘保护

    /**
     * 把本帧的边缘保护值折算成寻峰门限附加量：`thresholdDelta = 平台默认 + 边缘基线`。
     * 调用方显式传入的 [SpectrumPeakDetector.DetectConfig.thresholdDelta] 优先（不做叠加）。
     */
    private fun effectiveConfig(
        config: SpectrumPeakDetector.DetectConfig,
        amplitudes: ByteArray
    ): SpectrumPeakDetector.DetectConfig {
        val base = updateEdgeBaseline(amplitudes)
        if (config.thresholdDelta != null) return config
        return config.copy(thresholdDelta = detector.thresholdDelta + base)
    }

    private fun clampFreq(hz: Long): Long =
        hz.coerceIn(SpectrumPeakDetector.MIN_FREQ_HZ, SpectrumPeakDetector.MAX_FREQ_HZ)

    /**
     * 根据本帧波形更新边缘保护基线，返回需要附加到寻峰门限上的额外值。
     *
     * - 内部最低点（1..N-2）明显低于两端 → 正常扫描线，基线 = 内部最低点（≈0）；
     * - 两端平均明显高于内部最低点 → 内部被整体抬高，基线 = 两端平均；
     * - 基线上升慢跟随（每次最多 +1 格），下降快跟随，避免强台进入边缘时抬高门限漏检。
     */
    private fun updateEdgeBaseline(amplitudes: ByteArray): Int {
        val n = amplitudes.size
        if (n < 3) return edgeBaseline.coerceAtLeast(0.0).roundToLong().toInt()
        var interiorMin = SpectrumPeakDetector.AMPLITUDE_MAX
        for (i in 1 until n - 1) {
            val v = SpectrumPeakDetector.unpack(amplitudes, i)
            if (v < interiorMin) interiorMin = v
        }
        val edgeAvg = (SpectrumPeakDetector.unpack(amplitudes, 0) + SpectrumPeakDetector.unpack(amplitudes, n - 1)) / 2.0
        val target = if (edgeAvg >= interiorMin + EDGE_RAISE_MARGIN) edgeAvg else interiorMin.toDouble()
        edgeBaseline = if (edgeBaseline < 0.0) {
            target
        } else if (target > edgeBaseline) {
            edgeBaseline + ((target - edgeBaseline).coerceAtMost(EDGE_RISE_STEP))
        } else {
            target
        }
        return edgeBaseline.roundToLong().toInt().coerceIn(0, SpectrumPeakDetector.AMPLITUDE_MAX)
    }

    // ------------------------------------------------------------------ 内部：录音

    /**
     * F2 自动录音防爆盘状态机（基于单调时间戳）。
     *
     * - 连续 [signalHoldMs] 有信号且不在冷却 → START；
     * - 录音中：每次有信号刷新 lastActiveMs；单段 ≥ maxSegment → STOP_MAX_SEGMENT；
     *   静默持续 ≥ hangMs → STOP_SILENT；
     * - 停录后 [recorderCooldownMs] 内不再触发。
     */
    private fun updateRecorder(signalPresent: Boolean, nowMs: Long): RecorderEvent? {
        if (!recorderEnabled) {
            if (recording) return stopRecording(nowMs, RecorderEvent.STOP_MANUAL)
            return null
        }

        if (recording) {
            if (nowMs - recStartedMs >= recorderMaxSegmentMs) {
                return stopRecording(nowMs, RecorderEvent.STOP_MAX_SEGMENT)
            }
            if (signalPresent) {
                lastActiveMs = nowMs
            } else if (nowMs - lastActiveMs >= recorderHangMs) {
                return stopRecording(nowMs, RecorderEvent.STOP_SILENT)
            }
            return null
        }

        if (!signalPresent) {
            signalFirstMs = Long.MIN_VALUE
            return null
        }
        if (signalFirstMs == Long.MIN_VALUE) signalFirstMs = nowMs
        lastSignalMs = nowMs
        if (recStoppedMs != Long.MIN_VALUE && nowMs - recStoppedMs < recorderCooldownMs) return null
        if (nowMs - signalFirstMs < signalHoldMs) return null

        recording = true
        recStartedMs = nowMs
        lastActiveMs = nowMs
        signalFirstMs = Long.MIN_VALUE
        recordingSessions++
        return RecorderEvent.START
    }

    private fun stopRecording(nowMs: Long, reason: RecorderEvent): RecorderEvent {
        recordedTotalMs += (nowMs - recStartedMs).coerceAtLeast(0L)
        recording = false
        recStoppedMs = nowMs
        stopReason = reason
        lastActiveMs = nowMs
        signalFirstMs = Long.MIN_VALUE
        return reason
    }

    // ------------------------------------------------------------------ 内部：杂项

    private fun txVerdict(): SentinelVerdict = SentinelVerdict(
        action = null, shouldJump = false, isSilent = false, peakCount = 0,
        noiseFloor = detector.noiseFloor, targetHz = null, recorderEvent = null
    )

    private fun invalidVerdict(recorderEvent: RecorderEvent? = null): SentinelVerdict = SentinelVerdict(
        action = Action.HOLD, shouldJump = false, isSilent = false, peakCount = 0,
        noiseFloor = detector.noiseFloor, targetHz = null, recorderEvent = recorderEvent
    )

    private fun advanceClock(nowMs: Long): Long {
        if (lastNowMs == Long.MIN_VALUE || nowMs > lastNowMs) lastNowMs = nowMs
        return lastNowMs
    }

    companion object {
        const val DEFAULT_EXCLUDE_VFO_RADIUS_HZ = 3_000L
        const val DEFAULT_JUMP_COOLDOWN_MS = 450L
        const val DEFAULT_JUMP_DEBOUNCE_MS = 450L
        const val DEFAULT_WARMUP_SWEEPS = 0
        const val DEFAULT_SIGNAL_HOLD_MS = 300L
        const val DEFAULT_RECORDER_HANG_MS = 4_000L
        const val DEFAULT_RECORDER_MAX_SEGMENT_MS = 180_000L
        const val DEFAULT_RECORDER_COOLDOWN_MS = 3_000L

        /** 两端平均比内部最低点高出这么多格，才认为“内部被抬高”。 */
        private const val EDGE_RAISE_MARGIN = 6.0

        /** 边缘基线每次最多上升的格数（慢跟随）。 */
        private const val EDGE_RISE_STEP = 1.0

        private fun absLong(v: Long): Long = if (v < 0) -v else v
    }
}
