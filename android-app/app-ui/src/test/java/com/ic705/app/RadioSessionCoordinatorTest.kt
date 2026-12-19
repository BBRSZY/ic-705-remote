package com.ic705.app

import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.CivReplies
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Frequency
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.state.PttRequestResult
import com.ic705.protocol.state.PttSource
import com.ic705.protocol.state.TxAbortReason
import com.ic705.protocol.state.TxCommand
import com.ic705.protocol.state.TxSafetyConfig
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.PttCommandChannel
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioSessionCoordinatorTest {

    private class FakeTransport(
        override val kind: TransportKind = TransportKind.BLUETOOTH_SPP,
        override val capabilities: TransportCapabilities = TransportCapabilities(audio = false, scope = false),
        override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
    ) : RadioTransport, PttCommandChannel {
        val mutableState = MutableStateFlow(LinkState.DISCONNECTED)
        override val state: StateFlow<LinkState> = mutableState

        override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 32)
        val mutableIncoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        override val incoming: SharedFlow<CivFrame> = mutableIncoming
        val mutableHeartbeats = MutableSharedFlow<Long>(extraBufferCapacity = 32)
        override val heartbeats: SharedFlow<Long> = mutableHeartbeats

        val sentFrames = mutableListOf<CivFrame>()
        val dispatchedPtt = mutableListOf<TxCommand>()

        override suspend fun connect(config: TransportConfig): Boolean {
            mutableState.value = LinkState.READY
            return true
        }

        override suspend fun disconnect() {
            mutableState.value = LinkState.DISCONNECTED
        }

        override suspend fun send(frame: CivFrame): Boolean {
            sentFrames += frame
            return true
        }

        override fun dispatch(command: TxCommand) {
            dispatchedPtt += command
        }
    }

    private inline fun TestScope.withCoordinator(
        noinline clock: () -> Long = { 1_000L },
        safetyConfig: TxSafetyConfig = TxSafetyConfig(),
        block: (RadioSessionCoordinator, TestScope) -> Unit
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val coordinator = RadioSessionCoordinator(
            clock = clock,
            safetyConfig = safetyConfig,
            scope = scope,
            audioEngine = null
        )
        try {
            block(coordinator, scope)
        } finally {
            coordinator.release()
            scope.cancel()
        }
    }

    @Test(timeout = 10_000L)
    fun readyWithoutRealPacketRefusesPttAndSilentLinkTimeoutAbortsTx() = runTest {
        var now = 1_000L
        withCoordinator(
            clock = { now },
            safetyConfig = TxSafetyConfig(heartbeatTimeoutMs = 1_000L)
        ) { coordinator, scope ->
            val fake = FakeTransport()

            coordinator.connect(fake, TransportConfig.Bluetooth(address = "00:11:22:33:44:55"))
            scope.runCurrent()
            assertEquals(LinkState.READY, coordinator.uiState.value.linkState)

            // 链路虽为 READY，但尚未收到任何真实电台回包时，必须拒绝发射
            assertEquals(PttRequestResult.REFUSED_NO_LINK, coordinator.onPttPressed())

            // 模拟收到一次真实电台回包，允许进入发射态
            fake.mutableHeartbeats.emit(now)
            scope.runCurrent()
            assertEquals(PttRequestResult.STARTED, coordinator.onPttPressed())
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)
            assertTrue(fake.dispatchedPtt.any { it.pttOn })

            // 保持 LinkState.READY 不变（模拟蓝牙/网络假死但底层流未抛出异常），停止回包并推进时间超过 1000ms
            now += 1_200L
            scope.advanceTimeBy(250L)
            scope.runCurrent()

            val txState = coordinator.uiState.value.txState
            assertTrue("停止回包超时后必须中止发射，实际：$txState", txState is TxState.Aborted)
            assertEquals(TxAbortReason.LINK_LOST, (txState as TxState.Aborted).reason)
            assertTrue("必须入队并下发停发命令 (pttOn=false)", fake.dispatchedPtt.any { !it.pttOn })
        }
    }

    @Test(timeout = 10_000L)
    fun dynamicCivAddressIsPropagatedToAllCommands() = runTest {
        withCoordinator { coordinator, scope ->
            val fake = FakeTransport(
                kind = TransportKind.WIFI_UDP,
                capabilities = TransportCapabilities(audio = true, scope = true),
                radioCivAddress = 0xB4
            )

            coordinator.setModuleVisibility(showMeters = true, showScope = true, showFunctionsAndLevels = true)
            coordinator.connect(fake, TransportConfig.Wifi(host = "192.168.59.1", user = "testuser", password = "testpass"))
            scope.runCurrent()
            assertEquals(0xB4, coordinator.uiState.value.radioCivAddress)

            coordinator.setFrequency(14_074_000L)
            scope.runCurrent()
            assertFalse(fake.sentFrames.isEmpty())
            assertTrue("所有发出的 CI-V 指令目标地址都应透传为 0xB4", fake.sentFrames.all { it.to == 0xB4 })
        }
    }

    @Test(timeout = 10_000L)
    fun hardwarePttBroadcastAndForegroundDeduplicateCleanly() = runTest {
        val now = 1_000L
        withCoordinator(clock = { now }) { coordinator, scope ->
            val fake = FakeTransport()

            coordinator.connect(fake, TransportConfig.Bluetooth(address = "00:11:22:33:44:55"))
            scope.runCurrent()
            fake.mutableHeartbeats.emit(now)
            scope.runCurrent()

            // 通过广播路径按下实体 KEYCODE_PTT（假设厂家运行时赋值为 295）
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(295, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
                )
            )
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)
            assertEquals(PttSource.BROADCAST, (coordinator.uiState.value.txState as TxState.Transmitting).source)
            assertEquals(1, fake.dispatchedPtt.count { it.pttOn })

            // 同一按压期间，前台路径再次收到 DOWN 必须去重消费（返回 true 阻止透传，但不得二次起发）
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(295, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            assertEquals(1, fake.dispatchedPtt.count { it.pttOn })

            // 松开实体键，立即下发 PTT OFF 并回到 Idle
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(295, "KEYCODE_PTT", isDown = false, repeatCount = 0, path = PttKeyPath.BROADCAST)
                )
            )
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)
            assertTrue(fake.dispatchedPtt.any { !it.pttOn })
        }
    }

    @Test(timeout = 10_000L)
    fun customSlotRoutingHandlesUnconnectedBluetoothAndActionsSafely() = runTest {
        withCoordinator { coordinator, scope ->
            coordinator.restoreCustomSlots(
                listOf(
                    CustomSlotConfig(1, keyCode = 156, keyName = "KEYCODE_DVR", action = CustomKeyAction.FREQ_UP),
                    CustomSlotConfig(2, keyCode = 212, keyName = "KEYCODE_CAMERA", action = CustomKeyAction.TOGGLE_NR),
                    CustomSlotConfig(3, keyCode = 167, keyName = "KEYCODE_MEDIA_RECORD", action = CustomKeyAction.TOGGLE_RX_MUTE)
                )
            )

            // 未连接电台时按下侧键：消费事件但不崩溃、不发任何指令
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(156, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            coordinator.onHardwareKeyEvent(
                PttKeyEvent(156, "KEYCODE_DVR", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
            )

            // 连上蓝牙 SPP 模式并喂入初始频率
            val fake = FakeTransport(
                kind = TransportKind.BLUETOOTH_SPP,
                capabilities = TransportCapabilities(audio = false, scope = false)
            )
            coordinator.connect(fake, TransportConfig.Bluetooth(address = "00:11:22:33:44:55"))
            scope.runCurrent()
            coordinator.setFrequency(14_074_000L)
            scope.runCurrent()
            fake.sentFrames.clear()

            // 通道 1：频率 +1 步进（默认 1000 Hz）
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(156, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertEquals(14_075_000L, coordinator.uiState.value.frequencyHz)
            assertTrue(fake.sentFrames.any { it.command == 0x05 })

            // 通道 2：NR 降噪开关
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(212, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertTrue(coordinator.uiState.value.nr)
            assertTrue(fake.sentFrames.any { it.command == 0x16 && it.subCommand == CivCommands.FUNC_NR })

            // 通道 3：蓝牙模式下触发本地静音应安全忽略，不崩溃也不改 rxMuted
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(167, "KEYCODE_MEDIA_RECORD", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            assertFalse(coordinator.uiState.value.rxMuted)
        }
    }

    @Test(timeout = 10_000L)
    fun hidingScopeAndMetersStopsAndResumesRadioStreams() = runTest {
        withCoordinator { coordinator, scope ->
            val fake = FakeTransport(
                kind = TransportKind.WIFI_UDP,
                capabilities = TransportCapabilities(audio = true, scope = true)
            )
            val collectedSweeps = mutableListOf<Long>()
            val sweepJob = scope.launch {
                coordinator.sweeps.collect { collectedSweeps += it.centerHz }
            }

            coordinator.setModuleVisibility(showMeters = true, showScope = true, showFunctionsAndLevels = true)
            coordinator.connect(fake, TransportConfig.Wifi(host = "192.168.59.1", user = "testuser", password = "testpass"))
            // 推进时间完成 11 条初始查询（11 * 45ms = 495ms）并触发频谱订阅与仪表轮询
            scope.advanceTimeBy(700L)
            scope.runCurrent()

            assertFalse(
                "绝不允许发送 0x27 10（以免改变实体电台本机屏幕频谱开关）",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x10 }
            )
            assertTrue(
                "Wi-Fi 就绪且开启频谱时应打开频谱数据输出 0x27 11",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 1 }
            )
            assertTrue(
                "显示多用表时应周期发送 0x15 读取仪表",
                fake.sentFrames.any { it.command == 0x15 }
            )

            // 隐藏频谱与多用表：应立即取消 0x27 11 数据输出，且不再轮询 0x15，绝不发 0x27 10
            fake.sentFrames.clear()
            coordinator.setModuleVisibility(showMeters = false, showScope = false)
            scope.runCurrent()

            assertTrue(
                "隐藏频谱应立即发送 0x27 11=0 停止数据输出",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 0 }
            )
            assertFalse(
                "隐藏频谱绝不得发送 0x27 10=0",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x10 }
            )

            // 幂等防重：再次设置隐藏不应重复发关闭指令
            val countAfterHide = fake.sentFrames.count { it.command == 0x27 }
            coordinator.setModuleVisibility(showMeters = false, showScope = false)
            scope.runCurrent()
            assertEquals(countAfterHide, fake.sentFrames.count { it.command == 0x27 })

            // 推进时间确认不再轮询 0x15 多用表
            fake.sentFrames.clear()
            scope.advanceTimeBy(1_500L)
            scope.runCurrent()
            assertFalse("隐藏多用表期间不得轮询 0x15", fake.sentFrames.any { it.command == 0x15 })
            assertTrue("隐藏频谱期间不应分发扫频事件", collectedSweeps.isEmpty())

            // 重新打开频谱与多用表：应自动恢复 0x27 11 数据输出与 0x15 轮询，仍绝不发 0x27 10
            fake.sentFrames.clear()
            coordinator.setModuleVisibility(showMeters = true, showScope = true)
            scope.advanceTimeBy(500L)
            scope.runCurrent()

            assertFalse(
                "恢复频谱绝不得发送 0x27 10=1",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x10 }
            )
            assertTrue(
                "重新显示频谱应恢复 0x27 11=1",
                fake.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 1 }
            )
            assertTrue(
                "重新显示多用表应恢复 0x15 仪表轮询",
                fake.sentFrames.any { it.command == 0x15 }
            )
            sweepJob.cancel()
        }
    }

    @Test(timeout = 10_000L)
    fun bluetoothForcesScopeAndAudioDisabledRegardlessOfVisibility() = runTest {
        withCoordinator { coordinator, scope ->
            val bt = FakeTransport(
                kind = TransportKind.BLUETOOTH_SPP,
                capabilities = TransportCapabilities(audio = false, scope = false)
            )
            coordinator.setModuleVisibility(showMeters = true, showScope = true, showFunctionsAndLevels = true)
            coordinator.connect(bt, TransportConfig.Bluetooth(address = "00:11:22:33:44:55"))
            scope.advanceTimeBy(700L)
            scope.runCurrent()

            assertFalse(coordinator.uiState.value.capabilities.scope)
            assertFalse(coordinator.uiState.value.capabilities.audio)
            assertFalse("蓝牙模式下禁止发送任何 0x27 频谱指令", bt.sentFrames.any { it.command == 0x27 })

            bt.sentFrames.clear()
            coordinator.setModuleVisibility(showScope = true)
            scope.runCurrent()
            assertFalse("蓝牙模式下切换频谱显隐开关仍不得发 0x27", bt.sentFrames.any { it.command == 0x27 })
        }
    }

    @Test(timeout = 10_000L)
    fun repeaterControlsAndReadOnlyMemoryChannelStepWorkOverBluetoothAndWifi() = runTest {
        withCoordinator { coordinator, scope ->
            val bt = FakeTransport(
                kind = TransportKind.BLUETOOTH_SPP,
                capabilities = TransportCapabilities(audio = false, scope = false)
            )
            coordinator.connect(bt, TransportConfig.Bluetooth(address = "00:11:22:33:44:55"))
            scope.advanceTimeBy(700L)
            scope.runCurrent()
            bt.sentFrames.clear()

            coordinator.setDuplexMode(DuplexMode.DUP_MINUS)
            coordinator.setOffsetFrequency(RepeaterPresets.UHF_OFFSET_HZ)
            coordinator.setToneMode(ToneMode.TONE)
            coordinator.setToneFrequency(885)
            coordinator.setDtcs(23, DtcsPolarity.NORMAL_REVERSE)
            scope.runCurrent()

            assertEquals(DuplexMode.DUP_MINUS, coordinator.uiState.value.duplexMode)
            assertEquals(5_000_000L, coordinator.uiState.value.offsetHz)
            assertEquals(ToneMode.TONE, coordinator.uiState.value.toneMode)
            assertEquals(885, coordinator.uiState.value.toneTenthsHz)
            assertEquals(23, coordinator.uiState.value.dtcsCode)
            assertEquals(DtcsPolarity.NORMAL_REVERSE, coordinator.uiState.value.dtcsPolarity)
            assertTrue(bt.sentFrames.any { it.command == 0x0F && it.data.firstOrNull()?.toInt() == DuplexMode.DUP_MINUS.wire })
            assertTrue(bt.sentFrames.any { it.command == 0x0D })
            assertTrue(bt.sentFrames.any { it.command == 0x1B && it.subCommand == 0x00 })
            assertTrue(bt.sentFrames.any { it.command == 0x1B && it.subCommand == 0x02 })

            // 只读扫描 1A 00 严禁出现写操作（只允许 3 字节查询参数，不允许 0x09/0x0A/0x0B）
            bt.sentFrames.clear()
            coordinator.scanMemoryChannels(group = 0, range = 1..2)
            scope.advanceTimeBy(300L)
            scope.runCurrent()
            val memQueries = bt.sentFrames.filter { it.command == 0x1A && it.subCommand == 0x00 }
            assertEquals(2, memQueries.size)
            assertTrue(memQueries.all { it.data.size == 3 })
            assertFalse(bt.sentFrames.any { it.command in listOf(0x09, 0x0A, 0x0B) })

            // 模拟收到 1A 00 信道 2 回帧
            val freqBytes = Frequency.encode(439_460_000L)
            val toneBytes = RepeaterPresets.encodeToneFrequency(885)
            val dtcsBytes = RepeaterPresets.encodeDtcs(23, DtcsPolarity.NORMAL_NORMAL)
            val memReply = CivFrame(
                to = CivFrame.ADDRESS_CONTROLLER,
                from = CivFrame.ADDRESS_IC705,
                command = 0x1A,
                subCommand = 0x00,
                data = byteArrayOf(
                    0x00, 0x00, 0x02,
                    0x01,
                    freqBytes[0], freqBytes[1], freqBytes[2], freqBytes[3], freqBytes[4],
                    Mode.FM.wire.toByte(),
                    FilterSlot.FIL1.wire.toByte(),
                    0x01,
                    toneBytes[0], toneBytes[1], toneBytes[2],
                    toneBytes[0], toneBytes[1], toneBytes[2],
                    dtcsBytes[0], dtcsBytes[1], dtcsBytes[2]
                ) + "CITY-RPT".toByteArray(Charsets.US_ASCII)
            )
            bt.mutableIncoming.emit(memReply)
            scope.runCurrent()
            assertEquals(1, coordinator.uiState.value.memoryChannels.size)
            assertEquals("CITY-RPT", coordinator.uiState.value.memoryChannels[0].name)

            // 绑定 MEMORY_CH_UP / MEMORY_CH_DOWN / TOGGLE_VFO_MEMORY 侧键并触发切信道与模式切换
            coordinator.restoreCustomSlots(
                listOf(
                    CustomSlotConfig(1, 173, "KEYCODE_DVR", CustomKeyAction.MEMORY_CH_UP),
                    CustomSlotConfig(2, 27, "KEYCODE_CAMERA", CustomKeyAction.MEMORY_CH_DOWN),
                    CustomSlotConfig(3, 89, "KEYCODE_MEDIA_REWIND", CustomKeyAction.TOGGLE_VFO_MEMORY)
                )
            )
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.advanceTimeBy(300L)
            scope.runCurrent()
            assertTrue(coordinator.uiState.value.memoryMode)
            assertEquals(2, coordinator.uiState.value.memoryChannel)
            assertEquals("CITY-RPT", coordinator.uiState.value.memoryChannelName)

            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(89, "KEYCODE_MEDIA_REWIND", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.advanceTimeBy(200L)
            scope.runCurrent()
            assertFalse(coordinator.uiState.value.memoryMode)
        }
    }

    @Test(timeout = 10_000L)
    fun audioStatsThrottlesSteadyUpdatesAndEmitsImmediateReset() {
        val empty = com.ic705.audio.AudioStats(rxFrames = 0L, txFrames = 0L)
        val rx1 = com.ic705.audio.AudioStats(rxFrames = 1L, txFrames = 0L)
        val rx2 = com.ic705.audio.AudioStats(rxFrames = 2L, txFrames = 0L)
        val rx10 = com.ic705.audio.AudioStats(rxFrames = 10L, txFrames = 0L)

        // 0 -> >0 立即刷新
        assertTrue(RadioSessionCoordinator.shouldEmitAudioStats(empty, rx1, nowMs = 100L, lastEmitMs = 90L))
        // 稳态 350ms 内节流
        assertFalse(RadioSessionCoordinator.shouldEmitAudioStats(rx1, rx2, nowMs = 200L, lastEmitMs = 100L))
        assertFalse(RadioSessionCoordinator.shouldEmitAudioStats(rx1, rx2, nowMs = 449L, lastEmitMs = 100L))
        // 达到 350ms 放行
        assertTrue(RadioSessionCoordinator.shouldEmitAudioStats(rx1, rx10, nowMs = 450L, lastEmitMs = 100L))
        // rxFrames 归零立即刷新，不受 350ms 限制
        assertTrue(RadioSessionCoordinator.shouldEmitAudioStats(rx10, empty, nowMs = 460L, lastEmitMs = 450L))
    }

    @Test(timeout = 10_000L)
    fun foregroundBackgroundPausesAndResumesScopeAndMetersWithoutBlockingHeartbeatOrPtt() = runTest {
        withCoordinator { coordinator, scope ->
            val wifi = FakeTransport(
                kind = TransportKind.WIFI_UDP,
                capabilities = TransportCapabilities(audio = true, scope = true)
            )
            coordinator.setModuleVisibility(showMeters = true, showScope = true, showFunctionsAndLevels = true)
            coordinator.connect(wifi, TransportConfig.Wifi(host = "192.168.59.1", user = "u", password = "p"))
            scope.advanceTimeBy(700L)
            scope.runCurrent()

            // 前台已打开 0x27 与 0x15
            assertTrue(wifi.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 1 })
            assertTrue(wifi.sentFrames.any { it.command == 0x15 })

            // 切后台 / 息屏：立即关闭 0x27 频谱推送，并停止 0x15 轮询
            wifi.sentFrames.clear()
            coordinator.setUiForeground(false)
            scope.advanceTimeBy(400L)
            scope.runCurrent()
            assertTrue(wifi.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 0 })

            wifi.sentFrames.clear()
            scope.advanceTimeBy(500L)
            scope.runCurrent()
            assertFalse("后台期间不得继续轮询 0x15 多用表", wifi.sentFrames.any { it.command == 0x15 })

            // 后台期间心跳与 PTT 发射必须完全不受影响
            wifi.mutableHeartbeats.emit(1000L)
            scope.runCurrent()
            val pttDown = PttKeyEvent(286, "KEYCODE_PTT", isDown = true, repeatCount = 0, path = PttKeyPath.BROADCAST)
            assertTrue(coordinator.onHardwareKeyEvent(pttDown))
            scope.runCurrent()
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)
            val pttUp = PttKeyEvent(286, "KEYCODE_PTT", isDown = false, repeatCount = 0, path = PttKeyPath.BROADCAST)
            assertTrue(coordinator.onHardwareKeyEvent(pttUp))
            scope.runCurrent()
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)

            // 用户隐藏多用表后回前台：只恢复 0x27 频谱，不恢复 0x15 多用表
            coordinator.setModuleVisibility(showMeters = false, showScope = true, showFunctionsAndLevels = true)
            wifi.sentFrames.clear()
            coordinator.setUiForeground(true)
            scope.advanceTimeBy(400L)
            scope.runCurrent()
            assertTrue(wifi.sentFrames.any { it.command == 0x27 && it.subCommand == 0x11 && it.data.firstOrNull()?.toInt() == 1 })
            assertFalse("用户隐藏多用表后回前台不得恢复 0x15", wifi.sentFrames.any { it.command == 0x15 })
        }
    }

    @Test(timeout = 10_000L)
    fun txAudioSourceDegradesSafelyBelowApi29OnRevokeAndWhenFileMissing() = runTest {
        withCoordinator { coordinator, scope ->
            val wifi = FakeTransport(
                kind = TransportKind.WIFI_UDP,
                capabilities = TransportCapabilities(audio = true, scope = true)
            )
            coordinator.connect(wifi, TransportConfig.Wifi(host = "192.168.59.1", user = "u", password = "p"))
            scope.advanceTimeBy(700L)
            scope.runCurrent()

            // 1. API < 29（supportsPlaybackBridge = false）拒绝启用 APP_PLAYBACK_BRIDGE 并自动回退 MIC
            coordinator.applyTxAudioSourceSettings(
                supportsPlaybackBridge = false,
                mode = com.ic705.audio.TxAudioSourceKind.APP_PLAYBACK_BRIDGE,
                gainDb = 0,
                fileUri = null,
                fileName = null,
                loopEnabled = false,
                projectionReady = false
            )
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)
            assertFalse(coordinator.setTxAudioSourceMode(com.ic705.audio.TxAudioSourceKind.APP_PLAYBACK_BRIDGE))
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)

            // 2. 选择本地音频文件但未选文件时，按 PTT 必须安全拒绝发射
            assertTrue(coordinator.setTxAudioSourceMode(com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE))
            assertEquals(PttRequestResult.REFUSED_ABORTED, coordinator.onPttPressed(PttSource.PTT_BUTTON))
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)

            // 选定文件后，即使 hasRecordAudioPermission=false 也可发射
            coordinator.setRecordAudioPermission(false)
            coordinator.setLocalAudioFile("content://media/external/audio/9", "test.wav")
            wifi.mutableHeartbeats.emit(1000L)
            scope.runCurrent()
            assertEquals(PttRequestResult.STARTED, coordinator.onPttPressed(PttSource.PTT_BUTTON))
            coordinator.onPttReleased()
            scope.runCurrent()

            // 3. API >= 29 开启应用内录并处于发射态时，MediaProjection onStop/撤销立即停发并自动回退 MIC
            coordinator.setRecordAudioPermission(true)
            coordinator.applyTxAudioSourceSettings(
                supportsPlaybackBridge = true,
                mode = com.ic705.audio.TxAudioSourceKind.APP_PLAYBACK_BRIDGE,
                gainDb = 3,
                fileUri = null,
                fileName = null,
                loopEnabled = false,
                projectionReady = true
            )
            assertEquals(PttRequestResult.STARTED, coordinator.onPttPressed(PttSource.PTT_BUTTON))
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)

            coordinator.onMediaProjectionRevoked("授权被撤销")
            scope.runCurrent()
            assertFalse(coordinator.uiState.value.mediaProjectionReady)
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)
        }
    }

    @Test(timeout = 10_000L)
    fun voiceTxSlotTriggerPlayEndRestoreInterruptAndEmptyGuard() = runTest {
        withCoordinator { coordinator, scope ->
            val wifi = FakeTransport(
                kind = TransportKind.WIFI_UDP,
                capabilities = TransportCapabilities(audio = true, scope = true)
            )
            coordinator.connect(wifi, TransportConfig.Wifi(host = "192.168.59.1", user = "u", password = "p"))
            scope.advanceTimeBy(700L)
            scope.runCurrent()
            wifi.mutableHeartbeats.emit(1000L)
            scope.runCurrent()

            // 配置 T1 音频文件，T2 为空；通道 1 绑定 T1，通道 2 绑定 T2
            coordinator.setTxAudioSlot(1, "content://audio/t1", "HF CQCQ.wav")
            coordinator.restoreCustomSlots(
                listOf(
                    CustomSlotConfig(1, 173, "KEYCODE_DVR", CustomKeyAction.TX_AUDIO_SLOT_1),
                    CustomSlotConfig(2, 27, "KEYCODE_CAMERA", CustomKeyAction.TX_AUDIO_SLOT_2)
                )
            )
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)

            // 1. 按空槽位 T2 实体键：安全拒绝且不触发 PTT
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(27, "KEYCODE_CAMERA", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)
            assertEquals(null, coordinator.uiState.value.activeVoiceTxSlot)

            // 2. 按 T1 实体键（按下后松开，实现一键触发）：临时切为 LOCAL_AUDIO_FILE + activeVoiceTxSlot=1 + 自动触发发射
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)
            assertEquals(1, coordinator.uiState.value.activeVoiceTxSlot)
            assertEquals(com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE, coordinator.uiState.value.txAudioSourceMode)

            // 3. 播完自动停发并还原原音源 MIC
            coordinator.onVoiceTxPlaybackEnded()
            scope.runCurrent()
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)
            assertEquals(null, coordinator.uiState.value.activeVoiceTxSlot)
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)

            // 4. 再次触发 T1 并在播放途中按同一实体键立即中断、停发、还原音源
            wifi.mutableHeartbeats.emit(700L)
            scope.runCurrent()
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertTrue(coordinator.uiState.value.txState is TxState.Transmitting)

            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = true, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            assertTrue(
                coordinator.onHardwareKeyEvent(
                    PttKeyEvent(173, "KEYCODE_DVR", isDown = false, repeatCount = 0, path = PttKeyPath.FOREGROUND_KEY)
                )
            )
            scope.runCurrent()
            assertEquals(TxState.Idle, coordinator.uiState.value.txState)
            assertEquals(null, coordinator.uiState.value.activeVoiceTxSlot)
            assertEquals(com.ic705.audio.TxAudioSourceKind.MIC, coordinator.uiState.value.txAudioSourceMode)
        }
    }
}
