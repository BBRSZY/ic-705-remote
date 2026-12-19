package com.ic705.app.edition

import com.ic705.app.RadioUiState
import com.ic705.audio.AudioStats
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.state.TxAbortReason
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BodycamR1HardwareTest {

    private class FakeRootShell(
        var writeResult: Boolean = true,
        var readOverride: Map<String, String?>? = null
    ) : RootShellExecutor {
        val sysfs = linkedMapOf<String, String>()
        val writeBatches = mutableListOf<List<Pair<String, String>>>()

        override fun writeSysfs(path: String, value: String): Boolean =
            writeMultiple(listOf(path to value))

        override fun writeMultiple(commands: List<Pair<String, String>>): Boolean {
            writeBatches += commands
            if (!writeResult) return false
            for ((path, value) in commands) {
                sysfs[path] = value
            }
            return true
        }

        override fun readSysfs(path: String): String? {
            readOverride?.let { overrides ->
                if (overrides.containsKey(path)) return overrides[path]
            }
            return sysfs[path]
        }

        override fun close() {}
    }

    private class FakeVibrator : AlarmVibrator {
        var count = 0
        override fun vibrateAlarmThreeTimes() {
            count++
        }
    }

    private fun waitUntil(timeoutMs: Long = 1_500L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(15)
        }
        assertTrue("等待条件超时（>${timeoutMs}ms）", condition())
    }

    private fun FakeRootShell.currentRgb(): Triple<Int, Int, Int>? {
        val r = sysfs[BodycamHardwareFeedbackController.PATH_LED_RED]?.toIntOrNull() ?: return null
        val g = sysfs[BodycamHardwareFeedbackController.PATH_LED_GREEN]?.toIntOrNull() ?: return null
        val b = sysfs[BodycamHardwareFeedbackController.PATH_LED_BLUE]?.toIntOrNull() ?: return null
        return Triple(r, g, b)
    }

    private fun BodycamLedColor.toRgb(): Triple<Int, Int, Int> = Triple(red, green, blue)

    @Test
    fun steadyStatesFollowSpecAndTxNeverVibrates() {
        val shell = FakeRootShell()
        val vib = FakeVibrator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var now = 1_000L
        val ctrl = BodycamHardwareFeedbackController(
            shell = shell,
            vibrator = vib,
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
            clockMs = { now }
        )

        val readyWifi = RadioUiState(
            linkState = LinkState.READY,
            capabilities = TransportCapabilities(audio = true, scope = true)
        )
        // 1. 待机亮蓝灯
        ctrl.onStateObserved(readyWifi)
        waitUntil { shell.currentRgb() == BodycamLedColor.STANDBY_BLUE.toRgb() }
        assertEquals(0, vib.count)

        // 2. 收到信号亮绿灯（rxPeak >= 300）
        now = 1_100L
        ctrl.onStateObserved(readyWifi.copy(audioStats = AudioStats(rxPeak = 600)))
        waitUntil { shell.currentRgb() == BodycamLedColor.RX_GREEN.toRgb() }

        // 3. 信号刚停 200ms 内处于 500ms 防抖保持期，仍维持绿灯；超过 500ms 自动回蓝灯
        now = 1_300L
        assertEquals(BodycamLedColor.RX_GREEN, ctrl.resolveSteadyLedColor(readyWifi.copy(audioStats = AudioStats(rxPeak = 0)), now))
        now = 1_700L
        assertEquals(BodycamLedColor.STANDBY_BLUE, ctrl.resolveSteadyLedColor(readyWifi.copy(audioStats = AudioStats(rxPeak = 0)), now))

        // 4. 蓝牙仅控制模式下开启多用表 S 表 > 0 亮绿灯，关闭多用表回蓝灯
        val readyBt = RadioUiState(
            linkState = LinkState.READY,
            capabilities = TransportCapabilities(audio = false, scope = false),
            showMeters = true,
            meters = mapOf(MeterId.S_METER to MeterCalibration.reading(MeterId.S_METER, 45))
        )
        assertEquals(BodycamLedColor.RX_GREEN, ctrl.resolveSteadyLedColor(readyBt, 5_000L))
        assertEquals(BodycamLedColor.STANDBY_BLUE, ctrl.resolveSteadyLedColor(readyBt.copy(showMeters = false), 5_000L))

        // 5. 发射中亮红灯，且绝对不震动
        now = 2_000L
        ctrl.onStateObserved(readyWifi.copy(txState = TxState.Transmitting(2_000L, com.ic705.protocol.state.PttSource.HARDWARE_KEY)))
        waitUntil { shell.currentRgb() == BodycamLedColor.TX_RED.toRgb() }
        assertEquals(0, vib.count)

        // 6. 断开连接全灭
        now = 3_000L
        ctrl.onStateObserved(readyWifi.copy(linkState = LinkState.DISCONNECTED))
        waitUntil { shell.currentRgb() == BodycamLedColor.OFF.toRgb() }

        ctrl.shutdown()
        scope.cancel()
    }

    @Test
    fun abnormalEventsFlashRedThreeTimesAndVibrateWithCooldownAndToggles() {
        val shell = FakeRootShell()
        val vib = FakeVibrator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var now = 10_000L
        val ctrl = BodycamHardwareFeedbackController(
            shell = shell,
            vibrator = vib,
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            clockMs = { now }
        )

        val ready = RadioUiState(linkState = LinkState.READY)
        ctrl.onStateObserved(ready)
        waitUntil { shell.currentRgb() == BodycamLedColor.STANDBY_BLUE.toRgb() }

        // 1. 意外掉线触发红灯闪3次 + 3次震动（vib.count 从 0 变 1）
        shell.writeBatches.clear()
        now = 10_500L
        ctrl.onStateObserved(ready.copy(linkState = LinkState.RECONNECTING))
        waitUntil {
            vib.count == 1 &&
                shell.writeBatches.count { batch ->
                    batch.any { it.first == BodycamHardwareFeedbackController.PATH_LED_RED && it.second == BodycamLedColor.ALARM_RED.red.toString() }
                } == 3 &&
                shell.currentRgb() == BodycamLedColor.OFF.toRgb()
        }

        // 2. 2 秒冷却期内连续音频报错不重复连震
        now = 11_000L
        ctrl.onStateObserved(ready.copy(linkState = LinkState.RECONNECTING, audioError = "麦克风占用"))
        Thread.sleep(150)
        assertEquals(1, vib.count)

        // 3. 超过 2 秒后 TOT 超时中止再次触发红闪 3 次 + 震动
        shell.writeBatches.clear()
        now = 14_000L
        ctrl.onStateObserved(
            ready.copy(
                txState = TxState.Aborted(TxAbortReason.TOT, awaitingRelease = true)
            )
        )
        waitUntil {
            vib.count == 2 &&
                shell.writeBatches.count { batch ->
                    batch.any { it.first == BodycamHardwareFeedbackController.PATH_LED_RED && it.second == BodycamLedColor.ALARM_RED.red.toString() }
                } == 3 &&
                shell.currentRgb() == BodycamLedColor.STANDBY_BLUE.toRgb()
        }

        // 4. 关闭震动开关后发生异常只闪红灯不震动；关闭 LED 开关后三灯立即全灭
        ctrl.setOptions(ledFeedbackEnabled = true, alarmVibrateEnabled = false)
        now = 18_000L
        ctrl.onStateObserved(ready.copy(offUnconfirmedAlarm = true))
        waitUntil { shell.currentRgb() == BodycamLedColor.STANDBY_BLUE.toRgb() }
        assertEquals(2, vib.count)

        ctrl.setOptions(ledFeedbackEnabled = false, alarmVibrateEnabled = false)
        waitUntil { shell.currentRgb() == BodycamLedColor.OFF.toRgb() }

        ctrl.shutdown()
        scope.cancel()
    }

    @Test
    fun cpuPowerControllerWritesAndVerifiesReadbackWithoutFalsePositives() {
        val shell = FakeRootShell()
        val cpuCtrl = BodycamCpuPowerController(shell)

        // 1. 正常写入且读回一致
        val balanced = cpuCtrl.applyProfile(BodycamCpuPowerProfile.BALANCED)
        assertTrue(balanced.applied)
        assertEquals(1_401_600, balanced.actualMaxFreqKhz)
        assertEquals("interactive", balanced.actualGovernor)
        assertTrue(balanced.detailMessage.contains("1.40 GHz"))

        val extreme = cpuCtrl.applyProfile(BodycamCpuPowerProfile.EXTREME)
        assertTrue(extreme.applied)
        assertEquals(1_036_800, extreme.actualMaxFreqKhz)
        assertEquals("conservative", extreme.actualGovernor)

        // 2. 负向校验：未授 Root 权限导致写入失败，绝不允许返回 applied = true
        val deniedShell = FakeRootShell(writeResult = false)
        val deniedStatus = BodycamCpuPowerController(deniedShell).applyProfile(BodycamCpuPowerProfile.BALANCED)
        assertFalse(deniedStatus.applied)
        assertNull(deniedStatus.actualMaxFreqKhz)
        assertTrue(deniedStatus.detailMessage.contains("Root"))

        // 3. 负向校验：温控把频率钳回其他值导致读回不匹配，必须返回 applied = false 并展示真实读回值
        val throttledShell = FakeRootShell(
            writeResult = true,
            readOverride = mapOf(
                BodycamCpuPowerController.PATH_MAX_FREQ to "2208000",
                BodycamCpuPowerController.PATH_GOVERNOR to "interactive"
            )
        )
        val mismatch = BodycamCpuPowerController(throttledShell).applyProfile(BodycamCpuPowerProfile.BALANCED)
        assertFalse(mismatch.applied)
        assertEquals(2_208_000, mismatch.actualMaxFreqKhz)
        assertTrue(mismatch.detailMessage.contains("2.21 GHz"))
    }
}
