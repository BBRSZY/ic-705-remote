package com.ic705.protocol.scanner

import com.ic705.protocol.civ.DeltaFSpan
import com.ic705.protocol.scope.SpectrumPeakDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

enum class DeltaFScanStatus {
    IDLE,
    CHECK_PRECONDITION,
    SCANNING,
    HIT_HOLD,
    STOPPING
}

enum class DeltaFStopReason(val message: String) {
    USER_STOP("已停止 ∂F 扫频"),
    PRECONDITION_MEMO_MODE("存储模式下不支持 ∂F 扫频，请先切回 VFO 模式"),
    PRECONDITION_SPLIT_ON("异频（SPLIT）开启状态下不支持 ∂F 扫频，请先关闭 SPLIT"),
    PRECONDITION_SQL_OPEN("当前静噪已常开（15 01=01），请先调高 SQL 静噪门限后再启动 ∂F 扫频"),
    PRECONDITION_COMMAND_REJECTED("电台拒绝了 ∂F 扫描指令（FA/超时），请检查当前模式是否支持"),
    PTT_PRESSED("发射触发，已急停 ∂F 扫频"),
    LINK_LOST("连接中断，已停止 ∂F 扫频"),
    SCAN_ERROR("∂F 扫频过程发生通信异常")
}

data class DeltaFHit(
    val frequencyHz: Long,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val hitCount: Int = 1
)

data class DeltaFScanConfig(
    val span: DeltaFSpan = DeltaFSpan.SPAN_50K,
    val fineStep: Boolean = false,
    val scanResume: Boolean = true,
    val checkToneSquelch: Boolean = false,
    val pollIntervalMs: Long = 100L,
    val squelchTimeoutMs: Long = 180L,
    val freqReadTimeoutMs: Long = 220L,
    val dedupToleranceHz: Long = 500L
) {
    init {
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive: $pollIntervalMs" }
        require(squelchTimeoutMs > 0L) { "squelchTimeoutMs must be positive: $squelchTimeoutMs" }
        require(freqReadTimeoutMs > 0L) { "freqReadTimeoutMs must be positive: $freqReadTimeoutMs" }
        require(dedupToleranceHz >= 0L) { "dedupToleranceHz must be non-negative: $dedupToleranceHz" }
    }
}

data class DeltaFScanState(
    val status: DeltaFScanStatus = DeltaFScanStatus.IDLE,
    val span: DeltaFSpan = DeltaFSpan.SPAN_50K,
    val fineStep: Boolean = false,
    val scanResume: Boolean = true,
    val centerFrequencyHz: Long? = null,
    val currentFrequencyHz: Long? = null,
    val squelchOpen: Boolean = false,
    val toneSquelchOpen: Boolean = false,
    val hits: List<DeltaFHit> = emptyList(),
    val stopReason: DeltaFStopReason? = null
)

/**
 * 硬件 ∂F 扫描状态机对电台端口的纯协议抽象，便于 JVM 单测与真机 CivLink 复用。
 */
interface DeltaFScanRadioPort {
    suspend fun isMemoryMode(): Boolean
    suspend fun isSplitEnabled(): Boolean
    suspend fun readNoiseSquelchOpen(timeoutMs: Long = 180L): Boolean?
    suspend fun readToneSquelchOpen(timeoutMs: Long = 180L): Boolean?
    suspend fun setDeltaFSpan(span: DeltaFSpan): Boolean
    suspend fun setScanResume(on: Boolean): Boolean
    suspend fun startDeltaFScan(fine: Boolean): Boolean
    suspend fun cancelDeltaFScan(): Boolean
    suspend fun readCurrentFrequencyHz(timeoutMs: Long = 220L): Long?
}

/**
 * 硬件级 ∂F（差频）周边快扫状态机：
 * `IDLE → CHECK_PRECONDITION → SCANNING → HIT_HOLD → STOPPING → IDLE`
 *
 * 核心安全规则：
 * 1. 启动前拦截 MEMO 模式、SPLIT 开启以及 `15 01 == 01`（SSB/CW 静噪常开，防秒停/假命中）。
 * 2. 检测到停台（`15 01` 开）时，主动发 `0x03` 回读真实频点并按 [DeltaFScanConfig.dedupToleranceHz] 去重暂存。
 * 3. 任何退出、异常、PTT 或断连路径均在 `NonCancellable` 上下文中补发 `0E 00` 急停。
 */
class DeltaFScanEngine(
    private val port: DeltaFScanRadioPort,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val stopRequested = AtomicBoolean(false)

    private var scanJob: Job? = null
    private var pttActive = false
    private var connected = true

    @Volatile
    private var lastTransceiveHz: Long? = null

    private val _state = MutableStateFlow(DeltaFScanState())
    val state: StateFlow<DeltaFScanState> = _state.asStateFlow()

    fun setLinkConnected(isConnected: Boolean) {
        synchronized(lock) {
            connected = isConnected
        }
        if (!isConnected) {
            stop(DeltaFStopReason.LINK_LOST)
        }
    }

    fun onPttPressed() {
        synchronized(lock) {
            pttActive = true
        }
        stop(DeltaFStopReason.PTT_PRESSED)
    }

    fun onPttReleased() {
        synchronized(lock) {
            pttActive = false
        }
    }

    fun onTransceiveFrequency(hz: Long) {
        lastTransceiveHz = hz
    }

    fun clearHits() {
        synchronized(lock) {
            _state.value = _state.value.copy(hits = emptyList())
        }
    }

    fun start(config: DeltaFScanConfig = DeltaFScanConfig()): Boolean {
        synchronized(lock) {
            if (pttActive) {
                _state.value = _state.value.copy(
                    status = DeltaFScanStatus.IDLE,
                    stopReason = DeltaFStopReason.PTT_PRESSED
                )
                return false
            }
            if (!connected) {
                _state.value = _state.value.copy(
                    status = DeltaFScanStatus.IDLE,
                    stopReason = DeltaFStopReason.LINK_LOST
                )
                return false
            }
            scanJob?.cancel()
            stopRequested.set(false)
            lastTransceiveHz = null
            _state.value = DeltaFScanState(
                status = DeltaFScanStatus.CHECK_PRECONDITION,
                span = config.span,
                fineStep = config.fineStep,
                scanResume = config.scanResume,
                hits = _state.value.hits,
                stopReason = null
            )
            scanJob = scope.launch {
                runScan(config)
            }
            return true
        }
    }

    fun stop(reason: DeltaFStopReason = DeltaFStopReason.USER_STOP) {
        val jobToCancel: Job?
        synchronized(lock) {
            val cur = _state.value.status
            if (cur == DeltaFScanStatus.IDLE && scanJob == null) {
                return
            }
            stopRequested.set(true)
            jobToCancel = scanJob
            scanJob = null
            _state.value = _state.value.copy(
                status = DeltaFScanStatus.STOPPING,
                stopReason = reason
            )
        }
        jobToCancel?.cancel()
        if (jobToCancel == null) {
            // 若在启动前或异常态被调用，仍确保回到 IDLE
            scope.launch {
                withContext(NonCancellable) {
                    runCatching { port.cancelDeltaFScan() }
                }
                finishToIdle(reason)
            }
        }
    }

    private suspend fun runScan(config: DeltaFScanConfig) {
        var finalReason: DeltaFStopReason = DeltaFStopReason.USER_STOP
        var hardwareScanStarted = false
        try {
            // 1. 前置门禁检查
            if (port.isMemoryMode()) {
                finalReason = DeltaFStopReason.PRECONDITION_MEMO_MODE
                return
            }
            if (port.isSplitEnabled()) {
                finalReason = DeltaFStopReason.PRECONDITION_SPLIT_ON
                return
            }
            val initialSql = port.readNoiseSquelchOpen(config.squelchTimeoutMs)
            if (initialSql == null) {
                finalReason = DeltaFStopReason.SCAN_ERROR
                return
            }
            if (initialSql) {
                finalReason = DeltaFStopReason.PRECONDITION_SQL_OPEN
                return
            }

            val centerHz = port.readCurrentFrequencyHz(config.freqReadTimeoutMs)
            _state.value = _state.value.copy(centerFrequencyHz = centerHz, currentFrequencyHz = centerHz)

            // 2. 下发跨度、恢复策略与启动指令
            if (!port.setDeltaFSpan(config.span) ||
                !port.setScanResume(config.scanResume) ||
                !port.startDeltaFScan(config.fineStep)
            ) {
                finalReason = DeltaFStopReason.PRECONDITION_COMMAND_REJECTED
                return
            }
            hardwareScanStarted = true
            _state.value = _state.value.copy(status = DeltaFScanStatus.SCANNING)

            // 3. 扫频轮询循环
            while (scope.isActive && !stopRequested.get()) {
                val sqlOpen = port.readNoiseSquelchOpen(config.squelchTimeoutMs)
                if (sqlOpen == null) {
                    delay(config.pollIntervalMs)
                    continue
                }

                val toneOpen = if (config.checkToneSquelch) {
                    port.readToneSquelchOpen(config.squelchTimeoutMs) ?: false
                } else {
                    false
                }

                if (sqlOpen) {
                    // 命中停台：主动 0x03 回读权威频点，若超时则退回最新 0x00 帧
                    val hitHz = port.readCurrentFrequencyHz(config.freqReadTimeoutMs) ?: lastTransceiveHz
                    val now = clock()
                    val updatedHits = if (hitHz != null) {
                        recordHit(_state.value.hits, hitHz, now, config.dedupToleranceHz)
                    } else {
                        _state.value.hits
                    }
                    _state.value = _state.value.copy(
                        status = DeltaFScanStatus.HIT_HOLD,
                        currentFrequencyHz = hitHz ?: _state.value.currentFrequencyHz,
                        squelchOpen = true,
                        toneSquelchOpen = toneOpen,
                        hits = updatedHits
                    )
                } else {
                    _state.value = _state.value.copy(
                        status = DeltaFScanStatus.SCANNING,
                        squelchOpen = false,
                        toneSquelchOpen = toneOpen
                    )
                }

                delay(config.pollIntervalMs)
            }
        } catch (ce: CancellationException) {
            finalReason = _state.value.stopReason ?: DeltaFStopReason.USER_STOP
            throw ce
        } catch (_: Throwable) {
            finalReason = DeltaFStopReason.SCAN_ERROR
        } finally {
            if (hardwareScanStarted) {
                withContext(NonCancellable) {
                    runCatching { port.cancelDeltaFScan() }
                }
            }
            val resolvedReason = _state.value.stopReason ?: finalReason
            finishToIdle(resolvedReason)
        }
    }

    private fun finishToIdle(reason: DeltaFStopReason) {
        synchronized(lock) {
            scanJob = null
            stopRequested.set(false)
            _state.value = _state.value.copy(
                status = DeltaFScanStatus.IDLE,
                squelchOpen = false,
                toneSquelchOpen = false,
                stopReason = reason
            )
        }
    }

    companion object {
        internal fun recordHit(
            existing: List<DeltaFHit>,
            freqHz: Long,
            nowMs: Long,
            toleranceHz: Long
        ): List<DeltaFHit> {
            val qFreq = SpectrumPeakDetector.quantizeFreqHz(freqHz)
            val idx = existing.indexOfFirst { kotlin.math.abs(it.frequencyHz - qFreq) <= toleranceHz }
            if (idx < 0) {
                return existing + DeltaFHit(
                    frequencyHz = qFreq,
                    firstSeenMs = nowMs,
                    lastSeenMs = nowMs,
                    hitCount = 1
                )
            }
            val old = existing[idx]
            val mutable = existing.toMutableList()
            mutable[idx] = old.copy(
                lastSeenMs = nowMs,
                hitCount = old.hitCount + 1
            )
            return mutable
        }
    }
}
