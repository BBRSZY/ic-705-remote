package com.ic705.protocol.scanner

import com.ic705.protocol.favorites.FavoriteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class ScannerStatus {
    IDLE,
    SCANNING,
    HOLDING
}

enum class ScannerStopReason {
    USER_STOP,
    PTT_PRESSED,
    MANUAL_FREQ_CHANGE,
    LINK_LOST,
    NO_SCAN_CHANNELS,
    TUNE_FAILED
}

/**
 * 自动扫频步进速度三档预设，适配 Wi-Fi 与蓝牙不同往返延迟。
 */
enum class ScanSpeedPreset(
    val id: String,
    val label: String,
    val settleWaitMs: Long,
    val pollIntervalMs: Long,
    val resumeDelayMs: Long,
    val useSMeterThreshold: Boolean = true,
    val squelchTimeoutMs: Long = 150L
) {
    TURBO("turbo", "极速", settleWaitMs = 60L, pollIntervalMs = 50L, resumeDelayMs = 2_500L, useSMeterThreshold = false, squelchTimeoutMs = 80L),
    FAST("fast", "快", settleWaitMs = 120L, pollIntervalMs = 60L, resumeDelayMs = 2_500L);

    fun toScannerConfig(
        sMeterThresholdRaw: Int = 40,
        useSquelchStatus: Boolean = true,
        useSMeterThreshold: Boolean = this.useSMeterThreshold
    ): ScannerConfig = ScannerConfig(
        dwellTimeMs = settleWaitMs,
        resumeDelayMs = resumeDelayMs,
        pollIntervalMs = pollIntervalMs,
        sMeterThresholdRaw = sMeterThresholdRaw,
        useSquelchStatus = useSquelchStatus,
        useSMeterThreshold = useSMeterThreshold,
        fastAdvanceOnClear = true,
        squelchTimeoutMs = squelchTimeoutMs
    )

    companion object {
        fun fromId(id: String?): ScanSpeedPreset =
            entries.firstOrNull { it.id == id } ?: TURBO
    }
}

data class ScannerConfig(
    val dwellTimeMs: Long = 180L,
    val resumeDelayMs: Long = 3_000L,
    val pollIntervalMs: Long = 80L,
    val sMeterThresholdRaw: Int = 40,
    val useSquelchStatus: Boolean = true,
    val useSMeterThreshold: Boolean = true,
    val fastAdvanceOnClear: Boolean = true,
    val squelchTimeoutMs: Long = 150L,
    val crossBandExtraWaitMs: Long = 60L,
    val crossBandThresholdHz: Long = 10_000_000L
) {
    init {
        require(dwellTimeMs > 0L) { "dwellTimeMs must be positive: $dwellTimeMs" }
        require(resumeDelayMs >= 0L) { "resumeDelayMs must be non-negative: $resumeDelayMs" }
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive: $pollIntervalMs" }
        require(sMeterThresholdRaw in 0..255) { "sMeterThresholdRaw must be in 0..255: $sMeterThresholdRaw" }
        require(useSquelchStatus || useSMeterThreshold) { "at least one signal detector must be enabled" }
        require(squelchTimeoutMs > 0L) { "squelchTimeoutMs must be positive: $squelchTimeoutMs" }
        require(crossBandExtraWaitMs >= 0L) { "crossBandExtraWaitMs must be non-negative: $crossBandExtraWaitMs" }
        require(crossBandThresholdHz > 0L) { "crossBandThresholdHz must be positive: $crossBandThresholdHz" }
    }
}

data class ScannerState(
    val status: ScannerStatus = ScannerStatus.IDLE,
    val currentChannel: FavoriteChannel? = null,
    val currentIndex: Int = -1,
    val totalEnabled: Int = 0,
    val squelchOpen: Boolean = false,
    val sMeterRaw: Int = 0,
    val stopReason: ScannerStopReason? = null
)

/**
 * 扫频状态机所需的电台控制抽象，便于在纯 JVM 单测与真机 CivLink 间无缝切换。
 */
interface ScannerRadioPort {
    suspend fun tuneToChannel(channel: FavoriteChannel): Boolean
    suspend fun readSquelchOpen(timeoutMs: Long = 150L): Boolean?
    suspend fun readSMeterRaw(): Int?
}

/**
 * 本地收藏夹自动扫频状态机（IDLE / SCANNING / HOLDING）。
 *
 * 提速机制：
 * - 切频后仅等待极短 PLL/静噪稳定时间（[ScannerConfig.dwellTimeMs]），立即主动查询静噪；
 * - 若静噪关闭且 S 表未超阈值（[ScannerConfig.fastAdvanceOnClear]），立刻推进至下一频点；
 * - 强制安全门禁：收到 PTT 按下、手动改频或断连事件时，立即终止扫描并回到 IDLE。
 */
class ChannelScannerEngine(
    private val port: ScannerRadioPort,
    private val scope: CoroutineScope,
    config: ScannerConfig = ScanSpeedPreset.TURBO.toScannerConfig(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val stateLock = Any()
    private val emergencyAborted = AtomicBoolean(false)

    @Volatile
    private var activeConfig: ScannerConfig = config

    private var scanJob: Job? = null
    private var pttActive = false
    private var connected = true

    /** 记录引擎最近一次主动调谐的频点，避免把自身切频回显误判为“手动改频”。 */
    @Volatile
    private var expectedFrequencyHz: Long? = null

    private val _state = MutableStateFlow(ScannerState())
    val state: StateFlow<ScannerState> = _state.asStateFlow()

    fun updateConfig(newConfig: ScannerConfig) {
        activeConfig = newConfig
    }

    fun setLinkConnected(isConnected: Boolean) {
        synchronized(stateLock) {
            connected = isConnected
        }
        if (!isConnected) {
            onConnectionLost()
        }
    }

    fun start(channels: List<FavoriteChannel>): Boolean {
        val enabled = channels.filter { it.scanEnabled }
        synchronized(stateLock) {
            if (pttActive) {
                _state.value = ScannerState(
                    status = ScannerStatus.IDLE,
                    stopReason = ScannerStopReason.PTT_PRESSED
                )
                return false
            }
            if (!connected) {
                _state.value = ScannerState(
                    status = ScannerStatus.IDLE,
                    stopReason = ScannerStopReason.LINK_LOST
                )
                return false
            }
            if (enabled.isEmpty()) {
                _state.value = ScannerState(
                    status = ScannerStatus.IDLE,
                    stopReason = ScannerStopReason.NO_SCAN_CHANNELS
                )
                return false
            }

            scanJob?.cancel()
            emergencyAborted.set(false)
            expectedFrequencyHz = null
            _state.value = ScannerState(
                status = ScannerStatus.SCANNING,
                currentChannel = enabled.first(),
                currentIndex = 0,
                totalEnabled = enabled.size,
                stopReason = null
            )

            val job = scope.launch {
                runScanLoop(enabled)
            }
            scanJob = job
            return true
        }
    }

    fun stop() {
        abortInternal(ScannerStopReason.USER_STOP)
    }

    /** 急停门禁 1：PTT 按下立即终止扫描。 */
    fun onPttPressed() {
        synchronized(stateLock) {
            pttActive = true
        }
        abortInternal(ScannerStopReason.PTT_PRESSED)
    }

    fun onPttReleased() {
        synchronized(stateLock) {
            pttActive = false
        }
    }

    /** 急停门禁 2：手动改频立即终止扫描（若与引擎当前目标频点一致则视为切频回显，不误杀）。 */
    fun onManualFrequencyChanged(newFrequencyHz: Long) {
        val active = synchronized(stateLock) {
            _state.value.status != ScannerStatus.IDLE
        }
        if (!active) return
        if (expectedFrequencyHz == newFrequencyHz) return
        abortInternal(ScannerStopReason.MANUAL_FREQ_CHANGE)
    }

    /** 急停门禁 3：链路断开立即终止扫描。 */
    fun onConnectionLost() {
        synchronized(stateLock) {
            connected = false
        }
        abortInternal(ScannerStopReason.LINK_LOST)
    }

    private fun abortInternal(reason: ScannerStopReason) {
        synchronized(stateLock) {
            emergencyAborted.set(true)
            expectedFrequencyHz = null
            scanJob?.cancel()
            scanJob = null
            if (_state.value.status != ScannerStatus.IDLE || _state.value.stopReason == null) {
                _state.value = _state.value.copy(
                    status = ScannerStatus.IDLE,
                    stopReason = reason
                )
            }
        }
    }

    private suspend fun runScanLoop(enabled: List<FavoriteChannel>) {
        var index = 0
        var previousChannel: FavoriteChannel? = null
        try {
            while (!emergencyAborted.get()) {
                val cfg = activeConfig
                val channel = enabled[index]
                expectedFrequencyHz = channel.frequencyHz
                _state.value = _state.value.copy(
                    status = ScannerStatus.SCANNING,
                    currentChannel = channel,
                    currentIndex = index,
                    totalEnabled = enabled.size,
                    squelchOpen = false,
                    sMeterRaw = 0
                )

                val tuned = port.tuneToChannel(channel)
                if (emergencyAborted.get()) break
                if (!tuned) {
                    abortInternal(ScannerStopReason.TUNE_FAILED)
                    break
                }

                // 跨波段（> 10 MHz）或模式变化时，额外补 60ms 等待电台内部继电器/滤波器稳定
                val needsRelayWait = previousChannel != null && (
                    kotlin.math.abs(channel.frequencyHz - previousChannel.frequencyHz) > cfg.crossBandThresholdHz ||
                        channel.mode != previousChannel.mode
                    )
                val waitMs = cfg.dwellTimeMs + if (needsRelayWait) cfg.crossBandExtraWaitMs else 0L
                delay(waitMs)
                if (emergencyAborted.get()) break

                previousChannel = channel

                var signalDetected = sampleSignal(cfg).detected
                if (!signalDetected && !cfg.fastAdvanceOnClear) {
                    val dwellEndMs = clock() + cfg.dwellTimeMs
                    while (!emergencyAborted.get() && clock() < dwellEndMs) {
                        delay(cfg.pollIntervalMs)
                        if (emergencyAborted.get()) break
                        if (sampleSignal(cfg).detected) {
                            signalDetected = true
                            break
                        }
                    }
                }

                if (emergencyAborted.get()) break

                if (signalDetected) {
                    holdUntilSignalGone(channel, index, enabled.size)
                }

                if (emergencyAborted.get()) break
                index = (index + 1) % enabled.size
            }
        } catch (_: CancellationException) {
            // 正常取消或急停取消
        }
    }

    private suspend fun holdUntilSignalGone(
        channel: FavoriteChannel,
        index: Int,
        totalEnabled: Int
    ) {
        _state.value = _state.value.copy(
            status = ScannerStatus.HOLDING,
            currentChannel = channel,
            currentIndex = index,
            totalEnabled = totalEnabled
        )

        var signalLostSinceMs: Long? = null
        while (!emergencyAborted.get()) {
            val cfg = activeConfig
            val sample = sampleSignal(cfg)
            if (emergencyAborted.get()) break

            val now = clock()
            if (sample.detected) {
                signalLostSinceMs = null
            } else {
                val lostAt = signalLostSinceMs ?: now.also { signalLostSinceMs = it }
                if (now - lostAt >= cfg.resumeDelayMs) {
                    return
                }
            }
            delay(cfg.pollIntervalMs)
        }
    }

    private data class SignalSample(val detected: Boolean)

    private suspend fun sampleSignal(activeConfig: ScannerConfig): SignalSample {
        val squelch = if (activeConfig.useSquelchStatus) {
            port.readSquelchOpen(activeConfig.squelchTimeoutMs) ?: false
        } else {
            false
        }
        if (emergencyAborted.get()) return SignalSample(false)

        val bySquelch = activeConfig.useSquelchStatus && squelch
        // 静噪已打开时直接判定有信号，无需再多发一次 S 表查询
        val sMeter = if (!bySquelch && activeConfig.useSMeterThreshold) {
            port.readSMeterRaw() ?: 0
        } else {
            0
        }
        if (emergencyAborted.get()) return SignalSample(false)

        val byMeter = activeConfig.useSMeterThreshold && sMeter >= activeConfig.sMeterThresholdRaw
        val detected = bySquelch || byMeter

        _state.value = _state.value.copy(
            squelchOpen = squelch,
            sMeterRaw = sMeter
        )
        return SignalSample(detected)
    }
}
