package com.ic705.protocol.swr

import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.VfoModeState
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

enum class SwrSweepStatus {
    IDLE,
    PREPARING,
    SWEEPING,
    RESTORING,
    COMPLETED,
    ABORTED
}

enum class SwrAbortReason {
    USER_CANCELLED,
    LINK_LOST,
    SNAPSHOT_FAILED,
    SETUP_FAILED,
    STEP_TIMEOUT,
    RADIO_REJECTED
}

data class SwrPoint(
    val index: Int,
    val frequencyHz: Long,
    val rawSwr: Int,
    val swr: Float
)

data class SwrRadioSnapshot(
    val frequencyHz: Long,
    val modeState: VfoModeState,
    val rfPowerRaw: Int
)

/**
 * 中国 / Region 3 业余频段一键 SWR 扫频预设（严格均匀覆盖起止边界）。
 */
enum class AmateurBandSweepPreset(
    val id: String,
    val label: String,
    val startHz: Long,
    val endHz: Long,
    val stepHz: Long,
    val pointCount: Int
) {
    BAND_70CM("70cm", "70cm", 430_000_000L, 440_000_000L, 500_000L, 21),
    BAND_2M("2m", "2m", 144_000_000L, 148_000_000L, 250_000L, 17),
    BAND_6M("6m", "6m", 50_000_000L, 54_000_000L, 250_000L, 17),
    BAND_10M("10m", "10m", 28_000_000L, 29_700_000L, 100_000L, 18),
    BAND_15M("15m", "15m", 21_000_000L, 21_450_000L, 50_000L, 10),
    BAND_20M("20m", "20m", 14_000_000L, 14_350_000L, 25_000L, 15),
    BAND_40M("40m", "40m", 7_000_000L, 7_200_000L, 20_000L, 11);

    val centerHz: Long
        get() = (startHz + endHz) / 2L

    fun buildFrequencies(): List<Long> =
        List(pointCount) { idx -> startHz + idx * stepHz }
}

data class SwrSweepConfig(
    val centerFrequencyHz: Long,
    val stepHz: Long,
    val pointCount: Int = DEFAULT_POINT_COUNT,
    val txPowerPercent: Int = DEFAULT_TX_POWER_PERCENT,
    val pulseDurationMs: Long = DEFAULT_PULSE_DURATION_MS,
    val swrReadTimeoutMs: Long = DEFAULT_SWR_READ_TIMEOUT_MS,
    val postTxCooldownMs: Long = DEFAULT_POST_TX_COOLDOWN_MS,
    val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    val stepTimeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
    val bandPreset: AmateurBandSweepPreset? = null
) {
    init {
        require(centerFrequencyHz > 0L) { "centerFrequencyHz must be positive: $centerFrequencyHz" }
        require(stepHz > 0L) { "stepHz must be positive: $stepHz" }
        require(pointCount in MIN_POINT_COUNT..MAX_POINT_COUNT) {
            "pointCount must be in $MIN_POINT_COUNT..$MAX_POINT_COUNT: $pointCount"
        }
        require(txPowerPercent in 1..HARD_MAX_POWER_PERCENT) {
            "txPowerPercent must be in 1..$HARD_MAX_POWER_PERCENT: $txPowerPercent"
        }
        require(pulseDurationMs in MIN_PULSE_DURATION_MS..MAX_PULSE_DURATION_MS) {
            "pulseDurationMs must be in $MIN_PULSE_DURATION_MS..$MAX_PULSE_DURATION_MS: $pulseDurationMs"
        }
        require(swrReadTimeoutMs > 0L) { "swrReadTimeoutMs must be positive: $swrReadTimeoutMs" }
        require(postTxCooldownMs >= 0L) { "postTxCooldownMs must be non-negative: $postTxCooldownMs" }
        require(settleDelayMs >= 0L) { "settleDelayMs must be non-negative: $settleDelayMs" }
        require(stepTimeoutMs >= pulseDurationMs) { "stepTimeoutMs must be >= pulseDurationMs" }
    }

    val txPowerRaw: Int
        get() = ((txPowerPercent * 255) / 100).coerceIn(1, HARD_MAX_POWER_RAW)

    fun buildFrequencies(): List<Long> {
        bandPreset?.let { return it.buildFrequencies() }
        val half = pointCount / 2
        val startFreq = centerFrequencyHz - half * stepHz
        require(startFreq > 0L) { "sweep start frequency must be positive: $startFreq" }
        return List(pointCount) { idx -> startFreq + idx * stepHz }
    }

    companion object {
        const val MIN_POINT_COUNT = 3
        const val MAX_POINT_COUNT = 31
        const val DEFAULT_POINT_COUNT = 11

        /** 硬功率上限：默认 10%（约 1W，与原厂 SWR GRAPH 检波精度一致），硬上限 <= 10%（raw = 25）。 */
        const val DEFAULT_TX_POWER_PERCENT = 10
        const val HARD_MAX_POWER_PERCENT = 10
        const val HARD_MAX_POWER_RAW = 25

        const val MIN_PULSE_DURATION_MS = 50L
        const val MAX_PULSE_DURATION_MS = 300L
        /** 极限短脉冲护机：起发稳定 100ms + 0x15 0x12 查询超时 100ms + 停发后 50ms 冷却间隙。 */
        const val DEFAULT_PULSE_DURATION_MS = 100L
        const val DEFAULT_SWR_READ_TIMEOUT_MS = 100L
        const val DEFAULT_POST_TX_COOLDOWN_MS = 50L
        const val DEFAULT_SETTLE_DELAY_MS = 30L
        const val DEFAULT_STEP_TIMEOUT_MS = 1_500L
    }
}

data class SwrSweepState(
    val status: SwrSweepStatus = SwrSweepStatus.IDLE,
    val totalPoints: Int = 0,
    val completedPoints: Int = 0,
    val currentFrequencyHz: Long? = null,
    val points: List<SwrPoint> = emptyList(),
    val bestPoint: SwrPoint? = null,
    val snapshot: SwrRadioSnapshot? = null,
    val restored: Boolean = false,
    val abortReason: SwrAbortReason? = null,
    val bandPreset: AmateurBandSweepPreset? = null
)

/**
 * SWR 扫频所需的电台控制抽象。
 *
 * `setPtt(false)` 对应 CI-V `0x1C 0x00 0x00`。
 */
interface SwrRadioPort {
    suspend fun readFrequency(): Long?
    suspend fun readVfoMode(): VfoModeState?
    suspend fun readRfPowerRaw(): Int?

    suspend fun setFrequency(hz: Long): Boolean
    suspend fun setMode(mode: Mode, data: Boolean, filter: FilterSlot): Boolean
    suspend fun setRfPowerRaw(raw: Int): Boolean
    suspend fun setPtt(on: Boolean): Boolean
    suspend fun readSwrRaw(timeoutMs: Long = SwrSweepConfig.DEFAULT_SWR_READ_TIMEOUT_MS): Int?
}

/**
 * 便携天线 SWR 扫频状态机。
 *
 * 强制 RF 安全门禁：
 * 1. 扫频前强制快照原频率、原模式、原发射功率，任一项失败绝不起发；
 * 2. 强制切换为连续载波模式（FM, data=false）与低功率上限（<= 10%，raw <= 25）；
 * 3. 逐点短发脉冲（默认 200 ms）读 0x15 0x12 后立即停发；
 * 4. 无论正常完成、手动取消、超时还是断连，在 NonCancellable 收尾中强制发送停发命令 (1C 00 00) 并还原原状态。
 */
class SwrSweepEngine(
    private val port: SwrRadioPort,
    private val scope: CoroutineScope
) {
    private val lock = Any()
    private val aborted = AtomicBoolean(false)
    private var sweepJob: Job? = null
    private var connected = true

    private val _state = MutableStateFlow(SwrSweepState())
    val state: StateFlow<SwrSweepState> = _state.asStateFlow()

    fun setLinkConnected(isConnected: Boolean) {
        synchronized(lock) {
            connected = isConnected
        }
        if (!isConnected) {
            onConnectionLost()
        }
    }

    fun start(config: SwrSweepConfig): Boolean {
        val frequencies = config.buildFrequencies()
        synchronized(lock) {
            if (!connected) {
                _state.value = SwrSweepState(
                    status = SwrSweepStatus.ABORTED,
                    totalPoints = frequencies.size,
                    abortReason = SwrAbortReason.LINK_LOST
                )
                return false
            }
            if (sweepJob?.isActive == true) {
                return false
            }

            aborted.set(false)
            _state.value = SwrSweepState(
                status = SwrSweepStatus.PREPARING,
                totalPoints = frequencies.size,
                bandPreset = config.bandPreset
            )
            sweepJob = scope.launch {
                runSweep(config, frequencies)
            }
            return true
        }
    }

    fun cancel() {
        abortInternal(SwrAbortReason.USER_CANCELLED)
    }

    fun onConnectionLost() {
        synchronized(lock) {
            connected = false
        }
        abortInternal(SwrAbortReason.LINK_LOST)
    }

    private fun abortInternal(reason: SwrAbortReason) {
        synchronized(lock) {
            aborted.set(true)
            val currentStatus = _state.value.status
            if (currentStatus == SwrSweepStatus.PREPARING || currentStatus == SwrSweepStatus.SWEEPING) {
                _state.value = _state.value.copy(abortReason = reason)
            }
            sweepJob?.cancel()
        }
    }

    private suspend fun runSweep(config: SwrSweepConfig, frequencies: List<Long>) {
        var snapshot: SwrRadioSnapshot? = null
        var enteredTxOrModifiedRadio = false
        var failureReason: SwrAbortReason? = null
        val collected = ArrayList<SwrPoint>(frequencies.size)

        try {
            // 1. 强制快照原频率、原模式、原发射功率
            val origFreq = port.readFrequency()
            val origMode = port.readVfoMode()
            val origPower = port.readRfPowerRaw()
            if (origFreq == null || origMode == null || origPower == null) {
                failureReason = SwrAbortReason.SNAPSHOT_FAILED
                return
            }
            snapshot = SwrRadioSnapshot(origFreq, origMode, origPower)
            _state.value = _state.value.copy(snapshot = snapshot)

            if (aborted.get()) {
                failureReason = _state.value.abortReason ?: SwrAbortReason.USER_CANCELLED
                return
            }

            // 2. 强制切换 FM + 低功率（<= 10%, raw <= 25）
            enteredTxOrModifiedRadio = true
            val safePowerRaw = config.txPowerRaw.coerceAtMost(SwrSweepConfig.HARD_MAX_POWER_RAW)
            val modeOk = port.setMode(Mode.FM, data = false, filter = FilterSlot.FIL1)
            val powerOk = port.setRfPowerRaw(safePowerRaw)
            if (!modeOk || !powerOk) {
                failureReason = SwrAbortReason.SETUP_FAILED
                return
            }

            _state.value = _state.value.copy(status = SwrSweepStatus.SWEEPING)

            // 3. 逐点短发脉冲测 SWR
            for ((index, freqHz) in frequencies.withIndex()) {
                if (aborted.get()) {
                    failureReason = _state.value.abortReason ?: SwrAbortReason.USER_CANCELLED
                    return
                }

                _state.value = _state.value.copy(currentFrequencyHz = freqHz)

                val pointResult = withTimeoutOrNull(config.stepTimeoutMs) {
                    if (!port.setFrequency(freqHz)) return@withTimeoutOrNull StepOutcome.Rejected
                    if (config.settleDelayMs > 0L) delay(config.settleDelayMs)
                    if (aborted.get()) return@withTimeoutOrNull StepOutcome.Aborted

                    if (!port.setPtt(true)) return@withTimeoutOrNull StepOutcome.Rejected
                    val rawSwr: Int? = try {
                        delay(config.pulseDurationMs)
                        withTimeoutOrNull(config.swrReadTimeoutMs) {
                            port.readSwrRaw(config.swrReadTimeoutMs)
                        }
                    } finally {
                        // 收到回包或超时后零等待立即下发 1C 00 00 停发
                        withContext(NonCancellable) {
                            port.setPtt(false)
                        }
                    }
                    if (rawSwr == null) return@withTimeoutOrNull StepOutcome.Rejected
                    val swrValue = MeterCalibration.valueOf(MeterId.SWR, rawSwr)
                    StepOutcome.Success(
                        SwrPoint(
                            index = index,
                            frequencyHz = freqHz,
                            rawSwr = rawSwr,
                            swr = swrValue
                        )
                    )
                }

                when (pointResult) {
                    is StepOutcome.Success -> {
                        collected.add(pointResult.point)
                        val best = collected.minByOrNull { it.swr }
                        _state.value = _state.value.copy(
                            completedPoints = collected.size,
                            points = collected.toList(),
                            bestPoint = best
                        )
                        // 停发后切下一频点前留 50ms 停发冷却间隙
                        if (config.postTxCooldownMs > 0L && index < frequencies.lastIndex && !aborted.get()) {
                            delay(config.postTxCooldownMs)
                        }
                    }
                    StepOutcome.Aborted -> {
                        failureReason = _state.value.abortReason ?: SwrAbortReason.USER_CANCELLED
                        return
                    }
                    StepOutcome.Rejected -> {
                        failureReason = SwrAbortReason.RADIO_REJECTED
                        return
                    }
                    null -> {
                        failureReason = SwrAbortReason.STEP_TIMEOUT
                        return
                    }
                }
            }
        } catch (_: CancellationException) {
            failureReason = _state.value.abortReason ?: SwrAbortReason.USER_CANCELLED
        } finally {
            // 4. 强制 RF 安全收尾：无论如何必须停发 (1C 00 00) 并还原原状态
            val restored = withContext(NonCancellable) {
                var allOk = true
                if (!port.setPtt(false)) {
                    allOk = false
                }
                if (enteredTxOrModifiedRadio && snapshot != null) {
                    _state.value = _state.value.copy(status = SwrSweepStatus.RESTORING)
                    if (!port.setRfPowerRaw(snapshot.rfPowerRaw)) allOk = false
                    if (!port.setMode(snapshot.modeState.mode, snapshot.modeState.data, snapshot.modeState.filter)) {
                        allOk = false
                    }
                    if (!port.setFrequency(snapshot.frequencyHz)) allOk = false
                }
                allOk
            }

            val finalAbort = failureReason ?: _state.value.abortReason
            val finalStatus = if (finalAbort == null && collected.size == frequencies.size) {
                SwrSweepStatus.COMPLETED
            } else {
                SwrSweepStatus.ABORTED
            }
            _state.value = _state.value.copy(
                status = finalStatus,
                currentFrequencyHz = null,
                restored = restored,
                abortReason = finalAbort
            )
        }
    }

    private sealed interface StepOutcome {
        data class Success(val point: SwrPoint) : StepOutcome
        data object Rejected : StepOutcome
        data object Aborted : StepOutcome
    }
}
