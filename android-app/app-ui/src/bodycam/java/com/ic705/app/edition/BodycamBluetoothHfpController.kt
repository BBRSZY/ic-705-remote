package com.ic705.app.edition

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.ic705.app.RadioSessionCoordinator
import com.ic705.protocol.civ.DataOffModInput
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException

data class BodycamHfpUiState(
    val proxyReady: Boolean = false,
    val autoConnectAudio: Boolean = true,
    val autoSyncDataOffMod: Boolean = true,
    val connectedDeviceName: String? = null,
    val connectedDeviceAddress: String? = null,
    val connectionState: Int = BluetoothProfile.STATE_DISCONNECTED,
    val audioState: Int = BodycamBluetoothHfpController.STATE_AUDIO_DISCONNECTED,
    val modInputStatus: String = "",
    val lastDetail: String = "未连接 HFP 设备"
) {
    fun formatSummary(): String {
        val dev = when {
            !connectedDeviceName.isNullOrBlank() && !connectedDeviceAddress.isNullOrBlank() ->
                "$connectedDeviceName ($connectedDeviceAddress)"
            !connectedDeviceAddress.isNullOrBlank() -> connectedDeviceAddress
            else -> "无"
        }
        val audioLabel = BodycamBluetoothHfpController.formatAudioState(audioState)
        val connLabel = BodycamBluetoothHfpController.formatConnectionState(connectionState)
        val modPart = if (modInputStatus.isNotBlank()) "\n$modInputStatus" else ""
        return "HFP设备: $dev | 链路: $connLabel | mAudioState=$audioState ($audioLabel)\n$lastDetail$modPart"
    }
}

sealed class HfpReflectionCallResult {
    data class Success(val returnedTrue: Boolean, val signatureUsed: String) : HfpReflectionCallResult()
    data class SecurityDenied(val message: String) : HfpReflectionCallResult()
    data class Failed(val message: String) : HfpReflectionCallResult()
}

data class HfpMicPathRepairResult(
    val verifiedOk: Boolean,
    val adc1Volume: Int?,
    val mainMicSwitch: Int?,
    val hecMicSwitch: Int?,
    val retriedAfterOverwrite: Boolean,
    val summary: String
)

/**
 * 阶段 R4.1 + R4.2 蓝牙 HFP Client（Profile=16）双向语音控制器（仅 bodycam 使用）：
 * - 反射调用 connect / connectAudio / disconnectAudio，兼容带 BluetoothDevice 参数与无参两种 Android 7.1.2 签名，并显式记录 SecurityException；
 * - 监听 AUDIO_STATE_CHANGED 与 CONNECTION_STATE_CHANGED 广播实时展示与落日志 mAudioState；
 * - R4.2：mAudioState=2 后延时 300ms 写 tinymix 27(ADC1 Volume=4) 与 FM2018 主麦开关，并读回校验防 HAL 晚到覆盖；
 * - R4.2：支持“蓝牙连台自动拉起 HFP 语音”持久化开关并保留手动开关兜底；蓝牙断开、切回 Wi-Fi 及 onTaskRemoved 时自动释放 SCO。
 */
class BodycamBluetoothHfpController(
    private val coordinator: RadioSessionCoordinator,
    private val shell: RootShellExecutor,
    private val scope: CoroutineScope,
    initialAutoConnectAudio: Boolean = true,
    initialAutoSyncDataOffMod: Boolean = true
) {
    private val _uiState = MutableStateFlow(
        BodycamHfpUiState(
            autoConnectAudio = initialAutoConnectAudio,
            autoSyncDataOffMod = initialAutoSyncDataOffMod
        )
    )
    val uiState: StateFlow<BodycamHfpUiState> = _uiState.asStateFlow()

    private val _feedback = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val feedback: SharedFlow<String> = _feedback.asSharedFlow()

    @Volatile
    private var autoConnectAudioEnabled: Boolean = initialAutoConnectAudio

    @Volatile
    private var autoSyncDataOffModEnabled: Boolean = initialAutoSyncDataOffMod

    @Volatile
    private var cachedPreBluetoothDataOffMod: DataOffModInput? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var bluetoothAdapter: BluetoothAdapter? = null

    @Volatile
    private var hfpProxy: Any? = null

    @Volatile
    private var receiverRegistered: Boolean = false

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var bluetoothLinkReady: Boolean = false

    @Volatile
    private var pendingAutoConnectAudioAfterSlc: Boolean = false

    private var linkObserverJob: Job? = null
    private var micRepairJob: Job? = null
    private var autoConnectJob: Job? = null
    private var modSyncJob: Job? = null

    init {
        coordinator.onBeforeDisconnect = { kind ->
            restoreDataOffModBeforeDisconnect(kind)
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != PROFILE_HEADSET_CLIENT || proxy == null) return
            hfpProxy = proxy
            coordinator.logExternalMessage("[R4蓝牙HFP] HeadsetClient 代理已就绪")
            refreshState()
            if (bluetoothLinkReady && autoConnectAudioEnabled) {
                scheduleAutoConnectHfp()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != PROFILE_HEADSET_CLIENT) return
            hfpProxy = null
            connectedDevice = null
            pendingAutoConnectAudioAfterSlc = false
            _uiState.value = _uiState.value.copy(
                proxyReady = false,
                connectionState = BluetoothProfile.STATE_DISCONNECTED,
                audioState = STATE_AUDIO_DISCONNECTED,
                lastDetail = "HeadsetClient 代理已断开"
            )
            coordinator.logExternalMessage("[R4蓝牙HFP] HeadsetClient 代理已断开")
        }
    }

    private val hfpReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            val prevState = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
            val newState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            val devDesc = formatDeviceDesc(device)

            when (intent.action) {
                ACTION_AUDIO_STATE_CHANGED -> {
                    val audioLabel = formatAudioState(newState)
                    val msg = "音频状态变更: $prevState -> $newState ($audioLabel) 设备=$devDesc"
                    coordinator.logExternalMessage("[R4蓝牙HFP] $msg")
                    if (device != null) {
                        connectedDevice = device
                    }
                    _uiState.value = _uiState.value.copy(
                        proxyReady = hfpProxy != null,
                        connectedDeviceName = device?.name ?: _uiState.value.connectedDeviceName,
                        connectedDeviceAddress = device?.address ?: _uiState.value.connectedDeviceAddress,
                        audioState = if (newState >= 0) newState else _uiState.value.audioState,
                        lastDetail = msg
                    )
                    if (newState == STATE_AUDIO_CONNECTED) {
                        scheduleMicPathRepair()
                    } else if (newState == STATE_AUDIO_DISCONNECTED) {
                        micRepairJob?.cancel()
                    }
                }

                ACTION_CONNECTION_STATE_CHANGED -> {
                    val connLabel = formatConnectionState(newState)
                    val msg = "链路状态变更: $prevState -> $newState ($connLabel) 设备=$devDesc"
                    coordinator.logExternalMessage("[R4蓝牙HFP] $msg")
                    if (newState == BluetoothProfile.STATE_CONNECTED && device != null) {
                        connectedDevice = device
                        _uiState.value = _uiState.value.copy(
                            proxyReady = hfpProxy != null,
                            connectedDeviceName = device.name,
                            connectedDeviceAddress = device.address,
                            connectionState = newState,
                            lastDetail = msg
                        )
                        if (pendingAutoConnectAudioAfterSlc && bluetoothLinkReady && autoConnectAudioEnabled) {
                            pendingAutoConnectAudioAfterSlc = false
                            scheduleAutoConnectAudio(device)
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        pendingAutoConnectAudioAfterSlc = false
                        micRepairJob?.cancel()
                        if (connectedDevice?.address == device?.address) {
                            connectedDevice = null
                        }
                        _uiState.value = _uiState.value.copy(
                            proxyReady = hfpProxy != null,
                            connectionState = newState,
                            audioState = STATE_AUDIO_DISCONNECTED,
                            lastDetail = msg
                        )
                    } else {
                        _uiState.value = _uiState.value.copy(
                            proxyReady = hfpProxy != null,
                            connectionState = if (newState >= 0) newState else _uiState.value.connectionState,
                            lastDetail = msg
                        )
                    }
                }
            }
        }
    }

    fun start(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        val adapter = BluetoothAdapter.getDefaultAdapter()
        bluetoothAdapter = adapter
        if (adapter == null) {
            _uiState.value = _uiState.value.copy(lastDetail = "设备不支持蓝牙适配器")
            coordinator.logExternalMessage("[R4蓝牙HFP] 失败：设备不支持蓝牙适配器")
            return
        }

        val filter = IntentFilter().apply {
            addAction(ACTION_AUDIO_STATE_CHANGED)
            addAction(ACTION_CONNECTION_STATE_CHANGED)
        }
        app.registerReceiver(hfpReceiver, filter)
        receiverRegistered = true

        val ok = try {
            adapter.getProfileProxy(app, profileListener, PROFILE_HEADSET_CLIENT)
        } catch (sec: SecurityException) {
            val msg = "获取 HeadsetClient 代理权限被拒: ${sec.message}"
            coordinator.logExternalMessage("[R4蓝牙HFP] $msg")
            _uiState.value = _uiState.value.copy(lastDetail = msg)
            false
        } catch (t: Throwable) {
            val msg = "获取 HeadsetClient 代理异常: ${t.message}"
            coordinator.logExternalMessage("[R4蓝牙HFP] $msg")
            _uiState.value = _uiState.value.copy(lastDetail = msg)
            false
        }
        if (!ok) {
            coordinator.logExternalMessage("[R4蓝牙HFP] 系统未返回 HeadsetClient(16) 代理（请确认 persist.service.bt.hfp.client=true）")
        }

        startLinkStateObserver()
    }

    fun setAutoConnectAudio(enabled: Boolean) {
        autoConnectAudioEnabled = enabled
        _uiState.value = _uiState.value.copy(autoConnectAudio = enabled)
        coordinator.logExternalMessage("[R4蓝牙HFP] 自动拉起 HFP 语音开关=${if (enabled) "开" else "关"}")
        if (enabled && bluetoothLinkReady) {
            scheduleAutoConnectHfp()
        }
    }

    fun setAutoSyncDataOffMod(enabled: Boolean) {
        autoSyncDataOffModEnabled = enabled
        _uiState.value = _uiState.value.copy(autoSyncDataOffMod = enabled)
        coordinator.logExternalMessage("[R4 MOD联动] 自动同步 MOD Input 开关=${if (enabled) "开" else "关"}")
        if (!enabled) {
            modSyncJob?.cancel()
            cachedPreBluetoothDataOffMod = null
        } else {
            val state = coordinator.uiState.value
            if (state.linkState == LinkState.READY) {
                if (state.transportKind == TransportKind.BLUETOOTH_SPP) {
                    scheduleModSync { syncDataOffModOnBluetoothReady() }
                } else if (state.transportKind == TransportKind.WIFI_UDP) {
                    scheduleModSync { syncDataOffModOnWifiReady() }
                }
            }
        }
    }

    fun refreshState() {
        val proxy = hfpProxy
        if (proxy == null) {
            _uiState.value = _uiState.value.copy(
                proxyReady = false,
                lastDetail = "HeadsetClient 代理未就绪（确认从机模式已开启）"
            )
            return
        }
        val devices = queryConnectedDevices(proxy)
        val picked = pickTargetDevice(devices) ?: findBondedIc705Device()
        connectedDevice = picked
        if (picked == null) {
            _uiState.value = _uiState.value.copy(
                proxyReady = true,
                connectedDeviceName = null,
                connectedDeviceAddress = null,
                connectionState = BluetoothProfile.STATE_DISCONNECTED,
                audioState = STATE_AUDIO_DISCONNECTED,
                lastDetail = "未发现已连接的 HFP 设备或已配对的 IC-705"
            )
            return
        }
        val connState = if (devices.any { it.address == picked.address }) {
            BluetoothProfile.STATE_CONNECTED
        } else {
            queryConnectionState(proxy, picked)
        }
        val audioState = queryAudioState(proxy, picked)
        val detail = "设备 ${formatDeviceDesc(picked)} | 链路=${formatConnectionState(connState)} | mAudioState=$audioState (${formatAudioState(audioState)})"
        _uiState.value = _uiState.value.copy(
            proxyReady = true,
            connectedDeviceName = picked.name,
            connectedDeviceAddress = picked.address,
            connectionState = connState,
            audioState = audioState,
            lastDetail = detail
        )
        coordinator.logExternalMessage("[R4蓝牙HFP] 刷新状态: $detail")
    }

    fun connectAudioManual() {
        connectHfpOrAudio(isAuto = false)
    }

    fun disconnectAudioManual() {
        disconnectAudioInternal(reason = "手动断开", isAuto = false)
    }

    fun shutdown() {
        coordinator.onBeforeDisconnect = null
        linkObserverJob?.cancel()
        linkObserverJob = null
        micRepairJob?.cancel()
        micRepairJob = null
        autoConnectJob?.cancel()
        autoConnectJob = null
        modSyncJob?.cancel()
        modSyncJob = null
        cachedPreBluetoothDataOffMod = null
        pendingAutoConnectAudioAfterSlc = false
        bluetoothLinkReady = false

        val proxy = hfpProxy
        val dev = connectedDevice
        if (proxy != null && dev != null && _uiState.value.audioState != STATE_AUDIO_DISCONNECTED) {
            invokeAudioMethod(proxy, "disconnectAudio", dev)
            coordinator.logExternalMessage("[R4蓝牙HFP] 进程退出/释放时已自动断开 SCO 音频")
        }
        val app = appContext
        if (app != null && receiverRegistered) {
            try {
                app.unregisterReceiver(hfpReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        val adapter = bluetoothAdapter
        if (adapter != null && proxy is BluetoothProfile) {
            try {
                adapter.closeProfileProxy(PROFILE_HEADSET_CLIENT, proxy)
            } catch (_: Throwable) {
            }
        }
        hfpProxy = null
        connectedDevice = null
        bluetoothAdapter = null
        appContext = null
    }

    private fun startLinkStateObserver() {
        linkObserverJob?.cancel()
        linkObserverJob = scope.launch {
            var prevBtReady = false
            var prevWifiReady = false
            coordinator.uiState.collect { state ->
                val isBtReady = state.linkState == LinkState.READY &&
                    state.transportKind == TransportKind.BLUETOOTH_SPP
                val isWifiReady = state.linkState == LinkState.READY &&
                    state.transportKind == TransportKind.WIFI_UDP
                bluetoothLinkReady = isBtReady

                if (isBtReady && !prevBtReady) {
                    if (autoConnectAudioEnabled) {
                        scheduleAutoConnectHfp()
                    }
                    if (autoSyncDataOffModEnabled) {
                        scheduleModSync { syncDataOffModOnBluetoothReady() }
                    }
                } else if (!isBtReady && prevBtReady) {
                    autoConnectJob?.cancel()
                    micRepairJob?.cancel()
                    pendingAutoConnectAudioAfterSlc = false
                    val reason = if (state.transportKind == TransportKind.WIFI_UDP) {
                        "切回 Wi-Fi 自动释放 SCO"
                    } else {
                        "蓝牙断开自动释放 SCO"
                    }
                    disconnectAudioInternal(reason = reason, isAuto = true)
                }

                if (isWifiReady && !prevWifiReady && autoSyncDataOffModEnabled) {
                    scheduleModSync { syncDataOffModOnWifiReady() }
                }

                prevBtReady = isBtReady
                prevWifiReady = isWifiReady
            }
        }
    }

    private fun scheduleModSync(block: suspend () -> Unit) {
        modSyncJob?.cancel()
        modSyncJob = scope.launch {
            block()
        }
    }

    internal suspend fun syncDataOffModOnBluetoothReady() {
        if (!autoSyncDataOffModEnabled) return
        val original = coordinator.queryDataOffMod()
        if (original == null) {
            val msg = "MOD Input 读取/校验失败，已跳过写入以防误改电台菜单"
            updateModInputStatus(msg)
            coordinator.logExternalMessage("[R4 MOD联动] $msg")
            return
        }
        if (original == DataOffModInput.MIC_USB) {
            cachedPreBluetoothDataOffMod = null
            val msg = "电台 MOD Input 当前已是 ${original.label}，无需切换"
            updateModInputStatus(msg)
            coordinator.logExternalMessage("[R4 MOD联动] 蓝牙连台：$msg")
            return
        }
        cachedPreBluetoothDataOffMod = original
        val ok = coordinator.setDataOffMod(DataOffModInput.MIC_USB)
        if (!ok) {
            cachedPreBluetoothDataOffMod = null
            val msg = "蓝牙连台切换 MIC,USB 失败（原值 ${original.label} 未改写）"
            updateModInputStatus(msg)
            coordinator.logExternalMessage("[R4 MOD联动] $msg")
            return
        }
        val readback = coordinator.queryDataOffMod()
        val msg = if (readback == DataOffModInput.MIC_USB) {
            "已缓存原值 ${original.label} → 切为 MIC,USB（断开自动恢复）"
        } else {
            "已发送切 MIC,USB（读回=${readback?.label ?: "未知"}）"
        }
        updateModInputStatus(msg)
        coordinator.logExternalMessage("[R4 MOD联动] 蓝牙连台：$msg")
    }

    internal suspend fun restoreDataOffModBeforeDisconnect(kind: TransportKind?) {
        if (!autoSyncDataOffModEnabled) return
        if (kind != TransportKind.BLUETOOTH_SPP) return
        val toRestore = cachedPreBluetoothDataOffMod ?: return
        cachedPreBluetoothDataOffMod = null
        val ok = coordinator.setDataOffMod(toRestore)
        val msg = if (ok) {
            "蓝牙断开前已恢复电台 DATA OFF MOD → ${toRestore.label}"
        } else {
            "蓝牙断开前恢复 ${toRestore.label} 未收到确认"
        }
        updateModInputStatus(msg)
        coordinator.logExternalMessage("[R4 MOD联动] $msg")
    }

    internal suspend fun syncDataOffModOnWifiReady() {
        if (!autoSyncDataOffModEnabled) return
        cachedPreBluetoothDataOffMod = null
        val current = coordinator.queryDataOffMod()
        if (current == null) {
            val msg = "Wi-Fi 连台读取/校验 DATA OFF MOD 失败，已跳过写入"
            updateModInputStatus(msg)
            coordinator.logExternalMessage("[R4 MOD联动] $msg")
            return
        }
        if (current == DataOffModInput.WLAN) {
            val msg = "Wi-Fi 连台：电台 MOD Input 已是 WLAN"
            updateModInputStatus(msg)
            coordinator.logExternalMessage("[R4 MOD联动] $msg")
            return
        }
        val ok = coordinator.setDataOffMod(DataOffModInput.WLAN)
        val readback = if (ok) coordinator.queryDataOffMod() else null
        val msg = if (ok && readback == DataOffModInput.WLAN) {
            "Wi-Fi 连台：已将 ${current.label} 自动切回 WLAN"
        } else {
            "Wi-Fi 连台切回 WLAN ${if (ok) "已发送" else "失败"}（当前=${readback?.label ?: current.label}）"
        }
        updateModInputStatus(msg)
        coordinator.logExternalMessage("[R4 MOD联动] $msg")
    }

    private fun updateModInputStatus(msg: String) {
        _uiState.value = _uiState.value.copy(modInputStatus = "MOD联动: $msg")
    }

    private fun scheduleAutoConnectHfp() {
        autoConnectJob?.cancel()
        autoConnectJob = scope.launch {
            delay(250L)
            if (bluetoothLinkReady && autoConnectAudioEnabled) {
                connectHfpOrAudio(isAuto = true)
            }
        }
    }

    private fun scheduleAutoConnectAudio(device: BluetoothDevice) {
        autoConnectJob?.cancel()
        autoConnectJob = scope.launch {
            delay(250L)
            val proxy = hfpProxy ?: return@launch
            if (!bluetoothLinkReady || !autoConnectAudioEnabled) return@launch
            val currentAudio = queryAudioState(proxy, device)
            if (currentAudio == STATE_AUDIO_CONNECTED || currentAudio == STATE_AUDIO_CONNECTING) return@launch
            invokeConnectAudioOnDevice(proxy, device, isAuto = true)
        }
    }

    private fun scheduleMicPathRepair() {
        micRepairJob?.cancel()
        micRepairJob = scope.launch {
            delay(MIC_REPAIR_DELAY_MS)
            val result = withContext(Dispatchers.IO) {
                repairAndVerifyHfpMicPath(shell)
            }
            coordinator.logExternalMessage("[R4蓝牙HFP] ${result.summary}")
            _uiState.value = _uiState.value.copy(lastDetail = result.summary)
        }
    }

    private fun connectHfpOrAudio(isAuto: Boolean) {
        val proxy = hfpProxy
        if (proxy == null) {
            if (!isAuto) emitFeedback("HeadsetClient 代理未就绪，无法连接 SCO 音频")
            return
        }
        val connectedDevices = queryConnectedDevices(proxy)
        val device = pickTargetDevice(connectedDevices)
            ?: connectedDevice
            ?: findBondedIc705Device()?.also { connectedDevice = it }
        if (device == null) {
            if (!isAuto) emitFeedback("未发现已连接的 HFP 设备或已配对的 IC-705，请先在系统蓝牙配对")
            return
        }
        val connState = if (connectedDevices.any { it.address == device.address }) {
            BluetoothProfile.STATE_CONNECTED
        } else {
            queryConnectionState(proxy, device)
        }
        if (connState != BluetoothProfile.STATE_CONNECTED) {
            pendingAutoConnectAudioAfterSlc = isAuto
            when (val connRes = invokeAudioMethod(proxy, "connect", device)) {
                is HfpReflectionCallResult.Success -> {
                    val msg = if (connRes.returnedTrue) {
                        if (isAuto) {
                            "自动发起 HFP 链路建链 (${connRes.signatureUsed}) -> ${formatDeviceDesc(device)}"
                        } else {
                            "HFP 链路未连，已发起 connect(${connRes.signatureUsed}) -> ${formatDeviceDesc(device)}，请待链路 CONNECTED 后再点一次连接音频"
                        }
                    } else {
                        "HFP 链路 connect(${connRes.signatureUsed}) 返回 false -> ${formatDeviceDesc(device)}"
                    }
                    emitFeedback(msg)
                    _uiState.value = _uiState.value.copy(
                        proxyReady = true,
                        connectedDeviceName = device.name,
                        connectedDeviceAddress = device.address,
                        connectionState = queryConnectionState(proxy, device),
                        lastDetail = msg
                    )
                }
                is HfpReflectionCallResult.SecurityDenied -> {
                    pendingAutoConnectAudioAfterSlc = false
                    val msg = "connect 权限拒绝 (SecurityException): ${connRes.message}"
                    emitFeedback(msg)
                    _uiState.value = _uiState.value.copy(lastDetail = msg)
                }
                is HfpReflectionCallResult.Failed -> {
                    pendingAutoConnectAudioAfterSlc = false
                    val msg = "connect 调用失败: ${connRes.message}"
                    emitFeedback(msg)
                    _uiState.value = _uiState.value.copy(lastDetail = msg)
                }
            }
            return
        }

        invokeConnectAudioOnDevice(proxy, device, isAuto)
    }

    private fun invokeConnectAudioOnDevice(proxy: Any, device: BluetoothDevice, isAuto: Boolean) {
        when (val result = invokeAudioMethod(proxy, "connectAudio", device)) {
            is HfpReflectionCallResult.Success -> {
                val prefix = if (isAuto) "自动" else "已"
                val msg = if (result.returnedTrue) {
                    "${prefix}请求拉起 SCO 音频 (${result.signatureUsed}) -> ${formatDeviceDesc(device)}"
                } else {
                    "connectAudio(${result.signatureUsed}) 返回 false -> ${formatDeviceDesc(device)}"
                }
                emitFeedback(msg)
                refreshAudioStateAfterAction(proxy, device, msg)
                if (_uiState.value.audioState == STATE_AUDIO_CONNECTED) {
                    scheduleMicPathRepair()
                }
            }
            is HfpReflectionCallResult.SecurityDenied -> {
                val msg = "connectAudio 权限拒绝 (SecurityException): ${result.message}"
                emitFeedback(msg)
                _uiState.value = _uiState.value.copy(lastDetail = msg)
            }
            is HfpReflectionCallResult.Failed -> {
                val msg = "connectAudio 调用失败: ${result.message}"
                emitFeedback(msg)
                _uiState.value = _uiState.value.copy(lastDetail = msg)
            }
        }
    }

    private fun disconnectAudioInternal(reason: String, isAuto: Boolean) {
        val proxy = hfpProxy
        if (proxy == null) {
            if (!isAuto) emitFeedback("HeadsetClient 代理未就绪")
            return
        }
        val device = connectedDevice ?: pickTargetDevice(queryConnectedDevices(proxy))?.also { connectedDevice = it }
        if (device == null) {
            if (!isAuto) emitFeedback("当前无已连接的 HFP 设备")
            return
        }
        val currentAudio = queryAudioState(proxy, device)
        if (isAuto && currentAudio == STATE_AUDIO_DISCONNECTED && _uiState.value.audioState == STATE_AUDIO_DISCONNECTED) {
            return
        }
        when (val result = invokeAudioMethod(proxy, "disconnectAudio", device)) {
            is HfpReflectionCallResult.Success -> {
                val msg = if (result.returnedTrue) {
                    "$reason：已断开 SCO 音频 (${result.signatureUsed}) -> ${formatDeviceDesc(device)}"
                } else {
                    "$reason：disconnectAudio(${result.signatureUsed}) 返回 false"
                }
                emitFeedback(msg)
                refreshAudioStateAfterAction(proxy, device, msg)
            }
            is HfpReflectionCallResult.SecurityDenied -> {
                val msg = "disconnectAudio 权限拒绝 (SecurityException): ${result.message}"
                emitFeedback(msg)
                _uiState.value = _uiState.value.copy(lastDetail = msg)
            }
            is HfpReflectionCallResult.Failed -> {
                val msg = "disconnectAudio 调用失败: ${result.message}"
                emitFeedback(msg)
                _uiState.value = _uiState.value.copy(lastDetail = msg)
            }
        }
    }

    private fun refreshAudioStateAfterAction(proxy: Any, device: BluetoothDevice, actionMsg: String) {
        val state = queryAudioState(proxy, device)
        _uiState.value = _uiState.value.copy(
            proxyReady = true,
            connectedDeviceName = device.name,
            connectedDeviceAddress = device.address,
            audioState = state,
            lastDetail = actionMsg
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun queryConnectedDevices(proxy: Any): List<BluetoothDevice> {
        return try {
            val method = proxy.javaClass.getMethod("getConnectedDevices")
            (method.invoke(proxy) as? List<*>)?.filterIsInstance<BluetoothDevice>() ?: emptyList()
        } catch (sec: SecurityException) {
            coordinator.logExternalMessage("[R4蓝牙HFP] getConnectedDevices SecurityException: ${sec.message}")
            emptyList()
        } catch (ite: InvocationTargetException) {
            val cause = ite.targetException ?: ite
            if (cause is SecurityException) {
                coordinator.logExternalMessage("[R4蓝牙HFP] getConnectedDevices SecurityException: ${cause.message}")
            } else {
                coordinator.logExternalMessage("[R4蓝牙HFP] getConnectedDevices 失败: ${cause.message}")
            }
            emptyList()
        } catch (t: Throwable) {
            coordinator.logExternalMessage("[R4蓝牙HFP] getConnectedDevices 异常: ${t.message}")
            emptyList()
        }
    }

    private fun queryConnectionState(proxy: Any, device: BluetoothDevice): Int {
        return try {
            val method = proxy.javaClass.getMethod("getConnectionState", BluetoothDevice::class.java)
            (method.invoke(proxy, device) as? Int) ?: _uiState.value.connectionState
        } catch (ite: InvocationTargetException) {
            val cause = ite.targetException ?: ite
            if (cause is SecurityException) {
                coordinator.logExternalMessage("[R4蓝牙HFP] getConnectionState SecurityException: ${cause.message}")
            }
            _uiState.value.connectionState
        } catch (sec: SecurityException) {
            coordinator.logExternalMessage("[R4蓝牙HFP] getConnectionState SecurityException: ${sec.message}")
            _uiState.value.connectionState
        } catch (_: Throwable) {
            _uiState.value.connectionState
        }
    }

    private fun findBondedIc705Device(): BluetoothDevice? {
        val adapter = bluetoothAdapter ?: return null
        return try {
            val bonded = adapter.bondedDevices ?: return null
            bonded.firstOrNull { dev ->
                val n = try {
                    dev.name ?: ""
                } catch (_: SecurityException) {
                    ""
                }
                n.contains("IC-705", ignoreCase = true) || n.contains("ICOM", ignoreCase = true)
            }
        } catch (sec: SecurityException) {
            coordinator.logExternalMessage("[R4蓝牙HFP] 读取已配对设备 SecurityException: ${sec.message}")
            null
        }
    }

    private fun queryAudioState(proxy: Any, device: BluetoothDevice): Int {
        return try {
            val method = proxy.javaClass.getMethod("getAudioState", BluetoothDevice::class.java)
            (method.invoke(proxy, device) as? Int) ?: _uiState.value.audioState
        } catch (_: NoSuchMethodException) {
            _uiState.value.audioState
        } catch (ite: InvocationTargetException) {
            val cause = ite.targetException ?: ite
            if (cause is SecurityException) {
                coordinator.logExternalMessage("[R4蓝牙HFP] getAudioState SecurityException: ${cause.message}")
            }
            _uiState.value.audioState
        } catch (sec: SecurityException) {
            coordinator.logExternalMessage("[R4蓝牙HFP] getAudioState SecurityException: ${sec.message}")
            _uiState.value.audioState
        } catch (_: Throwable) {
            _uiState.value.audioState
        }
    }

    private fun formatDeviceDesc(device: BluetoothDevice?): String {
        if (device == null) return "null"
        val name = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        return if (!name.isNullOrBlank()) "$name(${device.address})" else device.address
    }

    private fun emitFeedback(msg: String) {
        coordinator.logExternalMessage("[R4蓝牙HFP] $msg")
        _feedback.tryEmit(msg)
    }

    companion object {
        const val PROFILE_HEADSET_CLIENT = 16
        const val ACTION_CONNECTION_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        const val ACTION_AUDIO_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED"

        const val STATE_AUDIO_DISCONNECTED = 0
        const val STATE_AUDIO_CONNECTING = 1
        const val STATE_AUDIO_CONNECTED = 2

        const val MIC_REPAIR_DELAY_MS = 300L
        const val TARGET_ADC1_VOLUME = 4

        fun pickTargetDevice(devices: List<BluetoothDevice>): BluetoothDevice? {
            if (devices.isEmpty()) return null
            return devices.firstOrNull { dev ->
                val n = try {
                    dev.name ?: ""
                } catch (_: SecurityException) {
                    ""
                }
                n.contains("IC-705", ignoreCase = true) || n.contains("ICOM", ignoreCase = true)
            } ?: devices.first()
        }

        fun formatAudioState(state: Int): String = when (state) {
            STATE_AUDIO_DISCONNECTED -> "DISCONNECTED"
            STATE_AUDIO_CONNECTING -> "CONNECTING"
            STATE_AUDIO_CONNECTED -> "CONNECTED"
            else -> "UNKNOWN($state)"
        }

        fun formatConnectionState(state: Int): String = when (state) {
            BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
            BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
            BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
            BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
            else -> "UNKNOWN($state)"
        }

        /**
         * 同时兼容 Android 7.1.2 `method(BluetoothDevice)` 与无参 `method()` 两种签名，
         * 并显式解包 InvocationTargetException 中的 SecurityException。
         */
        fun invokeAudioMethod(proxy: Any, methodName: String, device: BluetoothDevice?): HfpReflectionCallResult {
            val clazz = proxy.javaClass
            return try {
                if (device != null) {
                    try {
                        val mWithDevice = clazz.getMethod(methodName, BluetoothDevice::class.java)
                        val res = (mWithDevice.invoke(proxy, device) as? Boolean) ?: false
                        return HfpReflectionCallResult.Success(res, "$methodName(BluetoothDevice)")
                    } catch (_: NoSuchMethodException) {
                        // 回退尝试无参签名
                    }
                }
                val mNoArgs = clazz.getMethod(methodName)
                val res = (mNoArgs.invoke(proxy) as? Boolean) ?: false
                HfpReflectionCallResult.Success(res, "$methodName()")
            } catch (sec: SecurityException) {
                HfpReflectionCallResult.SecurityDenied(sec.message ?: "SecurityException")
            } catch (ite: InvocationTargetException) {
                val cause = ite.targetException ?: ite
                if (cause is SecurityException) {
                    HfpReflectionCallResult.SecurityDenied(cause.message ?: "SecurityException")
                } else {
                    HfpReflectionCallResult.Failed("${cause.javaClass.simpleName}: ${cause.message}")
                }
            } catch (t: Throwable) {
                HfpReflectionCallResult.Failed("${t.javaClass.simpleName}: ${t.message}")
            }
        }

        /**
         * R4.2 上行麦通路修复与读回校验：
         * 1) 写入 tinymix 27 4（ADC1 Volume）与 fm2018_main_mic_switch/hec_main_mic_switch=1；
         * 2) 读回校验，若任一项未生效（防 HAL 晚到覆盖）则立即补写一次并再次读回校验。
         */
        fun repairAndVerifyHfpMicPath(shell: RootShellExecutor): HfpMicPathRepairResult {
            val writeOk1 = writeAndApplyMicSettings(shell)
            var readback = readBackMicSettings(shell)
            var retried = false
            if (!readback.isAllMatched()) {
                retried = true
                writeAndApplyMicSettings(shell)
                readback = readBackMicSettings(shell)
            }
            val verifiedOk = writeOk1 && readback.isAllMatched()
            val summary = if (verifiedOk) {
                val retryTag = if (retried) "（检测到 HAL 覆盖后已自动补写）" else ""
                "HFP 麦增益/FM2018 读回校验通过$retryTag: ADC1=${readback.adc1}, main=${readback.mainMic}, hec=${readback.hecMic}"
            } else {
                "HFP 麦增益/FM2018 校验未完全通过: ADC1=${readback.adc1}, main=${readback.mainMic}, hec=${readback.hecMic}"
            }
            return HfpMicPathRepairResult(
                verifiedOk = verifiedOk,
                adc1Volume = readback.adc1,
                mainMicSwitch = readback.mainMic,
                hecMicSwitch = readback.hecMic,
                retriedAfterOverwrite = retried,
                summary = summary
            )
        }

        private data class MicReadback(val adc1: Int?, val mainMic: Int?, val hecMic: Int?) {
            fun isAllMatched(): Boolean =
                adc1 == TARGET_ADC1_VOLUME && mainMic == 1 && hecMic == 1
        }

        private fun writeAndApplyMicSettings(shell: RootShellExecutor): Boolean {
            val cmd = buildString {
                append("tinymix 27 $TARGET_ADC1_VOLUME >/dev/null 2>&1; ")
                append("echo 1 > /sys/class/fm2018/function/fm2018_main_mic_switch 2>/dev/null; ")
                append("echo 1 > /sys/class/fm2018/function/hec_main_mic_switch 2>/dev/null")
            }
            return shell.execCommand(cmd) != null
        }

        private fun readBackMicSettings(shell: RootShellExecutor): MicReadback {
            val out = shell.execCommand(
                "echo \"ADC=\$(tinymix 27 2>/dev/null)\"; " +
                    "echo \"MAIN=\$(cat /sys/class/fm2018/function/fm2018_main_mic_switch 2>/dev/null)\"; " +
                    "echo \"HEC=\$(cat /sys/class/fm2018/function/hec_main_mic_switch 2>/dev/null)\""
            ) ?: ""
            return parseMicReadback(out)
        }

        private fun parseMicReadback(stdout: String): MicReadback {
            var adc1: Int? = null
            var mainMic: Int? = null
            var hecMic: Int? = null
            for (raw in stdout.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("ADC=")) {
                    val m = Regex(":\\s*(\\d+)").find(line)
                    adc1 = m?.groupValues?.getOrNull(1)?.toIntOrNull()
                } else if (line.startsWith("MAIN=")) {
                    mainMic = line.removePrefix("MAIN=").trim().toIntOrNull()
                } else if (line.startsWith("HEC=")) {
                    hecMic = line.removePrefix("HEC=").trim().toIntOrNull()
                }
            }
            return MicReadback(adc1, mainMic, hecMic)
        }
    }
}
