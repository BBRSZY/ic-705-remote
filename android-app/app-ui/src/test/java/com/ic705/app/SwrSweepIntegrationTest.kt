package com.ic705.app

import com.ic705.protocol.civ.Bcd
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Frequency
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.swr.SwrSweepStatus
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SwrSweepIntegrationTest {

    private class FakeSwrTransport : RadioTransport {
        override val kind: TransportKind = TransportKind.WIFI_UDP
        override val capabilities: TransportCapabilities = TransportCapabilities(audio = true, scope = true)
        override val radioCivAddress: Int = CivFrame.ADDRESS_IC705

        private val _state = MutableStateFlow(LinkState.DISCONNECTED)
        override val state: StateFlow<LinkState> = _state

        private val _incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 64)
        override val incoming: SharedFlow<CivFrame> = _incoming

        private val _heartbeats = MutableSharedFlow<Long>(extraBufferCapacity = 16)
        override val heartbeats: SharedFlow<Long> = _heartbeats

        private val _logs = MutableSharedFlow<TransportLog>(extraBufferCapacity = 64)
        override val logs: SharedFlow<TransportLog> = _logs

        var currentFreqHz: Long = 14_270_000L
        var currentMode: Mode = Mode.USB
        var currentData: Boolean = true
        var currentFilter: FilterSlot = FilterSlot.FIL2
        var currentPowerRaw: Int = 180
        var pttOn: Boolean = false
        val sentFrames = mutableListOf<CivFrame>()
        val swrByFreq = mutableMapOf<Long, Int>()

        override suspend fun connect(config: TransportConfig): Boolean {
            _state.value = LinkState.READY
            return true
        }

        override suspend fun disconnect() {
            _state.value = LinkState.DISCONNECTED
        }

        override suspend fun send(frame: CivFrame): Boolean {
            sentFrames.add(frame)
            when (frame.command) {
                0x03 -> _incoming.tryEmit(
                    CivFrame(CivFrame.ADDRESS_CONTROLLER, radioCivAddress, 0x03, data = Frequency.encode(currentFreqHz))
                )
                0x05 -> Frequency.decode(frame.data)?.let { currentFreqHz = it }
                0x26 -> {
                    if (frame.subCommand == 0x00 && frame.data.isEmpty()) {
                        _incoming.tryEmit(
                            CivFrame(
                                CivFrame.ADDRESS_CONTROLLER,
                                radioCivAddress,
                                0x26,
                                0x00,
                                byteArrayOf(currentMode.wire.toByte(), if (currentData) 1 else 0, currentFilter.wire.toByte())
                            )
                        )
                    } else if (frame.data.size >= 3) {
                        Mode.fromWire(frame.data[0].toInt() and 0xFF)?.let { currentMode = it }
                        currentData = (frame.data[1].toInt() and 0xFF) == 1
                        FilterSlot.fromWire(frame.data[2].toInt() and 0xFF)?.let { currentFilter = it }
                    }
                }
                0x14 -> if (frame.subCommand == CivCommands.LEVEL_RF_POWER) {
                    if (frame.data.isEmpty()) {
                        _incoming.tryEmit(
                            CivFrame(
                                CivFrame.ADDRESS_CONTROLLER,
                                radioCivAddress,
                                0x14,
                                CivCommands.LEVEL_RF_POWER,
                                Bcd.encodeLevel(currentPowerRaw)
                            )
                        )
                    } else {
                        Bcd.decodeLevel(frame.data)?.let { currentPowerRaw = it }
                    }
                }
                0x1C -> if (frame.subCommand == 0x00 && frame.data.isNotEmpty()) {
                    pttOn = (frame.data[0].toInt() and 0xFF) == 1
                }
                0x15 -> if (frame.subCommand == CivCommands.METER_SWR) {
                    val raw = swrByFreq[currentFreqHz] ?: 60
                    _incoming.tryEmit(
                        CivFrame(
                            CivFrame.ADDRESS_CONTROLLER,
                            radioCivAddress,
                            0x15,
                            CivCommands.METER_SWR,
                            Bcd.encodeLevel(raw)
                        )
                    )
                }
            }
            return true
        }
    }

    @Test
    fun `swr sweep completes, clamps power to 10 percent, finds best point, and restores radio`() = runTest {
        val transport = FakeSwrTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(transport, TransportConfig.Wifi("192.168.59.1", 50001, "u", "p"))
        runCurrent()
        coordinator.setFrequency(7_050_000L)
        runCurrent()

        transport.swrByFreq[7_040_000L] = 10 // 最低点
        // 传入超限功率 50%，应被强制夹逼到 10% (raw <= 25)
        assertTrue(coordinator.startSwrSweep(stepHz = 10_000L, pointCount = 9, powerPercent = 50))
        advanceTimeBy(3_500L)
        runCurrent()

        val st = coordinator.uiState.value.swrSweepState
        assertEquals(SwrSweepStatus.COMPLETED, st.status)
        assertTrue(st.restored)
        assertEquals(7_040_000L, st.bestPoint?.frequencyHz)
        assertFalse(transport.pttOn)
        assertEquals(7_050_000L, transport.currentFreqHz)
        assertEquals(Mode.USB, transport.currentMode)
        assertEquals(180, transport.currentPowerRaw)
        coordinator.disconnectBlocking()
    }

    @Test
    fun `ptt press, dialog cancel, background, and disconnect all emergency-stop TX and restore`() = runTest {
        val transport = FakeSwrTransport()
        val coordinator = RadioSessionCoordinator(scope = backgroundScope, audioEngine = null)
        coordinator.connect(transport, TransportConfig.Wifi("192.168.59.1", 50001, "u", "p"))
        runCurrent()
        coordinator.setFrequency(14_270_000L)
        runCurrent()

        // 1. 模拟弹窗关闭 / 点击立即停止
        assertTrue(coordinator.startSwrSweep(stepHz = 50_000L, pointCount = 11, powerPercent = 5))
        advanceTimeBy(150L)
        runCurrent()
        coordinator.cancelSwrSweep()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(SwrSweepStatus.ABORTED, coordinator.uiState.value.swrSweepState.status)
        assertFalse(transport.pttOn)
        assertEquals(14_270_000L, transport.currentFreqHz)
        assertEquals(180, transport.currentPowerRaw)

        // 2. 模拟扫频中按下 PTT
        assertTrue(coordinator.startSwrSweep(stepHz = 50_000L, pointCount = 11, powerPercent = 5))
        advanceTimeBy(150L)
        runCurrent()
        coordinator.onPttPressed()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(SwrSweepStatus.ABORTED, coordinator.uiState.value.swrSweepState.status)
        assertFalse(transport.pttOn)
        coordinator.onPttReleased()

        // 3. 模拟 Activity 退后台
        assertTrue(coordinator.startSwrSweep(stepHz = 50_000L, pointCount = 11, powerPercent = 5))
        advanceTimeBy(150L)
        runCurrent()
        coordinator.setUiForeground(false)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(SwrSweepStatus.ABORTED, coordinator.uiState.value.swrSweepState.status)
        assertFalse(transport.pttOn)
        coordinator.setUiForeground(true)

        // 4. 模拟链路断开
        assertTrue(coordinator.startSwrSweep(stepHz = 50_000L, pointCount = 11, powerPercent = 5))
        advanceTimeBy(150L)
        runCurrent()
        coordinator.disconnect()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(SwrSweepStatus.ABORTED, coordinator.uiState.value.swrSweepState.status)
        assertFalse(transport.pttOn)
        assertTrue(transport.sentFrames.any { it.command == 0x1C && it.subCommand == 0x00 && it.data.contentEquals(byteArrayOf(0x00)) })
    }
}
