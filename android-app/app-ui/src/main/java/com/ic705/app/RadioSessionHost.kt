package com.ic705.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import androidx.core.content.ContextCompat
import com.ic705.app.edition.AppEditionProfile
import com.ic705.app.edition.EditionProfileProvider
import com.ic705.audio.AudioCaptureSource
import com.ic705.audio.HalfDuplexAudioEngine
import com.ic705.audio.LocalFileTxAudioSource
import com.ic705.audio.PlaybackCaptureTxAudioSource
import com.ic705.audio.TxAudioSourceKind
import com.ic705.hardware.BatteryOptimizationHelper
import com.ic705.hardware.HardwarePttBridge
import com.ic705.hardware.PttKeyEvent
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.transport.AndroidWifiSocketBinder
import com.ic705.transport.BluetoothSppTransport
import com.ic705.transport.WifiUdpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 阶段 6B 应用级会话与日志共享容器：
 * - 主界面与设置页共享同一个 [RadioSessionCoordinator] 与连接日志缓存；
 * - 仅持有 `applicationContext`（或无 Context 依赖），严禁持有任何 `Activity` 引用以防内存泄漏；
 * - 统一管理 `HardwarePttBridge` 广播监听、`LinkKeepAliveService` 启停及 `SharedPreferences` 持久化。
 */
object RadioSessionHost {

    private const val TAG = "Ic705Link"
    private const val MAX_LOG_CHARS = 8_000
    private const val TRIM_LOG_CHARS = 6_000

    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    val editionProfile: AppEditionProfile = EditionProfileProvider.create()

    private val audioEngine: HalfDuplexAudioEngine = HalfDuplexAudioEngine()

    val coordinator: RadioSessionCoordinator = RadioSessionCoordinator(
        audioEngine = audioEngine,
        hardwareKeyPolicy = editionProfile.pttKeyPolicy.hardwareKeyPolicy,
        supportsBluetoothVoice = editionProfile.supportsBluetoothVoice,
        supportsBluetoothLocalFileTx = editionProfile.supportsBluetoothLocalFileTx,
        txMeterMinCount = editionProfile.layoutPolicy.txMeterMinCount,
        txMeterMaxCount = editionProfile.layoutPolicy.txMeterMaxCount
    )

    private val logLock = Any()
    private val logBuffer = StringBuilder()

    private val _logText = MutableStateFlow("")
    val logText: StateFlow<String> = _logText.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    private var lastObservedLinkState: LinkState? = null

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized) {
            refreshEnvironment(app)
            return
        }
        synchronized(this) {
            if (initialized) {
                refreshEnvironment(app)
                return
            }
            initialized = true
            val store = AppSettingsStore.fromContext(app)

            val visibility = store.loadModuleVisibility(
                defaults = editionProfile.layoutPolicy.defaultModuleVisibility
            )
            coordinator.setModuleVisibility(
                showMeters = visibility.showMeters,
                showScope = visibility.showScope,
                showFunctionsAndLevels = visibility.showFunctionsAndLevels,
                showTouchPtt = visibility.showTouchPtt,
                showQuickScan = visibility.showQuickScan,
                showQuickPeak = visibility.showQuickPeak,
                showQuickReplay = visibility.showQuickReplay,
                showQuickVoiceSlots = visibility.showQuickVoiceSlots
            )

            val txMin = editionProfile.layoutPolicy.txMeterMinCount
            val txMax = editionProfile.layoutPolicy.txMeterMaxCount
            val txMeterPrefs = store.loadTxMeterPrefs(minCount = txMin, maxCount = txMax)
            coordinator.setTxMeterConfig(txMeterPrefs.count, txMeterPrefs.selectedIds)
            coordinator.onTxMeterPrefsChanged = { count, ids ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveTxMeterPrefs(
                        TxMeterPrefs(count, ids),
                        minCount = txMin,
                        maxCount = txMax
                    )
                }
            }

            val controlLevelPrefs = store.loadControlLevelPrefs()
            coordinator.setControlLevelConfig(controlLevelPrefs.count, controlLevelPrefs.selectedItems)
            coordinator.onControlLevelPrefsChanged = { count, items ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveControlLevelPrefs(ControlLevelPrefs(count, items))
                }
            }

            coordinator.setShowMainStatusBar(store.loadShowMainStatusBar())
            coordinator.onShowMainStatusBarChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveShowMainStatusBar(enabled)
                }
            }

            coordinator.setShowExpPerfMonitor(store.loadShowExpPerfMonitor())
            coordinator.onShowExpPerfMonitorChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveShowExpPerfMonitor(enabled)
                }
            }

            coordinator.setStickyFreqBar(store.loadStickyFreqBar())
            coordinator.onStickyFreqBarChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveStickyFreqBar(enabled)
                }
            }

            coordinator.setMainModuleOrder(store.loadMainModuleOrder(), persist = false)
            coordinator.onMainModuleOrderChanged = { order ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveMainModuleOrder(order)
                }
            }

            coordinator.setAutoReconnectEnabled(store.loadAutoReconnectEnabled(), persist = false)
            coordinator.onAutoReconnectChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveAutoReconnectEnabled(enabled)
                }
            }
            coordinator.transportFactory = { cfg ->
                val ctx = appContext
                if (ctx == null) {
                    null
                } else {
                    when (cfg) {
                        is TransportConfig.Wifi -> WifiUdpTransport(AndroidWifiSocketBinder(ctx))
                        is TransportConfig.Bluetooth -> BluetoothSppTransport(ctx)
                    }
                }
            }

            coordinator.setControlsItemVisibility(store.loadControlsItemVisibility())
            coordinator.onControlsVisibilityChanged = { vis ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveControlsItemVisibility(vis)
                }
            }

            coordinator.loadChannelLibrary(FavoriteChannelsStore.fromContext(app).loadLibrary())
            coordinator.onChannelLibraryChanged = { library ->
                appContext?.let {
                    FavoriteChannelsStore.fromContext(it).saveLibrary(library)
                }
            }
            coordinator.onFavoritesChanged = { list ->
                appContext?.let {
                    FavoriteChannelsStore.fromContext(it).save(list)
                }
            }
            coordinator.setScanSpeedPreset(store.loadScanSpeedPreset())
            coordinator.onScanSpeedChanged = { preset ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveScanSpeedPreset(preset)
                }
            }
            coordinator.setChannelScanScope(store.loadChannelScanScope())
            coordinator.onScanScopeChanged = { scanScope ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveChannelScanScope(scanScope)
                }
            }
            coordinator.setPeakThresholdDelta(store.loadPeakThresholdDelta())
            coordinator.onPeakThresholdDeltaChanged = { delta ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).savePeakThresholdDelta(delta)
                }
            }
            coordinator.setSentinelAutoJumpEnabled(store.loadSentinelAutoJumpEnabled())
            coordinator.onSentinelAutoJumpChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveSentinelAutoJumpEnabled(enabled)
                }
            }
            coordinator.setSentinelAutoRecordEnabled(store.loadSentinelAutoRecordEnabled(), persist = false)
            coordinator.onSentinelAutoRecordChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveSentinelAutoRecordEnabled(enabled)
                }
            }
            coordinator.setAppChannelPrimaryDisplay(store.loadAppChannelPrimaryDisplay(), persist = false)
            coordinator.onAppChannelPrimaryDisplayChanged = { mode ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveAppChannelPrimaryDisplay(mode)
                }
            }
            coordinator.setPeakWindowStrategy(store.loadPeakWindowStrategy())
            coordinator.onPeakWindowStrategyChanged = { strategy ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).savePeakWindowStrategy(strategy)
                }
            }
            coordinator.setPeakDwellSeconds(store.loadPeakDwellSeconds(), persist = false)
            coordinator.onPeakDwellSecondsChanged = { sec ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).savePeakDwellSeconds(sec)
                }
            }
            val savedTxTail = store.loadTxTailPrefs()
            coordinator.setTxTailPrefs(savedTxTail, persist = false)
            if (!savedTxTail.localFileUri.isNullOrBlank()) {
                hostScope.launch(Dispatchers.IO) {
                    runCatching {
                        coordinator.txTailAudioCache.cacheLocalAudioFromFile(
                            app,
                            savedTxTail.localFileUri,
                            savedTxTail.levelPercent
                        )
                        coordinator.rebuildTxTailFrames(savedTxTail)
                    }
                }
            }
            coordinator.onTxTailPrefsChanged = { prefs ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveTxTailPrefs(prefs)
                }
            }
            val musicDir = app.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: app.filesDir
            coordinator.qsoRecordingsDir = File(musicDir, "IC705_QSO")
            coordinator.refreshQsoRecordings()

            val defaultLowPerf = editionProfile.layoutPolicy.defaultLowPerformanceMode
            val defaultScopeFps = editionProfile.layoutPolicy.defaultScopeFps
            coordinator.applyPerfSettings(
                lowPerformanceMode = store.loadLowPerformanceMode(defaultLowPerf),
                scopeFps = store.loadScopeFps(defaultScopeFps).fps
            )
            coordinator.onLowPerformanceModeChanged = { enabled ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveLowPerformanceMode(enabled)
                }
            }
            coordinator.onScopeFpsChanged = { fps ->
                appContext?.let {
                    AppSettingsStore.fromContext(it).saveScopeFps(ScopeFpsOption.fromFps(fps))
                }
            }

            val wifiPrefs = store.loadWifiPrefs()
            val parsedCiv = wifiPrefs.parsedCivAddressOrNull()
            coordinator.setPreferredCivAddress(
                parsedCiv?.takeIf { it != CivFrame.ADDRESS_IC705 }
            )

            val lastConn = store.loadLastConnection()
            coordinator.setLastTransportKind(lastConn.kind)
            val touchToggle = editionProfile.pttKeyPolicy.supportsTouchPttToggleMode &&
                store.loadTouchPttToggleMode()
            coordinator.setTouchPttToggleMode(touchToggle)
            coordinator.setMicPrewarmEnabled(store.loadMicPrewarmEnabled())
            val primaryPttDefaults = editionProfile.pttKeyPolicy.hardwareKeyPolicy.defaultPrimaryPttConfig()
            coordinator.restorePrimaryPtt(store.loadPrimaryPttConfig(primaryPttDefaults))
            coordinator.restoreCustomSlots(store.loadCustomSlots())

            coordinator.onTouchPttToggleModeChanged = { enabled ->
                val effective = editionProfile.pttKeyPolicy.supportsTouchPttToggleMode && enabled
                appContext?.let { AppSettingsStore.fromContext(it).saveTouchPttToggleMode(effective) }
            }
            coordinator.onMicPrewarmChanged = { enabled ->
                appContext?.let { AppSettingsStore.fromContext(it).saveMicPrewarmEnabled(enabled) }
            }

            val supportsPlaybackBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            val initialSourceMode = store.loadTxAudioSourceMode(supportsPlaybackBridge)
            val effectiveInitialMode = if (initialSourceMode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE &&
                (!supportsPlaybackBridge || MediaProjectionBridgeService.currentProjection == null)
            ) {
                TxAudioSourceKind.MIC
            } else {
                initialSourceMode
            }
            if (effectiveInitialMode != initialSourceMode) {
                store.saveTxAudioSourceMode(effectiveInitialMode)
            }
            coordinator.onTxBridgeGainChanged = { gainDb ->
                appContext?.let { AppSettingsStore.fromContext(it).saveTxBridgeGainDb(gainDb) }
            }
            coordinator.onLocalAudioFileChanged = { uri, name ->
                appContext?.let { AppSettingsStore.fromContext(it).saveLocalAudioFile(uri, name) }
            }
            coordinator.onLocalAudioLoopChanged = { enabled ->
                appContext?.let { AppSettingsStore.fromContext(it).saveLocalAudioLoopEnabled(enabled) }
            }
            coordinator.onTxAudioSlotChanged = { slot ->
                appContext?.let { AppSettingsStore.fromContext(it).saveTxAudioSlot(slot) }
            }
            coordinator.onSelectedTxAudioSlotChanged = { slotIndex ->
                appContext?.let { AppSettingsStore.fromContext(it).saveSelectedTxAudioSlot(slotIndex) }
            }
            coordinator.onTxAudioSourceChanged = { state ->
                appContext?.let { ctx ->
                    if (state.activeVoiceTxSlot == null) {
                        AppSettingsStore.fromContext(ctx).saveTxAudioSourceMode(state.txAudioSourceMode)
                    }
                    applyAudioSourceToEngine(ctx, state)
                }
            }
            if (supportsPlaybackBridge) {
                MediaProjectionBridgeService.onProjectionReady = {
                    mainHandler.post { coordinator.setMediaProjectionReady(true) }
                }
                MediaProjectionBridgeService.onProjectionRevoked = { reason ->
                    mainHandler.post { coordinator.onMediaProjectionRevoked(reason) }
                }
            }
            val loadedSlots = store.loadTxAudioSlots()
            val selectedSlot = store.loadSelectedTxAudioSlot()
            coordinator.applyTxAudioSourceSettings(
                supportsPlaybackBridge = supportsPlaybackBridge,
                mode = effectiveInitialMode,
                gainDb = store.loadTxBridgeGainDb(),
                fileUri = store.loadLocalAudioFileUri(),
                fileName = store.loadLocalAudioFileName(),
                loopEnabled = store.loadLocalAudioLoopEnabled(),
                projectionReady = supportsPlaybackBridge && MediaProjectionBridgeService.currentProjection != null,
                txAudioSlots = loadedSlots,
                selectedTxAudioSlot = selectedSlot
            )
            coordinator.onPrimaryPttChanged = { config ->
                appContext?.let { AppSettingsStore.fromContext(it).savePrimaryPttConfig(config) }
            }
            coordinator.onCustomSlotsChanged = { slots ->
                appContext?.let { AppSettingsStore.fromContext(it).saveCustomSlots(slots) }
            }
            coordinator.onLearnFeedback = { msg ->
                _toastEvents.tryEmit(msg)
            }
            coordinator.onHardwareKeyIntercept = { event ->
                editionProfile.interceptHardwareKeyEvent(event)
            }
            coordinator.onExternalKeyLearningCancelled = {
                editionProfile.onKeyLearningCancelled()
            }

            LinkKeepAliveService.onTaskRemovedCallback = {
                editionProfile.onSessionHostShutdown()
                coordinator.disconnectBlocking()
            }
            if (editionProfile.pttKeyPolicy.hardwareKeyPolicy.vendorBroadcastEnabled) {
                HardwarePttBridge.listener = object : HardwarePttBridge.Listener {
                    override fun onVendorKeyEvent(event: PttKeyEvent) {
                        mainHandler.post { coordinator.onHardwareKeyEvent(event) }
                    }
                }
            } else {
                HardwarePttBridge.listener = null
            }

            startHostCollectors(app)
            refreshEnvironment(app)
            editionProfile.onSessionHostInitialized(app, coordinator, hostScope)
        }
    }

    fun refreshEnvironment(context: Context) {
        val app = context.applicationContext
        coordinator.updateHardwareEnvironment(
            wakeLockHeld = LinkKeepAliveService.wakeLockHeld.value,
            batteryOptimizationIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(app)
        )
    }

    private fun startHostCollectors(app: Context) {
        hostScope.launch {
            coordinator.logs.collect { msg ->
                appendLog(msg)
            }
        }
        hostScope.launch {
            LinkKeepAliveService.wakeLockHeld.collect { held ->
                coordinator.updateHardwareEnvironment(wakeLockHeld = held)
            }
        }
        hostScope.launch {
            LinkKeepAliveService.startupError.collect { err ->
                if (err != null) {
                    appendLog("[E] $err")
                    _toastEvents.tryEmit(err)
                }
            }
        }
        hostScope.launch {
            coordinator.uiState.collect { state ->
                if (lastObservedLinkState != state.linkState) {
                    if (state.linkState == LinkState.READY) {
                        startKeepAliveService(app)
                    } else if (state.linkState == LinkState.DISCONNECTED || state.linkState == LinkState.FAILED) {
                        stopKeepAliveService(app)
                    }
                    lastObservedLinkState = state.linkState
                }
            }
        }
    }

    fun connectWifi(context: Context, prefs: WifiConnectionPrefs) {
        val app = context.applicationContext
        ensureInitialized(app)
        val store = AppSettingsStore.fromContext(app)
        store.saveWifiPrefs(prefs)
        store.saveLastConnection(
            store.loadLastConnection().copy(kind = TransportKind.WIFI_UDP)
        )
        val parsedCiv = prefs.parsedCivAddressOrNull()
        coordinator.setPreferredCivAddress(parsedCiv?.takeIf { it != CivFrame.ADDRESS_IC705 })
        coordinator.setLastTransportKind(TransportKind.WIFI_UDP)

        val wifi = WifiUdpTransport(AndroidWifiSocketBinder(app))
        coordinator.connect(
            wifi,
            TransportConfig.Wifi(
                host = prefs.host,
                controlPort = prefs.port,
                user = prefs.user,
                password = prefs.password
            )
        )
    }

    fun connectBluetooth(context: Context, name: String, address: String) {
        val app = context.applicationContext
        ensureInitialized(app)
        val store = AppSettingsStore.fromContext(app)
        store.saveLastConnection(
            LastConnectionPrefs(
                kind = TransportKind.BLUETOOTH_SPP,
                btAddress = address,
                btName = name
            )
        )
        val wifiPrefs = store.loadWifiPrefs()
        val parsedCiv = wifiPrefs.parsedCivAddressOrNull()
        coordinator.setPreferredCivAddress(parsedCiv?.takeIf { it != CivFrame.ADDRESS_IC705 })
        coordinator.setLastTransportKind(TransportKind.BLUETOOTH_SPP)

        val bt = BluetoothSppTransport(app)
        coordinator.connect(bt, TransportConfig.Bluetooth(address = address, name = name))
    }

    /**
     * 主界面顶部一键连接/断开：
     * - 未连接/失败时，按上次保存的连接方式与参数直接发起连接；
     * - 连接中/已连接时，直接断开。
     * 返回 false 表示缺少必要配置（如尚未选过蓝牙设备），调用方可提示用户进设置页。
     */
    fun quickToggleConnection(context: Context): Boolean {
        val app = context.applicationContext
        ensureInitialized(app)
        val linkState = coordinator.uiState.value.linkState
        if (linkState != LinkState.DISCONNECTED && linkState != LinkState.FAILED) {
            coordinator.disconnect()
            return true
        }
        val store = AppSettingsStore.fromContext(app)
        val last = store.loadLastConnection()
        return when (last.kind) {
            TransportKind.WIFI_UDP -> {
                val wifi = store.loadWifiPrefs()
                if (wifi.host.isBlank()) {
                    false
                } else {
                    connectWifi(app, wifi)
                    true
                }
            }
            TransportKind.BLUETOOTH_SPP -> {
                if (last.btAddress.isBlank()) {
                    false
                } else {
                    connectBluetooth(app, last.btName.ifBlank { last.btAddress }, last.btAddress)
                    true
                }
            }
        }
    }

    fun updateModuleVisibility(context: Context, visibility: MainModuleVisibility) {
        val app = context.applicationContext
        ensureInitialized(app)
        AppSettingsStore.fromContext(app).saveModuleVisibility(visibility)
        coordinator.setModuleVisibility(
            showMeters = visibility.showMeters,
            showScope = visibility.showScope,
            showFunctionsAndLevels = visibility.showFunctionsAndLevels,
            showTouchPtt = visibility.showTouchPtt,
            showQuickScan = visibility.showQuickScan,
            showQuickPeak = visibility.showQuickPeak,
            showQuickReplay = visibility.showQuickReplay,
            showQuickVoiceSlots = visibility.showQuickVoiceSlots
        )
    }

    fun appendLog(message: String) {
        Log.i(TAG, message)
        val snapshot = synchronized(logLock) {
            logBuffer.append(message).append('\n')
            if (logBuffer.length > MAX_LOG_CHARS) {
                logBuffer.delete(0, logBuffer.length - TRIM_LOG_CHARS)
            }
            logBuffer.toString()
        }
        _logText.value = snapshot
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.setLength(0)
        }
        _logText.value = ""
    }

    private fun applyAudioSourceToEngine(context: Context, state: RadioUiState) {
        val factory: (() -> AudioCaptureSource)? = when (state.txAudioSourceMode) {
            TxAudioSourceKind.MIC -> null
            TxAudioSourceKind.LOCAL_AUDIO_FILE -> {
                val activeSlot = state.activeVoiceTxSlot
                val activeSessionId = state.activeVoiceTxSessionId
                val slotConfig = if (activeSlot != null) {
                    state.txAudioSlots.firstOrNull { it.slotIndex == activeSlot }
                } else {
                    state.txAudioSlots.firstOrNull { it.slotIndex == state.selectedTxAudioSlot }
                }
                val uri = slotConfig?.uri ?: if (activeSlot == null) state.localAudioFileUri else null
                if (uri.isNullOrBlank()) {
                    null
                } else {
                    val loop = if (activeSlot != null) false else state.localAudioLoopEnabled
                    {
                        LocalFileTxAudioSource(
                            context = context.applicationContext,
                            uriString = uri,
                            loopEnabled = loop,
                            gainDbProvider = { coordinator.uiState.value.txBridgeGainDb },
                            onPlaybackEnded = {
                                if (activeSlot != null) {
                                    mainHandler.post { coordinator.onVoiceTxPlaybackEnded(activeSessionId) }
                                } else {
                                    _toastEvents.tryEmit("本地音频文件已播完（可松开 PTT）")
                                }
                            }
                        )
                    }
                }
            }
            TxAudioSourceKind.APP_PLAYBACK_BRIDGE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    {
                        PlaybackCaptureTxAudioSource(
                            mediaProjectionProvider = { MediaProjectionBridgeService.currentProjection },
                            gainDbProvider = { coordinator.uiState.value.txBridgeGainDb }
                        )
                    }
                } else {
                    null
                }
            }
        }
        audioEngine.setTxSource(state.txAudioSourceMode, factory)
    }

    fun startKeepAliveService(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, LinkKeepAliveService::class.java)
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: SecurityException) {
            LinkKeepAliveService.reportClientSideFailure(e.javaClass.simpleName)
        } catch (e: IllegalStateException) {
            LinkKeepAliveService.reportClientSideFailure(e.javaClass.simpleName)
        }
    }

    private fun stopKeepAliveService(context: Context) {
        val app = context.applicationContext
        app.stopService(Intent(app, LinkKeepAliveService::class.java))
        LinkKeepAliveService.clearError()
    }
}
