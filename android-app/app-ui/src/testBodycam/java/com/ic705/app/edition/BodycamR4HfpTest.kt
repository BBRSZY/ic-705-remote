package com.ic705.app.edition

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import com.ic705.app.RadioSessionCoordinator
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.DataOffModInput
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BodycamR4HfpTest {

    class ProxyWithDeviceParam {
        var connectedCalls = 0
        var disconnectedCalls = 0

        @Suppress("unused")
        fun connectAudio(device: BluetoothDevice): Boolean {
            connectedCalls++
            return true
        }

        @Suppress("unused")
        fun disconnectAudio(device: BluetoothDevice): Boolean {
            disconnectedCalls++
            return false
        }
    }

    class ProxyNoArgs {
        var connectedCalls = 0
        var disconnectedCalls = 0

        @Suppress("unused")
        fun connectAudio(): Boolean {
            connectedCalls++
            return true
        }

        @Suppress("unused")
        fun disconnectAudio(): Boolean {
            disconnectedCalls++
            return true
        }
    }

    class ProxySecurityDenied {
        @Suppress("unused")
        fun connectAudio(): Boolean {
            throw SecurityException("Need BLUETOOTH_PRIVILEGED")
        }
    }

    @Test
    fun reflectionSupportsBothSignaturesAndCapturesSecurityException() {
        val noArgProxy = ProxyNoArgs()
        val r1 = BodycamBluetoothHfpController.invokeAudioMethod(noArgProxy, "connectAudio", null)
        assertTrue(r1 is HfpReflectionCallResult.Success && r1.returnedTrue)
        assertEquals("connectAudio()", (r1 as HfpReflectionCallResult.Success).signatureUsed)
        assertEquals(1, noArgProxy.connectedCalls)

        val r2 = BodycamBluetoothHfpController.invokeAudioMethod(noArgProxy, "disconnectAudio", null)
        assertTrue(r2 is HfpReflectionCallResult.Success && r2.returnedTrue)
        assertEquals(1, noArgProxy.disconnectedCalls)

        val secProxy = ProxySecurityDenied()
        val r3 = BodycamBluetoothHfpController.invokeAudioMethod(secProxy, "connectAudio", null)
        assertTrue(r3 is HfpReflectionCallResult.SecurityDenied)
        assertTrue((r3 as HfpReflectionCallResult.SecurityDenied).message.contains("BLUETOOTH_PRIVILEGED"))

        val withParamProxy = ProxyWithDeviceParam()
        // 无 device 实例时，带参方法不会被误匹配，返回 Failed(NoSuchMethodException)
        val r4 = BodycamBluetoothHfpController.invokeAudioMethod(withParamProxy, "connectAudio", null)
        assertTrue(r4 is HfpReflectionCallResult.Failed)
    }

    @Test
    fun uiStateFormatsAudioStateAndDetailsClearly() {
        val state = BodycamHfpUiState(
            proxyReady = true,
            connectedDeviceName = "ICOM BT(IC-705)",
            connectedDeviceAddress = "00:11:22:33:44:55",
            connectionState = BluetoothProfile.STATE_CONNECTED,
            audioState = BodycamBluetoothHfpController.STATE_AUDIO_CONNECTED,
            lastDetail = "音频状态变更: 0 -> 2 (CONNECTED)"
        )
        val summary = state.formatSummary()
        assertTrue(summary.contains("ICOM BT(IC-705)"))
        assertTrue(summary.contains("00:11:22:33:44:55"))
        assertTrue(summary.contains("mAudioState=2 (CONNECTED)"))
        assertFalse(summary.contains("UNKNOWN"))
    }

    @Test
    fun micPathRepairVerifiesReadbackAndRetriesOnHalOverwrite() {
        var readCount = 0
        val fakeShell = object : RootShellExecutor {
            override fun writeSysfs(path: String, value: String): Boolean = true
            override fun readSysfs(path: String): String? = null
            override fun writeMultiple(commands: List<Pair<String, String>>): Boolean = true
            override fun execCommand(command: String): String? {
                return if (command.contains("tinymix 27 4")) {
                    ""
                } else {
                    readCount++
                    // 第一次读回模拟被 HAL 晚到覆盖为 0，第二次重写入后读回 4
                    val adc = if (readCount == 1) 0 else 4
                    "ADC=ADC1 Volume: $adc (range 0->8)\nMAIN=1\nHEC=1\n"
                }
            }

            override fun close() {}
        }

        val res = BodycamBluetoothHfpController.repairAndVerifyHfpMicPath(fakeShell)
        assertTrue(res.verifiedOk)
        assertTrue(res.retriedAfterOverwrite)
        assertEquals(4, res.adc1Volume)
        assertEquals(1, res.mainMicSwitch)
        assertEquals(1, res.hecMicSwitch)
    }

    @Test
    fun micPathRepairReportsFailureWhenReadbackMismatchPersists() {
        val failingShell = object : RootShellExecutor {
            override fun writeSysfs(path: String, value: String): Boolean = true
            override fun readSysfs(path: String): String? = null
            override fun writeMultiple(commands: List<Pair<String, String>>): Boolean = true
            override fun execCommand(command: String): String? {
                return if (command.contains("tinymix 27 4")) {
                    ""
                } else {
                    "ADC=ADC1 Volume: 0\nMAIN=0\nHEC=1\n"
                }
            }

            override fun close() {}
        }

        val res = BodycamBluetoothHfpController.repairAndVerifyHfpMicPath(failingShell)
        assertFalse(res.verifiedOk)
        assertTrue(res.retriedAfterOverwrite)
        assertEquals(0, res.adc1Volume)
        assertEquals(0, res.mainMicSwitch)
    }

    private class FakeCivTransport(
        override val kind: TransportKind,
        override val capabilities: TransportCapabilities,
        private val onCivSent: (CivFrame, MutableSharedFlow<CivFrame>) -> Unit
    ) : RadioTransport {
        override val radioCivAddress: Int = CivFrame.ADDRESS_IC705
        val mutableState = MutableStateFlow(LinkState.DISCONNECTED)
        override val state: StateFlow<LinkState> = mutableState
        override val logs: SharedFlow<TransportLog> = MutableSharedFlow(extraBufferCapacity = 16)
        val mutableIncoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 32)
        override val incoming: SharedFlow<CivFrame> = mutableIncoming
        override val heartbeats: SharedFlow<Long> = MutableSharedFlow(extraBufferCapacity = 16)

        val sentFrames = mutableListOf<CivFrame>()

        override suspend fun connect(config: TransportConfig): Boolean {
            mutableState.value = LinkState.READY
            return true
        }

        override suspend fun disconnect() {
            mutableState.value = LinkState.DISCONNECTED
        }

        override suspend fun send(frame: CivFrame): Boolean {
            sentFrames += frame
            onCivSent(frame, mutableIncoming)
            return true
        }
    }

    private val noopShell = object : RootShellExecutor {
        override fun writeSysfs(path: String, value: String): Boolean = true
        override fun readSysfs(path: String): String? = null
        override fun writeMultiple(commands: List<Pair<String, String>>): Boolean = true
        override fun close() {}
    }

    @Test
    fun bluetoothSyncsDataOffModAndRestoresOriginalBeforeDisconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var currentRigMod = DataOffModInput.WLAN.wire
        val btTransport = FakeCivTransport(
            kind = TransportKind.BLUETOOTH_SPP,
            capabilities = TransportCapabilities(audio = false, scope = false)
        ) { frame, incoming ->
            if (frame.command == 0x1A && frame.subCommand == 0x05 &&
                frame.data.size == 2 && frame.data[0].toInt() == 0x01 && frame.data[1].toInt() == 0x18
            ) {
                incoming.tryEmit(
                    CivFrame(
                        0xE0, 0xA4, 0x1A, 0x05,
                        byteArrayOf(0x01, 0x18, currentRigMod.toByte())
                    )
                )
            } else if (frame.command == 0x1A && frame.subCommand == 0x05 &&
                frame.data.size == 3 && frame.data[0].toInt() == 0x01 && frame.data[1].toInt() == 0x18
            ) {
                currentRigMod = frame.data[2].toInt() and 0xFF
                incoming.tryEmit(CivFrame(0xE0, 0xA4, 0xFB))
            }
        }
        val coordinator = RadioSessionCoordinator(scope = scope, audioEngine = null)
        val ctrl = BodycamBluetoothHfpController(
            coordinator = coordinator,
            shell = noopShell,
            scope = scope,
            initialAutoConnectAudio = false,
            initialAutoSyncDataOffMod = true
        )
        coordinator.connect(btTransport, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))

        // 1. 蓝牙连台：先读原值 03(WLAN) -> 缓存 -> 写 02(MIC,USB) -> 校验
        ctrl.syncDataOffModOnBluetoothReady()
        assertEquals(DataOffModInput.MIC_USB.wire, currentRigMod)
        assertTrue(ctrl.uiState.value.modInputStatus.contains("WLAN"))
        assertTrue(ctrl.uiState.value.modInputStatus.contains("MIC,USB"))

        // 2. 主动断开前趁链路未断恢复原值 03(WLAN)
        ctrl.restoreDataOffModBeforeDisconnect(TransportKind.BLUETOOTH_SPP)
        assertEquals(DataOffModInput.WLAN.wire, currentRigMod)
        assertTrue(btTransport.sentFrames.any {
            it.command == 0x1A && it.subCommand == 0x05 && it.data.contentEquals(byteArrayOf(0x01, 0x18, 0x03))
        })

        ctrl.shutdown()
        coordinator.disconnectBlocking()
        scope.cancel()
    }

    @Test
    fun syncAbortsWriteWhenPreReadValidationFails() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val btTransport = FakeCivTransport(
            kind = TransportKind.BLUETOOTH_SPP,
            capabilities = TransportCapabilities(audio = false, scope = false)
        ) { frame, incoming ->
            if (frame.command == 0x1A && frame.subCommand == 0x05 && frame.data.size == 2) {
                // 负向校验：电台回错菜单号 01 19 03，必须拒写
                incoming.tryEmit(CivFrame(0xE0, 0xA4, 0x1A, 0x05, byteArrayOf(0x01, 0x19, 0x03)))
            }
        }
        val coordinator = RadioSessionCoordinator(scope = scope, audioEngine = null)
        val ctrl = BodycamBluetoothHfpController(
            coordinator = coordinator,
            shell = noopShell,
            scope = scope,
            initialAutoConnectAudio = false,
            initialAutoSyncDataOffMod = true
        )
        coordinator.connect(btTransport, TransportConfig.Bluetooth("00:11:22:33:44:55", "IC-705"))

        val beforeCount = btTransport.sentFrames.count { it.command == 0x1A && it.subCommand == 0x05 && it.data.size == 3 }
        assertEquals(0, beforeCount)

        ctrl.syncDataOffModOnBluetoothReady()
        val writeCount = btTransport.sentFrames.count {
            it.command == 0x1A && it.subCommand == 0x05 && it.data.size == 3
        }
        assertEquals(0, writeCount)
        assertTrue(ctrl.uiState.value.modInputStatus.contains("跳过写入"))

        ctrl.shutdown()
        coordinator.disconnectBlocking()
        scope.cancel()
    }

    @Test
    fun wifiReadyRestoresDataOffModToWlanWhenNeeded() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var currentRigMod = DataOffModInput.MIC_USB.wire
        val wifiTransport = FakeCivTransport(
            kind = TransportKind.WIFI_UDP,
            capabilities = TransportCapabilities(audio = true, scope = true)
        ) { frame, incoming ->
            if (frame.command == 0x1A && frame.subCommand == 0x05 && frame.data.size == 2) {
                incoming.tryEmit(
                    CivFrame(
                        0xE0, 0xA4, 0x1A, 0x05,
                        byteArrayOf(0x01, 0x18, currentRigMod.toByte())
                    )
                )
            } else if (frame.command == 0x1A && frame.subCommand == 0x05 && frame.data.size == 3) {
                currentRigMod = frame.data[2].toInt() and 0xFF
                incoming.tryEmit(CivFrame(0xE0, 0xA4, 0xFB))
            }
        }
        val coordinator = RadioSessionCoordinator(scope = scope, audioEngine = null)
        val ctrl = BodycamBluetoothHfpController(
            coordinator = coordinator,
            shell = noopShell,
            scope = scope,
            initialAutoConnectAudio = false,
            initialAutoSyncDataOffMod = true
        )
        coordinator.connect(wifiTransport, TransportConfig.Wifi("192.0.2.10", 50001, "ic705", "testpass"))

        ctrl.syncDataOffModOnWifiReady()
        assertEquals(DataOffModInput.WLAN.wire, currentRigMod)
        assertTrue(ctrl.uiState.value.modInputStatus.contains("切回 WLAN"))

        ctrl.shutdown()
        coordinator.disconnectBlocking()
        scope.cancel()
    }

    @Test
    fun bluetoothLocalTxInjectorMutesMicMixerAndRestoresInNonCancellable() = runBlocking {
        assertFalse(BodycamEditionProfile.supportsBluetoothLocalFileTx)
        val commands = mutableListOf<String>()
        val fakeShell = object : RootShellExecutor {
            override fun writeSysfs(path: String, value: String): Boolean = true
            override fun readSysfs(path: String): String? = null
            override fun writeMultiple(commands: List<Pair<String, String>>): Boolean = true
            override fun execCommand(command: String): String? {
                commands += command
                return when {
                    command.contains("RC1=") -> "RC1=0\nRC5=0\nRC700=0\nRB700=Off"
                    else -> "OK"
                }
            }
            override fun close() {}
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = RadioSessionCoordinator(scope = scope, audioEngine = null)
        var completedCount = 0
        var preparedCount = 0
        var streamOpenedCount = 0
        val injector = BodycamBluetoothLocalTxInjector(
            appContext = null,
            coordinator = coordinator,
            scope = scope,
            shell = fakeShell,
            ioDispatcher = Dispatchers.Unconfined,
            pcmDecoder = { _, _ ->
                assertEquals(0, preparedCount) // 必须先完成解码再进 PTT
                ByteArray(960)
            },
            pcmPlayer = { pcm, _, onStreamOpened ->
                assertEquals(1, preparedCount)
                assertEquals(960, pcm.size)
                onStreamOpened()
                streamOpenedCount++
                true
            }
        )
        injector.start(
            uriString = "content://test/t1.wav",
            gainDb = 0,
            onPreparedToTransmit = {
                preparedCount++
                true
            },
            onCompleted = {
                completedCount++
            }
        )

        assertEquals(1, preparedCount)
        assertEquals(1, streamOpenedCount)
        assertEquals(1, completedCount)
        assertTrue(commands.any { it.contains("tinymix 387 1") && it.contains("tinymix 391 1") && it.contains("tinymix 700 0") })
        assertTrue(commands.any { it.contains("tinymix 940 0") && it.contains("tinymix 944 0") })
        assertTrue(commands.any { it.contains("tinymix 700 1") && it.contains("tinymix 387 0") && it.contains("tinymix 391 0") })

        // 解码失败时绝不进入 PTT
        var failedPrepared = 0
        var failedError: String? = null
        val failInjector = BodycamBluetoothLocalTxInjector(
            appContext = null,
            coordinator = coordinator,
            scope = scope,
            shell = fakeShell,
            ioDispatcher = Dispatchers.Unconfined,
            pcmDecoder = { _, _ -> null }
        )
        failInjector.start(
            uriString = "content://test/bad.wav",
            gainDb = 0,
            onPreparedToTransmit = {
                failedPrepared++
                true
            },
            onCompleted = { err ->
                failedError = err
            }
        )
        assertEquals(0, failedPrepared)
        assertTrue(failedError?.contains("解码失败") == true)
        scope.cancel()
    }
}
