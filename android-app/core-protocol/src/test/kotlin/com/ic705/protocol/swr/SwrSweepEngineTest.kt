package com.ic705.protocol.swr

import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.VfoModeState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SwrSweepEngineTest {

    private open class FakeSwrRadioPort : SwrRadioPort {
        var frequencyHz: Long = 14_270_000L
        var modeState: VfoModeState = VfoModeState(Mode.USB, data = true, filter = FilterSlot.FIL2)
        var rfPowerRaw: Int = 180
        var pttOn: Boolean = false

        val pttHistory = mutableListOf<Boolean>()
        val setModeHistory = mutableListOf<VfoModeState>()
        val setPowerHistory = mutableListOf<Int>()
        val swrByFreq: MutableMap<Long, Int> = mutableMapOf()
        var onStepHook: ((Int, Long) -> Unit)? = null
        var stepCounter = 0
        var readSwrDelayMs = 0L
        var lastReadSwrTimeoutMs = 0L

        override suspend fun readFrequency(): Long = frequencyHz
        override suspend fun readVfoMode(): VfoModeState = modeState
        override suspend fun readRfPowerRaw(): Int = rfPowerRaw

        override suspend fun setFrequency(hz: Long): Boolean {
            frequencyHz = hz
            stepCounter++
            onStepHook?.invoke(stepCounter, hz)
            return true
        }

        override suspend fun setMode(mode: Mode, data: Boolean, filter: FilterSlot): Boolean {
            val next = VfoModeState(mode, data, filter)
            modeState = next
            setModeHistory.add(next)
            return true
        }

        override suspend fun setRfPowerRaw(raw: Int): Boolean {
            rfPowerRaw = raw
            setPowerHistory.add(raw)
            return true
        }

        override suspend fun setPtt(on: Boolean): Boolean {
            pttOn = on
            pttHistory.add(on)
            return true
        }

        override suspend fun readSwrRaw(timeoutMs: Long): Int {
            lastReadSwrTimeoutMs = timeoutMs
            if (readSwrDelayMs > 0L) delay(readSwrDelayMs)
            return swrByFreq[frequencyHz] ?: 80
        }
    }

    @Test
    fun `11-point sweep measures SWR in FM low power, finds lowest point, and restores snapshot`() = runTest {
        val port = FakeSwrRadioPort()
        // 中心 7.050 MHz，步进 10 kHz，11 点：7.000 .. 7.100 MHz，最低 SWR 放在 7.060 MHz (raw=12)
        val config = SwrSweepConfig(
            centerFrequencyHz = 7_050_000L,
            stepHz = 10_000L,
            pointCount = 11,
            txPowerPercent = 10,
            pulseDurationMs = 200L,
            settleDelayMs = 20L
        )
        config.buildFrequencies().forEachIndexed { idx, freq ->
            port.swrByFreq[freq] = when (freq) {
                7_060_000L -> 12 // 最低驻波点
                else -> 60 + idx * 4
            }
        }

        val engine = SwrSweepEngine(port, this)
        assertTrue(engine.start(config))
        advanceUntilIdle()

        val state = engine.state.value
        assertEquals(SwrSweepStatus.COMPLETED, state.status)
        assertTrue(state.restored)
        assertEquals(11, state.points.size)
        assertNotNull(state.bestPoint)
        assertEquals(7_060_000L, state.bestPoint!!.frequencyHz)
        assertEquals(12, state.bestPoint!!.rawSwr)

        // 验证扫频期间切到 FM + <=10% 功率 (raw <= 25)
        assertEquals(Mode.FM, port.setModeHistory.first().mode)
        assertFalse(port.setModeHistory.first().data)
        assertTrue(port.setPowerHistory.first() <= SwrSweepConfig.HARD_MAX_POWER_RAW)

        // 验证绝不残留发射态，且原频率/模式/功率已完整还原
        assertFalse(port.pttOn)
        assertFalse(port.pttHistory.last())
        assertEquals(14_270_000L, port.frequencyHz)
        assertEquals(VfoModeState(Mode.USB, data = true, filter = FilterSlot.FIL2), port.modeState)
        assertEquals(180, port.rfPowerRaw)
    }

    @Test
    fun `mid-sweep cancel immediately stops TX and restores original settings`() = runTest {
        val port = FakeSwrRadioPort()
        val engine = SwrSweepEngine(port, this)
        val config = SwrSweepConfig(
            centerFrequencyHz = 14_200_000L,
            stepHz = 25_000L,
            pointCount = 11,
            pulseDurationMs = 200L,
            settleDelayMs = 20L
        )

        assertTrue(engine.start(config))
        // 跑到第 2 个点发射脉冲中间时取消
        advanceTimeBy(300L)
        runCurrent()
        engine.cancel()
        advanceUntilIdle()

        val state = engine.state.value
        assertEquals(SwrSweepStatus.ABORTED, state.status)
        assertEquals(SwrAbortReason.USER_CANCELLED, state.abortReason)
        assertTrue(state.restored)
        assertFalse(port.pttOn)
        assertFalse(port.pttHistory.last())
        assertEquals(14_270_000L, port.frequencyHz)
        assertEquals(VfoModeState(Mode.USB, data = true, filter = FilterSlot.FIL2), port.modeState)
        assertEquals(180, port.rfPowerRaw)
    }

    @Test
    fun `link lost during sweep forces PTT off and restores original settings`() = runTest {
        val port = FakeSwrRadioPort()
        val engine = SwrSweepEngine(port, this)
        val config = SwrSweepConfig(
            centerFrequencyHz = 14_200_000L,
            stepHz = 25_000L,
            pointCount = 9
        )

        assertTrue(engine.start(config))
        advanceTimeBy(250L)
        runCurrent()
        engine.onConnectionLost()
        advanceUntilIdle()

        val state = engine.state.value
        assertEquals(SwrSweepStatus.ABORTED, state.status)
        assertEquals(SwrAbortReason.LINK_LOST, state.abortReason)
        assertTrue(state.restored)
        assertFalse(port.pttOn)
        assertFalse(port.pttHistory.last())
        assertEquals(14_270_000L, port.frequencyHz)
        assertEquals(180, port.rfPowerRaw)
    }

    @Test
    fun `power cap rejects config exceeding 10 percent`() {
        assertFailsWith<IllegalArgumentException> {
            SwrSweepConfig(
                centerFrequencyHz = 14_200_000L,
                stepHz = 10_000L,
                txPowerPercent = 11
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SwrSweepConfig(
                centerFrequencyHz = 14_200_000L,
                stepHz = 10_000L,
                txPowerPercent = 0
            )
        }
    }

    @Test
    fun `amateur band presets cover exact start and end frequencies and sweep 70cm 21 points`() = runTest {
        assertEquals(7, AmateurBandSweepPreset.entries.size)
        for (preset in AmateurBandSweepPreset.entries) {
            val freqs = preset.buildFrequencies()
            assertEquals(preset.pointCount, freqs.size, "pointCount mismatch for ${preset.label}")
            assertEquals(preset.startHz, freqs.first(), "startHz mismatch for ${preset.label}")
            assertEquals(preset.endHz, freqs.last(), "endHz mismatch for ${preset.label}")
        }

        // 重点核对 70cm (430-440M, 21点) 与 2m (144-148M, 17点)
        val freqs70 = AmateurBandSweepPreset.BAND_70CM.buildFrequencies()
        assertEquals(21, freqs70.size)
        assertEquals(430_000_000L, freqs70.first())
        assertEquals(440_000_000L, freqs70.last())

        val freqs2m = AmateurBandSweepPreset.BAND_2M.buildFrequencies()
        assertEquals(17, freqs2m.size)
        assertEquals(144_000_000L, freqs2m.first())
        assertEquals(148_000_000L, freqs2m.last())

        // 跑通 70cm 全波段 21 点扫频并识别最低点 434.500 MHz
        val port = FakeSwrRadioPort()
        freqs70.forEach { f ->
            port.swrByFreq[f] = if (f == 434_500_000L) 8 else 70
        }
        val cfg = SwrSweepConfig(
            centerFrequencyHz = AmateurBandSweepPreset.BAND_70CM.centerHz,
            stepHz = AmateurBandSweepPreset.BAND_70CM.stepHz,
            pointCount = AmateurBandSweepPreset.BAND_70CM.pointCount,
            txPowerPercent = 5,
            bandPreset = AmateurBandSweepPreset.BAND_70CM
        )
        val engine = SwrSweepEngine(port, this)
        assertTrue(engine.start(cfg))
        advanceUntilIdle()

        val st = engine.state.value
        assertEquals(SwrSweepStatus.COMPLETED, st.status)
        assertTrue(st.restored)
        assertEquals(21, st.points.size)
        assertEquals(AmateurBandSweepPreset.BAND_70CM, st.bandPreset)
        assertEquals(434_500_000L, st.bestPoint?.frequencyHz)
        assertFalse(port.pttOn)
        assertEquals(14_270_000L, port.frequencyHz)
    }

    @Test
    fun `default 10 percent power and ultra-short 120ms pulse with 50ms cooldown protect radio`() = runTest {
        val defaultCfg = SwrSweepConfig(centerFrequencyHz = 145_000_000L, stepHz = 25_000L, pointCount = 3)
        assertEquals(10, defaultCfg.txPowerPercent)
        assertEquals(25, defaultCfg.txPowerRaw)
        assertEquals(100L, defaultCfg.pulseDurationMs)
        assertEquals(100L, defaultCfg.swrReadTimeoutMs)
        assertEquals(50L, defaultCfg.postTxCooldownMs)

        val txIntervals = mutableListOf<Pair<Long, Long>>()
        var txStartAt: Long? = null
        val port = object : FakeSwrRadioPort() {
            override suspend fun setPtt(on: Boolean): Boolean {
                val now = testScheduler.currentTime
                if (on) {
                    txStartAt = now
                } else {
                    txStartAt?.let { start ->
                        txIntervals.add(start to now)
                        txStartAt = null
                    }
                }
                return super.setPtt(on)
            }
        }
        // 模拟 0x15 0x12 发出后 20ms 回包 -> 单点真实发射应精确为 100ms + 20ms = 120ms
        port.readSwrDelayMs = 20L

        val engine = SwrSweepEngine(port, this)
        assertTrue(engine.start(defaultCfg))
        advanceUntilIdle()

        assertEquals(SwrSweepStatus.COMPLETED, engine.state.value.status)
        assertEquals(100L, port.lastReadSwrTimeoutMs)
        assertEquals(3, txIntervals.size)
        for ((startMs, endMs) in txIntervals) {
            assertEquals(120L, endMs - startMs, "Single point TX pulse must be 120ms")
        }
        // 相邻两点停发到下次起发之间至少包含 50ms 冷却 + 30ms 调频稳定 = 80ms 间隙
        assertEquals(80L, txIntervals[1].first - txIntervals[0].second)
        assertFalse(port.pttOn)
    }
}
