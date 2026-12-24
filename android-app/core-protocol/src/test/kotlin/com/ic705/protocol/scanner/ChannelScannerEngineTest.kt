package com.ic705.protocol.scanner

import com.ic705.protocol.civ.Mode
import com.ic705.protocol.favorites.FavoriteChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelScannerEngineTest {

    private val ch1 = FavoriteChannel("1", "CH1", 145_000_000L, Mode.FM, scanEnabled = true)
    private val ch2Disabled = FavoriteChannel("2", "CH2-OFF", 145_500_000L, Mode.FM, scanEnabled = false)
    private val ch3 = FavoriteChannel("3", "CH3", 438_500_000L, Mode.FM, scanEnabled = true)
    private val ch4 = FavoriteChannel("4", "CH4", 7_050_000L, Mode.LSB, scanEnabled = true)

    private class FakeScannerPort : ScannerRadioPort {
        val tunedIds = mutableListOf<String>()
        var squelchByFreq: (Long) -> Boolean = { false }
        var sMeterByFreq: (Long) -> Int = { 0 }
        var currentFreqHz: Long = 0L
        var onTuneHook: ((FavoriteChannel) -> Unit)? = null
        var sMeterQueryCount: Int = 0
        var squelchQueryCount: Int = 0
        var lastSquelchTimeoutMs: Long = 0L

        override suspend fun tuneToChannel(channel: FavoriteChannel): Boolean {
            currentFreqHz = channel.frequencyHz
            tunedIds.add(channel.id)
            onTuneHook?.invoke(channel)
            return true
        }

        override suspend fun readSquelchOpen(timeoutMs: Long): Boolean {
            squelchQueryCount++
            lastSquelchTimeoutMs = timeoutMs
            return squelchByFreq(currentFreqHz)
        }

        override suspend fun readSMeterRaw(): Int {
            sMeterQueryCount++
            return sMeterByFreq(currentFreqHz)
        }
    }

    @Test
    fun `round-robin polling skips disabled channels`() = runTest {
        val port = FakeScannerPort()
        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScannerConfig(dwellTimeMs = 200L, pollIntervalMs = 100L, resumeDelayMs = 500L),
            clock = { testScheduler.currentTime }
        )

        assertTrue(engine.start(listOf(ch1, ch2Disabled, ch3, ch4)))
        runCurrent()
        assertEquals(listOf("1"), port.tunedIds)
        assertEquals(ScannerStatus.SCANNING, engine.state.value.status)

        advanceTimeBy(250L)
        runCurrent()
        assertEquals(listOf("1", "3"), port.tunedIds)

        advanceTimeBy(250L)
        runCurrent()
        assertEquals(listOf("1", "3", "4"), port.tunedIds)

        advanceTimeBy(250L)
        runCurrent()
        assertEquals(listOf("1", "3", "4", "1"), port.tunedIds)

        engine.stop()
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.USER_STOP, engine.state.value.stopReason)
    }

    @Test
    fun `holds on squelch or s-meter threshold and resumes after signal disappears`() = runTest {
        val port = FakeScannerPort()
        var signalOnCh3 = true
        port.sMeterByFreq = { freq ->
            if (freq == ch3.frequencyHz && signalOnCh3) 80 else 10
        }

        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScannerConfig(
                dwellTimeMs = 200L,
                pollIntervalMs = 100L,
                resumeDelayMs = 1_000L,
                sMeterThresholdRaw = 50
            ),
            clock = { testScheduler.currentTime }
        )

        assertTrue(engine.start(listOf(ch1, ch3)))
        runCurrent()
        // ch1 稳定 200ms 查无信号后切到 ch3（跨波段补 60ms），再经 260ms 稳定查到信号进入 HOLDING
        advanceTimeBy(460L)
        runCurrent()
        assertEquals("3", engine.state.value.currentChannel?.id)
        assertEquals(ScannerStatus.HOLDING, engine.state.value.status)

        // 持续有信号期间一直保持 HOLDING，不切换
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(ScannerStatus.HOLDING, engine.state.value.status)
        assertEquals(listOf("1", "3"), port.tunedIds)

        // 信号消失，等待不足 1000ms 仍处于 HOLDING
        signalOnCh3 = false
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(ScannerStatus.HOLDING, engine.state.value.status)

        // 信号消失满 1000ms 后恢复扫描并切到下一频点 ch1
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(ScannerStatus.SCANNING, engine.state.value.status)
        assertEquals(listOf("1", "3", "1"), port.tunedIds)

        engine.stop()
    }

    @Test
    fun `fastAdvanceOnClear advances immediately after settle wait and supports speed presets`() = runTest {
        val port = FakeScannerPort()
        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScanSpeedPreset.FAST.toScannerConfig(),
            clock = { testScheduler.currentTime }
        )

        // 快档 settleWaitMs = 120ms，跨波段补 60ms（180ms/点）：560ms 应完成 >= 4 次切频推进
        assertTrue(engine.start(listOf(ch1, ch3, ch4)))
        runCurrent()
        advanceTimeBy(560L)
        runCurrent()
        assertTrue(port.tunedIds.size >= 4, "Expected >= 4 tunes in 560ms on FAST preset, got ${port.tunedIds.size}")

        // 动态切换到极速档
        engine.updateConfig(ScanSpeedPreset.TURBO.toScannerConfig())
        val countOnTurbo = port.tunedIds.size
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(port.tunedIds.size > countOnTurbo)
        engine.stop()
    }

    @Test
    fun `turbo preset uses 60ms settle, 80ms squelch timeout, skips s-meter, and adds 60ms cross-band relay wait`() = runTest {
        val port = FakeScannerPort()
        val sameBandA = FavoriteChannel("a", "VHF-A", 145_000_000L, Mode.FM, scanEnabled = true)
        val sameBandB = FavoriteChannel("b", "VHF-B", 145_500_000L, Mode.FM, scanEnabled = true)
        val crossBandC = FavoriteChannel("c", "UHF-C", 438_500_000L, Mode.FM, scanEnabled = true)

        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScanSpeedPreset.TURBO.toScannerConfig(),
            clock = { testScheduler.currentTime }
        )

        assertTrue(engine.start(listOf(sameBandA, sameBandB, crossBandC)))
        runCurrent()
        assertEquals(listOf("a"), port.tunedIds)

        // 首点 60ms 后查静噪，仅查 0x15 0x01 不查 S 表，推进至同波段 b
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(1, port.squelchQueryCount)
        assertEquals(0, port.sMeterQueryCount)
        assertEquals(80L, port.lastSquelchTimeoutMs)
        assertEquals(listOf("a", "b"), port.tunedIds)

        // b 到 c 跨度 > 10 MHz，b 自身先 60ms 推进到 c 后，c 需要 60ms + 60ms = 120ms 才查静噪
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(listOf("a", "b", "c"), port.tunedIds)
        val queriesBeforeCrossWait = port.squelchQueryCount
        advanceTimeBy(60L)
        runCurrent()
        // 仅过 60ms 时，c 仍在额外 60ms 继电器稳定期，尚未查静噪
        assertEquals(queriesBeforeCrossWait, port.squelchQueryCount)

        // 再过 60ms（累计 120ms）后，c 完成查静噪并推进回 a
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(queriesBeforeCrossWait + 1, port.squelchQueryCount)
        assertEquals(0, port.sMeterQueryCount)
        assertEquals(listOf("a", "b", "c", "a"), port.tunedIds)

        engine.stop()
    }

    @Test
    fun `emergency stop on PTT, manual freq change, and link loss`() = runTest {
        val port = FakeScannerPort()
        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScannerConfig(dwellTimeMs = 200L, pollIntervalMs = 100L),
            clock = { testScheduler.currentTime }
        )

        // 1. PTT 按下立刻终止，且发射期间禁止启动
        assertTrue(engine.start(listOf(ch1, ch3)))
        runCurrent()
        engine.onPttPressed()
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.PTT_PRESSED, engine.state.value.stopReason)
        val countAfterPtt = port.tunedIds.size
        advanceTimeBy(500L)
        assertEquals(countAfterPtt, port.tunedIds.size)
        assertFalse(engine.start(listOf(ch1, ch3)))
        engine.onPttReleased()

        // 2. 自身切频回显不误杀，手动改频立刻终止
        assertTrue(engine.start(listOf(ch1, ch3)))
        runCurrent()
        engine.onManualFrequencyChanged(ch1.frequencyHz)
        assertEquals(ScannerStatus.SCANNING, engine.state.value.status)
        engine.onManualFrequencyChanged(14_270_000L)
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.MANUAL_FREQ_CHANGE, engine.state.value.stopReason)

        // 3. 断连立刻终止，断连期间禁止启动
        assertTrue(engine.start(listOf(ch1, ch3)))
        runCurrent()
        engine.onConnectionLost()
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.LINK_LOST, engine.state.value.stopReason)
        assertFalse(engine.start(listOf(ch1, ch3)))
    }

    @Test
    fun `late replies from 1-2 hops ago or scan targets do not stop scan while external freq does`() = runTest {
        val port = FakeScannerPort()
        val engine = ChannelScannerEngine(
            port = port,
            scope = backgroundScope,
            config = ScanSpeedPreset.TURBO.toScannerConfig(),
            clock = { testScheduler.currentTime }
        )

        assertTrue(engine.start(listOf(ch1, ch3, ch4)))
        runCurrent()
        // 推进 2 跳到达 ch4（145 -> 438.5 -> 7.05），期间模拟迟到 1~2 跳的旧目标频点回包
        advanceTimeBy(180L)
        runCurrent()
        assertEquals("4", engine.state.value.currentChannel?.id)

        // 迟到 2 跳的 ch1 与迟到 1 跳的 ch3 均不得误停扫频
        engine.onManualFrequencyChanged(ch1.frequencyHz, fromUserInput = false)
        engine.onManualFrequencyChanged(ch3.frequencyHz, fromUserInput = false)
        assertEquals(ScannerStatus.SCANNING, engine.state.value.status)

        // 拧到列表外外部频率 -> 立即停扫并记录清晰 stopDetail
        engine.onManualFrequencyChanged(14_270_000L, fromUserInput = false)
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.MANUAL_FREQ_CHANGE, engine.state.value.stopReason)
        assertTrue(engine.state.value.stopDetail?.contains("14.270 MHz") == true)

        // 用户在 App 内主动调频（即使频点在列表中）也必须立刻停扫
        assertTrue(engine.start(listOf(ch1, ch3, ch4)))
        runCurrent()
        engine.onManualFrequencyChanged(ch3.frequencyHz, fromUserInput = true)
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.MANUAL_FREQ_CHANGE, engine.state.value.stopReason)
        assertTrue(engine.state.value.stopDetail?.contains("App主动改频") == true)
    }

    @Test
    fun `unexpected exception in tuneToChannel transitions cleanly to IDLE with TUNE_FAILED`() = runTest {
        val throwingPort = object : ScannerRadioPort {
            override suspend fun tuneToChannel(channel: FavoriteChannel): Boolean {
                throw IllegalStateException("boom")
            }
            override suspend fun readSquelchOpen(timeoutMs: Long): Boolean? = false
            override suspend fun readSMeterRaw(): Int? = 0
        }
        val engine = ChannelScannerEngine(
            port = throwingPort,
            scope = backgroundScope,
            config = ScanSpeedPreset.TURBO.toScannerConfig(),
            clock = { testScheduler.currentTime }
        )

        assertTrue(engine.start(listOf(ch1, ch3)))
        runCurrent()
        assertEquals(ScannerStatus.IDLE, engine.state.value.status)
        assertEquals(ScannerStopReason.TUNE_FAILED, engine.state.value.stopReason)
        assertTrue(engine.state.value.stopDetail?.contains("IllegalStateException") == true)
    }
}
