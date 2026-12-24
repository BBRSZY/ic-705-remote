package com.ic705.app

import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.scope.ScopeSweep
import com.ic705.protocol.scope.SpectrumPeakDetector
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PeakSentinelEnhancementTest {

    private class FakeScopeTransport : RadioTransport {
        override val kind: TransportKind = TransportKind.WIFI_UDP
        override val capabilities: TransportCapabilities = TransportCapabilities(audio = true, scope = true)
        override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        override val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 64)
        override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
        override val linkRttMs: StateFlow<Int?> = MutableStateFlow(10)
        override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)

        val sent = mutableListOf<CivFrame>()

        override suspend fun connect(config: TransportConfig): Boolean = true
        override suspend fun disconnect() = Unit
        override suspend fun send(frame: CivFrame): Boolean {
            sent += frame
            return true
        }
    }

    private fun buildSweep(centerHz: Long, spanHalfHz: Long, peaks: List<Pair<Long, Int>>): ScopeSweep {
        val n = SpectrumPeakDetector.SCOPE_POINTS
        val lo = centerHz - spanHalfHz
        val hi = centerHz + spanHalfHz
        val amps = ByteArray(n) { 15.toByte() }
        for ((freqHz, amp) in peaks) {
            val idx = (((freqHz - lo).toDouble() / (hi - lo).toDouble()) * (n - 1)).toInt().coerceIn(0, n - 1)
            amps[idx] = amp.toByte()
            if (idx > 0) amps[idx - 1] = amp.toByte()
            if (idx < n - 1) amps[idx + 1] = amp.toByte()
        }
        return ScopeSweep(
            mode = com.ic705.protocol.scope.ScopeMode.CENTER,
            centerHz = centerHz,
            lowHz = lo,
            highHz = hi,
            outOfRange = false,
            amplitudes = amps
        )
    }

    @Test
    fun `lock strongest peak suppresses interference auto-jump and exits on next or manual tune`() = runTest {
        var nowMs = 1_000L
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null,
            clock = { nowMs }
        )
        val transport = FakeScopeTransport()
        coordinator.connect(
            transport,
            TransportConfig.Wifi(host = "192.168.59.1", controlPort = 50001, user = "u", password = "p")
        )
        runCurrent()

        coordinator.setMode(Mode.FM)
        coordinator.setFrequency(439_000_000L)
        coordinator.setPeakDwellSeconds(5)
        coordinator.setSentinelAutoJumpEnabled(true)
        assertTrue(coordinator.setSentinelEnabled(true))

        // Inject peak at 439.200 MHz
        val sweep1 = buildSweep(439_000_000L, 500_000L, listOf(439_200_000L to 120, 439_400_000L to 90))
        nowMs += 200L
        coordinator.processScopeSweepForPeaks(sweep1, nowMs)
        runCurrent()

        assertTrue(coordinator.uiState.value.spectrumPeaks.isNotEmpty())
        assertTrue(coordinator.setPeakLockStrongest(true))
        assertTrue(coordinator.uiState.value.peakLockStrongest)
        val lockedHz = coordinator.uiState.value.lockedPeakFrequencyHz!!
        assertTrue(
            "expected locked peak near 439.200 MHz, got $lockedHz",
            kotlin.math.abs(lockedHz - 439_200_000L) <= 5_000L
        )
        assertTrue(coordinator.uiState.value.sentinelStatusText.contains("已锁定最强峰"))

        // Stronger interference spike at 439.450 MHz arrives -> must NOT jump!
        val sweep2 = buildSweep(439_000_000L, 500_000L, listOf(439_200_000L to 100, 439_450_000L to 155))
        repeat(6) {
            nowMs += 150L
            coordinator.processScopeSweepForPeaks(sweep2, nowMs)
            runCurrent()
        }
        assertTrue(coordinator.uiState.value.peakLockStrongest)
        assertEquals(lockedHz, coordinator.uiState.value.frequencyHz)

        // Pressing Next Peak exits lock and starts dwell countdown
        nowMs += 500L
        assertTrue(coordinator.jumpToNextPeak())
        assertFalse(coordinator.uiState.value.peakLockStrongest)
        assertNull(coordinator.uiState.value.lockedPeakFrequencyHz)
        assertEquals(5, coordinator.uiState.value.peakDwellRemainingSec)

        // Lock again, then manual frequency change exits lock
        nowMs += 500L
        assertTrue(coordinator.setPeakLockStrongest(true))
        assertTrue(coordinator.uiState.value.peakLockStrongest)
        coordinator.setFrequency(438_500_000L)
        assertFalse(coordinator.uiState.value.peakLockStrongest)
        assertNull(coordinator.uiState.value.lockedPeakFrequencyHz)
    }

    @Test
    fun `dwell timer counts down, pauses on squelch open, and resumes on squelch close`() = runTest {
        var nowMs = 10_000L
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null,
            clock = { nowMs }
        )
        coordinator.setPeakDwellSeconds(5)
        coordinator.startPeakDwell(439_350_000L, nowMs)
        assertEquals(5, coordinator.uiState.value.peakDwellRemainingSec)

        // Advance 2s with squelch closed
        nowMs += 2_000L
        assertTrue(coordinator.advancePeakDwell(nowMs))
        assertEquals(3, coordinator.uiState.value.peakDwellRemainingSec)
        assertFalse(coordinator.uiState.value.peakDwellPausedBySquelch)

        // Squelch opens -> countdown pauses even as time advances 10s
        coordinator.setSquelchHoldingForTest(true)
        nowMs += 10_000L
        assertTrue(coordinator.advancePeakDwell(nowMs))
        assertEquals(3, coordinator.uiState.value.peakDwellRemainingSec)
        assertTrue(coordinator.uiState.value.peakDwellPausedBySquelch)

        // Squelch closes -> resumes from 3s
        coordinator.setSquelchHoldingForTest(false)
        nowMs += 1_000L
        assertTrue(coordinator.advancePeakDwell(nowMs))
        assertEquals(2, coordinator.uiState.value.peakDwellRemainingSec)
        assertFalse(coordinator.uiState.value.peakDwellPausedBySquelch)

        // Remaining 2s elapses -> dwell ends
        nowMs += 2_000L
        assertFalse(coordinator.advancePeakDwell(nowMs))
        assertEquals(0, coordinator.uiState.value.peakDwellRemainingSec)
    }

    @Test
    fun `dwell defaults to off with zero countdown`() = runTest {
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        assertEquals(0, coordinator.uiState.value.peakDwellSeconds)
        coordinator.startPeakDwell(439_350_000L, 1_000L)
        assertEquals(0, coordinator.uiState.value.peakDwellRemainingSec)
        assertFalse(coordinator.advancePeakDwell(1_500L))
    }

    @Test
    fun `scope span syncs from live sweep edges and cycles from real span`() = runTest {
        var nowMs = 5_000L
        val coordinator = RadioSessionCoordinator(
            scope = backgroundScope,
            audioEngine = null,
            clock = { nowMs }
        )
        val transport = FakeScopeTransport()
        coordinator.connect(
            transport,
            TransportConfig.Wifi(host = "192.168.59.1", controlPort = 50001, user = "u", password = "p")
        )
        runCurrent()

        // Default before receiving live sweep is 50k
        assertEquals(50_000L, coordinator.uiState.value.scopeSpanHz)

        // Snap helper checks standard spans
        assertEquals(500_000L, RadioSessionCoordinator.snapScopeSpanHz(14_000_000L, 15_000_000L))
        assertEquals(2_500L, RadioSessionCoordinator.snapScopeSpanHz(14_072_500L, 14_077_500L))
        assertEquals(10_000L, RadioSessionCoordinator.snapScopeSpanHz(14_064_000L, 14_084_200L))
        assertNull(RadioSessionCoordinator.snapScopeSpanHz(14_000_000L, 14_000_000L))

        // Live 0x27 00 sweep with ±500k updates scopeSpanHz immediately
        val wideSweep = buildSweep(14_500_000L, 500_000L, emptyList())
        coordinator.syncScopeMetaFromSweep(wideSweep, nowMs)
        assertEquals(500_000L, coordinator.uiState.value.scopeSpanHz)

        // outOfRange sweep must NOT corrupt current span
        val invalidSweep = wideSweep.copy(lowHz = 14_000_000L, highHz = 14_010_000L, outOfRange = true)
        coordinator.syncScopeMetaFromSweep(invalidSweep, nowMs + 1_000L)
        assertEquals(500_000L, coordinator.uiState.value.scopeSpanHz)

        // Cycling from real ±500k wraps cleanly to ±2.5k (NOT from stale ±50k to ±100k)
        transport.sent.clear()
        coordinator.cycleScopeSpan()
        runCurrent()
        assertEquals(2_500L, coordinator.uiState.value.scopeSpanHz)
        assertTrue(transport.sent.any { it.command == 0x27 && it.subCommand == 0x15 })

        // Within 400ms echo guard, old ±500k frame does not overwrite the newly selected ±2.5k
        nowMs += 200L
        coordinator.syncScopeMetaFromSweep(wideSweep, nowMs)
        assertEquals(2_500L, coordinator.uiState.value.scopeSpanHz)

        // After 400ms guard, radio-side span change syncs cleanly again
        nowMs += 400L
        coordinator.syncScopeMetaFromSweep(wideSweep, nowMs)
        assertEquals(500_000L, coordinator.uiState.value.scopeSpanHz)
    }
}
