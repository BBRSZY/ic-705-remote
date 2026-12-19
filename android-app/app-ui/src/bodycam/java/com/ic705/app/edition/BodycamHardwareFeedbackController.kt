package com.ic705.app.edition

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import com.ic705.app.RadioSessionCoordinator
import com.ic705.app.RadioUiState
import com.ic705.audio.HalfDuplexAudioEngine
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.state.TxAbortReason
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * DSJ-HECH1A1 三色 LED 灯色映射（对应 /sys/class/leds/{red,green,blue}/brightness）。
 */
enum class BodycamLedColor(val red: Int, val green: Int, val blue: Int) {
    OFF(0, 0, 0),
    TX_RED(120, 0, 0),
    RX_GREEN(0, 80, 0),
    STANDBY_BLUE(0, 0, 45),
    ALARM_RED(200, 0, 0)
}

interface AlarmVibrator {
    fun vibrateAlarmThreeTimes()
}

class AndroidAlarmVibrator(context: Context) : AlarmVibrator {
    private val vibrator: Vibrator? =
        context.applicationContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    @Suppress("DEPRECATION")
    override fun vibrateAlarmThreeTimes() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val pattern = longArrayOf(0L, 110L, 120L, 110L, 120L, 110L)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                vib.vibrate(pattern, -1)
            }
        } catch (_: Throwable) {
            // 忽略特定 ROM 权限异常
        }
    }
}

/**
 * 执法仪 R1 硬件盲操 LED 与异常震动控制器：
 * - 发射中：红灯常亮，不震动；
 * - 电台收到信号（带 500ms 释放防抖保持）：绿灯常亮；
 * - 连接待机：蓝灯常亮；
 * - 断开连接或关闭开关：三灯全灭；
 * - 意外断线 / TOT 超时 / 未确认停发告警 / 音频异常：红灯快闪 3 次 + 3 次震动。
 */
class BodycamHardwareFeedbackController(
    private val shell: RootShellExecutor,
    private val vibrator: AlarmVibrator,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val stateLock = Any()

    @Volatile
    private var ledEnabled: Boolean = true

    @Volatile
    private var alarmVibrateEnabled: Boolean = true

    @Volatile
    private var latestState: RadioUiState = RadioUiState()

    private var prevLinkState: LinkState? = null
    private var prevTxState: TxState? = null
    private var prevOffUnconfirmedAlarm: Boolean = false
    private var prevAudioError: String? = null

    private var lastRxActiveAtMs: Long = Long.MIN_VALUE
    private var lastAlarmTriggeredAtMs: Long = Long.MIN_VALUE

    private var currentLedColor: BodycamLedColor? = null
    private var collectJob: Job? = null
    private var rxHoldReleaseJob: Job? = null
    private var alarmAnimJob: Job? = null

    fun setOptions(ledFeedbackEnabled: Boolean, alarmVibrateEnabled: Boolean) {
        val currentState = synchronized(stateLock) {
            this.ledEnabled = ledFeedbackEnabled
            this.alarmVibrateEnabled = alarmVibrateEnabled
            if (!ledFeedbackEnabled) {
                alarmAnimJob?.cancel()
                alarmAnimJob = null
            }
            latestState
        }
        val target = resolveSteadyLedColor(currentState, clockMs())
        scope.launch(ioDispatcher) {
            applySteadyColor(target)
        }
    }

    fun start(coordinator: RadioSessionCoordinator) {
        if (collectJob != null) return
        collectJob = scope.launch {
            coordinator.uiState.collect { state ->
                onStateObserved(state)
            }
        }
    }

    fun shutdown() {
        synchronized(stateLock) {
            collectJob?.cancel()
            collectJob = null
            rxHoldReleaseJob?.cancel()
            rxHoldReleaseJob = null
            alarmAnimJob?.cancel()
            alarmAnimJob = null
        }
        writeLedColor(BodycamLedColor.OFF)
        currentLedColor = BodycamLedColor.OFF
        shell.close()
    }

    /**
     * 演示：待机蓝灯 → 收信绿灯 → 发射红灯（不震动）→ 异常红灯快闪 3 次 + 3 次震动 → 恢复真实稳态。
     */
    fun runSelfTest() {
        scope.launch(ioDispatcher) {
            synchronized(stateLock) {
                alarmAnimJob?.cancel()
                alarmAnimJob = null
            }
            writeLedColor(BodycamLedColor.STANDBY_BLUE)
            delay(500L)
            writeLedColor(BodycamLedColor.RX_GREEN)
            delay(500L)
            writeLedColor(BodycamLedColor.TX_RED)
            delay(500L)
            playAlarmSequenceLocked(triggerVibrate = alarmVibrateEnabled, triggerLed = ledEnabled)
            val restore = synchronized(stateLock) {
                resolveSteadyLedColor(latestState, clockMs())
            }
            applySteadyColor(restore, force = true)
        }
    }

    internal fun onStateObserved(state: RadioUiState) {
        val now = clockMs()
        var triggerAlarm = false
        var scheduleHoldReleaseDelayMs: Long? = null
        val steadyColor: BodycamLedColor

        synchronized(stateLock) {
            latestState = state
            if (isRawRxSignalActive(state)) {
                lastRxActiveAtMs = now
                rxHoldReleaseJob?.cancel()
                rxHoldReleaseJob = null
            } else if (
                state.linkState == LinkState.READY &&
                state.txState !is TxState.Transmitting &&
                lastRxActiveAtMs != Long.MIN_VALUE
            ) {
                val remaining = RX_SIGNAL_HOLD_MS - (now - lastRxActiveAtMs)
                if (remaining > 0L && rxHoldReleaseJob == null) {
                    scheduleHoldReleaseDelayMs = remaining
                }
            }

            if (detectAlarmEdgeLocked(state)) {
                if (lastAlarmTriggeredAtMs == Long.MIN_VALUE || now - lastAlarmTriggeredAtMs >= ALARM_COOLDOWN_MS) {
                    lastAlarmTriggeredAtMs = now
                    triggerAlarm = true
                }
            }

            prevLinkState = state.linkState
            prevTxState = state.txState
            prevOffUnconfirmedAlarm = state.offUnconfirmedAlarm
            prevAudioError = state.audioError

            steadyColor = resolveSteadyLedColorLocked(state, now)
        }

        if (scheduleHoldReleaseDelayMs != null) {
            val waitMs = scheduleHoldReleaseDelayMs!!
            val job = scope.launch {
                delay(waitMs + 10L)
                val nextSteady = synchronized(stateLock) {
                    rxHoldReleaseJob = null
                    resolveSteadyLedColorLocked(latestState, clockMs())
                }
                scope.launch(ioDispatcher) {
                    applySteadyColor(nextSteady)
                }
            }
            synchronized(stateLock) {
                rxHoldReleaseJob?.cancel()
                rxHoldReleaseJob = job
            }
        }

        if (triggerAlarm) {
            launchAlarmSequence()
        } else {
            val isAlarmPlaying = synchronized(stateLock) { alarmAnimJob?.isActive == true }
            if (!isAlarmPlaying) {
                scope.launch(ioDispatcher) {
                    applySteadyColor(steadyColor)
                }
            }
        }
    }

    internal fun resolveSteadyLedColor(state: RadioUiState, nowMs: Long): BodycamLedColor =
        synchronized(stateLock) { resolveSteadyLedColorLocked(state, nowMs) }

    private fun resolveSteadyLedColorLocked(state: RadioUiState, nowMs: Long): BodycamLedColor {
        if (!ledEnabled) return BodycamLedColor.OFF
        if (state.txState is TxState.Transmitting) {
            return BodycamLedColor.TX_RED
        }
        if (state.linkState != LinkState.READY) {
            return BodycamLedColor.OFF
        }
        val rxActive = isRawRxSignalActive(state) ||
            (lastRxActiveAtMs != Long.MIN_VALUE && nowMs - lastRxActiveAtMs < RX_SIGNAL_HOLD_MS)
        return if (rxActive) BodycamLedColor.RX_GREEN else BodycamLedColor.STANDBY_BLUE
    }

    private fun isRawRxSignalActive(state: RadioUiState): Boolean {
        if (state.linkState != LinkState.READY || state.txState is TxState.Transmitting) {
            return false
        }
        if (state.capabilities.audio) {
            return state.audioStats.rxPeak >= HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD
        }
        // 蓝牙SPP仅控制模式无音频流，当用户开启多用表时依据 S 表判断收信信号
        return state.showMeters && (state.meters[MeterId.S_METER]?.raw ?: 0) > 0
    }

    private fun detectAlarmEdgeLocked(state: RadioUiState): Boolean {
        val linkDropped = prevLinkState == LinkState.READY &&
            (state.linkState == LinkState.RECONNECTING || state.linkState == LinkState.FAILED)
        val offAlarmRaised = !prevOffUnconfirmedAlarm && state.offUnconfirmedAlarm
        val audioErrRaised = !state.audioError.isNullOrBlank() && state.audioError != prevAudioError
        val abortedObj = state.txState as? TxState.Aborted
        val txAbortedError = abortedObj != null &&
            abortedObj != prevTxState &&
            (abortedObj.reason == TxAbortReason.TOT || abortedObj.reason == TxAbortReason.LINK_LOST)
        return linkDropped || offAlarmRaised || audioErrRaised || txAbortedError
    }

    private fun launchAlarmSequence() {
        val useLed = ledEnabled
        val useVib = alarmVibrateEnabled
        if (!useLed && !useVib) return
        val job = scope.launch(ioDispatcher) {
            playAlarmSequenceLocked(triggerVibrate = useVib, triggerLed = useLed)
            val restore = synchronized(stateLock) {
                alarmAnimJob = null
                resolveSteadyLedColorLocked(latestState, clockMs())
            }
            applySteadyColor(restore, force = true)
        }
        synchronized(stateLock) {
            alarmAnimJob?.cancel()
            alarmAnimJob = job
        }
    }

    private suspend fun playAlarmSequenceLocked(triggerVibrate: Boolean, triggerLed: Boolean) {
        if (triggerVibrate) {
            vibrator.vibrateAlarmThreeTimes()
        }
        if (triggerLed) {
            repeat(3) { index ->
                writeLedColor(BodycamLedColor.ALARM_RED)
                delay(ALARM_BLINK_MS)
                writeLedColor(BodycamLedColor.OFF)
                if (index < 2) {
                    delay(ALARM_BLINK_MS)
                }
            }
            currentLedColor = BodycamLedColor.OFF
        }
    }

    private fun applySteadyColor(target: BodycamLedColor, force: Boolean = false) {
        if (!force && currentLedColor == target) return
        if (writeLedColor(target)) {
            currentLedColor = target
        }
    }

    private fun writeLedColor(color: BodycamLedColor): Boolean =
        shell.writeMultiple(
            listOf(
                PATH_LED_RED to color.red.toString(),
                PATH_LED_GREEN to color.green.toString(),
                PATH_LED_BLUE to color.blue.toString()
            )
        )

    companion object {
        const val PATH_LED_RED = "/sys/class/leds/red/brightness"
        const val PATH_LED_GREEN = "/sys/class/leds/green/brightness"
        const val PATH_LED_BLUE = "/sys/class/leds/blue/brightness"
        const val RX_SIGNAL_HOLD_MS = 500L
        const val ALARM_COOLDOWN_MS = 2_000L
        const val ALARM_BLINK_MS = 120L
    }
}
