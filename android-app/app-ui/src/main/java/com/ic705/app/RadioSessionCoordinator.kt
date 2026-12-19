package com.ic705.app

import com.ic705.audio.AudioConfig
import com.ic705.audio.AudioStats
import com.ic705.audio.HalfDuplexAudioEngine
import com.ic705.audio.QsoWavRecorder
import com.ic705.audio.ReplayState
import com.ic705.audio.TxAudioSourceKind
import com.ic705.audio.TxPcmProcessor
import java.io.File
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.HardwarePttDispatcher
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.hardware.PttDispatchOutcome
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.CivReplies
import com.ic705.protocol.civ.DataOffModInput
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.MemoryChannelInfo
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.civ.VfoModeState
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.meter.MeterPoller
import com.ic705.protocol.meter.MeterReading
import com.ic705.protocol.scanner.ChannelScannerEngine
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.scanner.ScannerRadioPort
import com.ic705.protocol.scanner.ScannerState
import com.ic705.protocol.scanner.ScannerStatus
import com.ic705.protocol.scanner.ScannerStopReason
import com.ic705.protocol.scope.ScopeAssembler
import com.ic705.protocol.scope.ScopeMode
import com.ic705.protocol.scope.ScopeSweep
import com.ic705.protocol.state.PttRequestResult
import com.ic705.protocol.state.PttSource
import com.ic705.protocol.state.TxController
import com.ic705.protocol.state.TxSafetyConfig
import com.ic705.protocol.state.TxState
import com.ic705.protocol.swr.AmateurBandSweepPreset
import com.ic705.protocol.swr.SwrAbortReason
import com.ic705.protocol.swr.SwrRadioPort
import com.ic705.protocol.swr.SwrSweepConfig
import com.ic705.protocol.swr.SwrSweepEngine
import com.ic705.protocol.swr.SwrSweepState
import com.ic705.protocol.swr.SwrSweepStatus
import com.ic705.protocol.transport.AudioTransport
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.PttCommandChannel
import com.ic705.protocol.transport.RadioTransport
import com.ic705.protocol.transport.TransportCapabilities
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportKind
import com.ic705.protocol.transport.TransportLog
import com.ic705.transport.BluetoothSppTransport
import com.ic705.transport.WifiUdpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

data class QsoRecordingItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val durationSec: Long
)

data class RadioUiState(
    val linkState: LinkState = LinkState.DISCONNECTED,
    val transportKind: TransportKind? = null,
    val capabilities: TransportCapabilities = TransportCapabilities(audio = false, scope = false),
    val radioCivAddress: Int = CivFrame.ADDRESS_IC705,
    val frequencyHz: Long? = null,
    val mode: Mode = Mode.USB,
    val dataMode: Boolean = false,
    val filter: FilterSlot = FilterSlot.FIL1,
    val vfoA: Boolean = true,
    val split: Boolean = false,
    val tuningStepHz: Long = 1_000L,
    val scopeEnabled: Boolean = true,
    val scopeMode: ScopeMode = ScopeMode.CENTER,
    val scopeSpanHz: Long = 50_000L,
    val afLevel: Int = 128,
    val rfLevel: Int = 128,
    val sqlLevel: Int = 0,
    val rfPowerLevel: Int = 100,
    val preamp: Boolean = false,
    val nb: Boolean = false,
    val nr: Boolean = false,
    val anf: Boolean = false,
    val comp: Boolean = false,
    val attenuatorDb: Int = 0,
    val meters: Map<MeterId, MeterReading> = emptyMap(),
    val txState: TxState = TxState.Idle,
    val offUnconfirmedAlarm: Boolean = false,
    val totRemainingSec: Int = 0,
    val audioStats: AudioStats = AudioStats(),
    val audioError: String? = null,
    val hasRecordAudioPermission: Boolean = true,
    val rxMuted: Boolean = false,
    val activePttPathLabel: String = PttKeyPath.NONE.label,
    val primaryPtt: PrimaryPttConfig = PrimaryPttConfig(),
    val learningPrimaryPtt: Boolean = false,
    val learningSlot: Int? = null,
    val customSlots: List<CustomSlotConfig> = listOf(
        CustomSlotConfig(1),
        CustomSlotConfig(2),
        CustomSlotConfig(3),
        CustomSlotConfig(4)
    ),
    val wakeLockHeld: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val showMeters: Boolean = false,
    val txMeterCount: Int = 2,
    val txMeterIds: List<MeterId> = listOf(MeterId.POWER, MeterId.SWR),
    val showScope: Boolean = true,
    val showFunctionsAndLevels: Boolean = true,
    val showTouchPtt: Boolean = true,
    val controlLevelCount: Int = 4,
    val controlLevelItems: List<ControlLevelItem> = ControlLevelItem.entries,
    val showMainStatusBar: Boolean = true,
    val lowPerformanceMode: Boolean = false,
    val scopeFps: Int = 20,
    val lastTransportKind: TransportKind = TransportKind.WIFI_UDP,
    val touchPttToggleMode: Boolean = false,
    val micPrewarmEnabled: Boolean = false,
    val txAudioSourceMode: TxAudioSourceKind = TxAudioSourceKind.MIC,
    val txBridgeGainDb: Int = 0,
    val localAudioFileUri: String? = null,
    val localAudioFileName: String? = null,
    val localAudioLoopEnabled: Boolean = false,
    val txAudioSlots: List<TxAudioSlotConfig> = (1..AppSettingsStore.TX_AUDIO_SLOT_COUNT).map { TxAudioSlotConfig(it) },
    val selectedTxAudioSlot: Int = 1,
    val activeVoiceTxSlot: Int? = null,
    val mediaProjectionReady: Boolean = false,
    val supportsPlaybackBridge: Boolean = false,
    val memoryMode: Boolean = false,
    val memoryGroup: Int = 0,
    val memoryChannel: Int = 1,
    val memoryChannelName: String = "",
    val memoryChannels: List<MemoryChannelInfo> = emptyList(),
    val duplexMode: DuplexMode = DuplexMode.SIMPLEX,
    val offsetHz: Long = 0L,
    val toneMode: ToneMode = ToneMode.OFF,
    val toneTenthsHz: Int = 885,
    val dtcsCode: Int = 23,
    val dtcsPolarity: DtcsPolarity = DtcsPolarity.NORMAL_NORMAL,
    val favorites: List<FavoriteChannel> = emptyList(),
    val scannerState: ScannerState = ScannerState(),
    val scanSpeedPreset: ScanSpeedPreset = ScanSpeedPreset.TURBO,
    val replayState: ReplayState = ReplayState.IDLE,
    val isQsoRecording: Boolean = false,
    val qsoRecordingFileName: String? = null,
    val qsoRecordingDurationMs: Long = 0L,
    val qsoRecordings: List<QsoRecordingItem> = emptyList(),
    val swrSweepState: SwrSweepState = SwrSweepState()
)

/**
 * 阶段 3/4 会话协调器：统一收拢传输链路、CI-V 轮询、频谱拼包、多用表、`TxController` 状态机
 * 与半双工音频引擎（仅在支持音频的 Wi-Fi 链路启动）。
 *
 * 心跳安全：严格只由 [RadioTransport.heartbeats]（电台真实有效回包）驱动 [TxController.onHeartbeat]，
 * 绝不在定时器里凭 `LinkState.READY` 喂假心跳。
 */
class RadioSessionCoordinator(
    private val clock: () -> Long = System::currentTimeMillis,
    private val safetyConfig: TxSafetyConfig = TxSafetyConfig(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val audioEngine: HalfDuplexAudioEngine? = HalfDuplexAudioEngine(),
    hardwareKeyPolicy: HardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1
) {
    private val txController = TxController(safetyConfig, clock)
    private val meterPoller = MeterPoller()
    private val scopeAssembler = ScopeAssembler()
    private val hardwarePtt = HardwarePttDispatcher(clock = clock, keyPolicy = hardwareKeyPolicy)

    var onPrimaryPttChanged: ((PrimaryPttConfig) -> Unit)? = null
    var onCustomSlotsChanged: ((List<CustomSlotConfig>) -> Unit)? = null
    var onLearnFeedback: ((String) -> Unit)? = null
    var onHardwareKeyIntercept: ((PttKeyEvent) -> Boolean)? = null
    var onExternalKeyLearningCancelled: (() -> Unit)? = null
    var onTouchPttToggleModeChanged: ((Boolean) -> Unit)? = null
    var onTxMeterPrefsChanged: ((Int, List<MeterId>) -> Unit)? = null
    var onControlLevelPrefsChanged: ((Int, List<ControlLevelItem>) -> Unit)? = null
    var onShowMainStatusBarChanged: ((Boolean) -> Unit)? = null
    var onLowPerformanceModeChanged: ((Boolean) -> Unit)? = null
    var onScopeFpsChanged: ((Int) -> Unit)? = null
    var onMicPrewarmChanged: ((Boolean) -> Unit)? = null
    var onTxAudioSourceChanged: ((RadioUiState) -> Unit)? = null
    var onTxBridgeGainChanged: ((Int) -> Unit)? = null
    var onLocalAudioFileChanged: ((String?, String?) -> Unit)? = null
    var onLocalAudioLoopChanged: ((Boolean) -> Unit)? = null
    var onTxAudioSlotChanged: ((TxAudioSlotConfig) -> Unit)? = null
    var onSelectedTxAudioSlotChanged: ((Int) -> Unit)? = null
    var onBeforeDisconnect: (suspend (TransportKind?) -> Unit)? = null
    var onFavoritesChanged: ((List<FavoriteChannel>) -> Unit)? = null
    var onScanSpeedChanged: ((ScanSpeedPreset) -> Unit)? = null
    var qsoRecordingsDir: File? = null

    private val _openFavoritesEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val openFavoritesEvents: SharedFlow<Unit> = _openFavoritesEvents.asSharedFlow()

    @Volatile
    private var pendingSquelchDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingSMeterDeferred: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingFreqDeferred: CompletableDeferred<Long>? = null

    @Volatile
    private var pendingVfoModeDeferred: CompletableDeferred<VfoModeState>? = null

    @Volatile
    private var pendingRfPowerDeferred: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingSwrDeferred: CompletableDeferred<Int>? = null

    private val swrPort = object : SwrRadioPort {
        override suspend fun readFrequency(): Long? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            val deferred = CompletableDeferred<Long>()
            pendingFreqDeferred = deferred
            return try {
                if (active.send(CivCommands.readFrequency(to = targetCivAddress))) {
                    withTimeoutOrNull(350L) { deferred.await() } ?: _uiState.value.frequencyHz
                } else {
                    _uiState.value.frequencyHz
                }
            } finally {
                if (pendingFreqDeferred === deferred) pendingFreqDeferred = null
            }
        }

        override suspend fun readVfoMode(): VfoModeState? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            val deferred = CompletableDeferred<VfoModeState>()
            pendingVfoModeDeferred = deferred
            val fallback = _uiState.value.let { VfoModeState(it.mode, it.dataMode, it.filter) }
            return try {
                if (active.send(CivCommands.readVfoMode(to = targetCivAddress))) {
                    withTimeoutOrNull(350L) { deferred.await() } ?: fallback
                } else {
                    fallback
                }
            } finally {
                if (pendingVfoModeDeferred === deferred) pendingVfoModeDeferred = null
            }
        }

        override suspend fun readRfPowerRaw(): Int? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            val deferred = CompletableDeferred<Int>()
            pendingRfPowerDeferred = deferred
            val fallback = _uiState.value.rfPowerLevel
            return try {
                if (active.send(CivCommands.readLevel(CivCommands.LEVEL_RF_POWER, to = targetCivAddress))) {
                    withTimeoutOrNull(350L) { deferred.await() } ?: fallback
                } else {
                    fallback
                }
            } finally {
                if (pendingRfPowerDeferred === deferred) pendingRfPowerDeferred = null
            }
        }

        override suspend fun setFrequency(hz: Long): Boolean {
            val active = transport ?: return false
            if (active.state.value != LinkState.READY) return false
            _uiState.value = _uiState.value.copy(frequencyHz = hz)
            return active.send(CivCommands.setFrequency(hz, to = targetCivAddress))
        }

        override suspend fun setMode(mode: Mode, data: Boolean, filter: FilterSlot): Boolean {
            val active = transport ?: return false
            if (active.state.value != LinkState.READY) return false
            _uiState.value = _uiState.value.copy(mode = mode, dataMode = data, filter = filter)
            return active.send(CivCommands.setVfoMode(mode, data, filter, to = targetCivAddress))
        }

        override suspend fun setRfPowerRaw(raw: Int): Boolean {
            val active = transport ?: return false
            if (active.state.value != LinkState.READY) return false
            val clamped = raw.coerceIn(0, 255)
            _uiState.value = _uiState.value.copy(rfPowerLevel = clamped)
            return active.send(CivCommands.setLevel(CivCommands.LEVEL_RF_POWER, clamped, to = targetCivAddress))
        }

        override suspend fun setPtt(on: Boolean): Boolean {
            val active = transport ?: return false
            if (on && active.state.value != LinkState.READY) return false
            return active.send(CivCommands.setPtt(on, to = targetCivAddress))
        }

        override suspend fun readSwrRaw(timeoutMs: Long): Int? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            pendingSwrDeferred?.cancel()
            val deferred = CompletableDeferred<Int>()
            pendingSwrDeferred = deferred
            return try {
                if (!active.send(CivCommands.readSwrMeter(to = targetCivAddress))) {
                    null
                } else {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                }
            } finally {
                if (pendingSwrDeferred === deferred) pendingSwrDeferred = null
            }
        }
    }

    private val swrSweepEngine = SwrSweepEngine(
        port = swrPort,
        scope = scope
    )

    private val scannerPort = object : ScannerRadioPort {
        override suspend fun tuneToChannel(channel: FavoriteChannel): Boolean {
            val active = transport ?: return false
            if (active.state.value != LinkState.READY) return false
            applyFavoriteChannelToRadio(channel)
            return true
        }

        override suspend fun readSquelchOpen(timeoutMs: Long): Boolean? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            // 先清空可能残留的旧等待器，确保只采纳本次查询发出后的最新回包
            pendingSquelchDeferred?.cancel()
            val deferred = CompletableDeferred<Boolean>()
            pendingSquelchDeferred = deferred
            return try {
                val sent = active.send(CivCommands.readSquelchStatus(to = targetCivAddress))
                if (!sent) {
                    null
                } else {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                }
            } finally {
                if (pendingSquelchDeferred === deferred) {
                    pendingSquelchDeferred = null
                }
            }
        }

        override suspend fun readSMeterRaw(): Int? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            val deferred = CompletableDeferred<Int>()
            pendingSMeterDeferred = deferred
            val sent = active.send(CivCommands.readMeter(CivCommands.METER_S_METER, to = targetCivAddress))
            if (!sent) {
                pendingSMeterDeferred = null
                return _uiState.value.meters[MeterId.S_METER]?.raw
            }
            return (withTimeoutOrNull(120L) { deferred.await() }
                ?: _uiState.value.meters[MeterId.S_METER]?.raw)
                .also { if (pendingSMeterDeferred === deferred) pendingSMeterDeferred = null }
        }
    }

    private val scannerEngine = ChannelScannerEngine(
        port = scannerPort,
        scope = scope,
        clock = clock
    )

    private val audioTxStateChannel = Channel<Pair<Boolean, Boolean>>(Channel.CONFLATED)

    private var transport: RadioTransport? = null

    private var connectJob: Job? = null
    private var disconnectJob: Job? = null
    private var collectJob: Job? = null
    private var pollJob: Job? = null
    private var txTickerJob: Job? = null
    private var memoryScanJob: Job? = null
    private var holdRepeatJob: Job? = null

    @Volatile
    private var preferredCivAddress: Int? = null

    @Volatile
    private var scopeSubscribedToRadio: Boolean = false

    @Volatile
    private var uiForeground: Boolean = true

    @Volatile
    private var savedVoiceTxRestoreMode: TxAudioSourceKind? = null

    private val _uiState = MutableStateFlow(
        RadioUiState(
            primaryPtt = hardwarePtt.getPrimaryPttConfig(),
            customSlots = hardwarePtt.getSlotConfigs()
        )
    )
    val uiState: StateFlow<RadioUiState> = _uiState.asStateFlow()

    private val _sweeps = MutableSharedFlow<ScopeSweep>(extraBufferCapacity = 32)
    val sweeps: SharedFlow<ScopeSweep> = _sweeps.asSharedFlow()

    private val _logs = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val logs: SharedFlow<String> = _logs.asSharedFlow()

    init {
        scannerEngine.setLinkConnected(false)
        swrSweepEngine.setLinkConnected(false)
        scope.launch {
            var lastSwrStatus: SwrSweepStatus? = null
            swrSweepEngine.state.collect { st ->
                _uiState.value = _uiState.value.copy(swrSweepState = st)
                if (lastSwrStatus != st.status) {
                    when (st.status) {
                        SwrSweepStatus.COMPLETED -> {
                            val best = st.bestPoint
                            if (best != null) {
                                emitLog("[SWR扫频] 完成，最低驻波 %.2f @ %.3f MHz".format(best.swr, best.frequencyHz / 1_000_000.0))
                            } else {
                                emitLog("[SWR扫频] 完成")
                            }
                        }
                        SwrSweepStatus.ABORTED -> {
                            val reasonText = when (st.abortReason) {
                                SwrAbortReason.USER_CANCELLED -> "用户停止/关闭"
                                SwrAbortReason.LINK_LOST -> "链路断开急停"
                                SwrAbortReason.SNAPSHOT_FAILED -> "读取原电台参数失败"
                                SwrAbortReason.SETUP_FAILED -> "切换FM低功率失败"
                                SwrAbortReason.STEP_TIMEOUT -> "单点测波超时"
                                SwrAbortReason.RADIO_REJECTED -> "电台拒绝指令"
                                null -> "已中止"
                            }
                            emitLog("[SWR扫频] $reasonText，已还原=${st.restored}")
                        }
                        else -> Unit
                    }
                    lastSwrStatus = st.status
                }
            }
        }
        scope.launch {
            var lastStatus: ScannerStatus? = null
            var lastHoldId: String? = null
            scannerEngine.state.collect { st ->
                _uiState.value = _uiState.value.copy(scannerState = st)
                if (st.status == ScannerStatus.HOLDING && st.currentChannel?.id != lastHoldId) {
                    lastHoldId = st.currentChannel?.id
                    emitLog("[扫频] 驻留：${st.currentChannel?.name ?: ""} (${st.currentChannel?.frequencyHz ?: 0} Hz)")
                } else if (st.status != ScannerStatus.HOLDING) {
                    lastHoldId = null
                }
                if (lastStatus != null && lastStatus != ScannerStatus.IDLE && st.status == ScannerStatus.IDLE) {
                    val reasonLabel = when (st.stopReason) {
                        ScannerStopReason.PTT_PRESSED -> "PTT发射急停"
                        ScannerStopReason.MANUAL_FREQ_CHANGE -> "手动改频终止"
                        ScannerStopReason.LINK_LOST -> "链路断开终止"
                        ScannerStopReason.USER_STOP -> "用户停止"
                        ScannerStopReason.NO_SCAN_CHANNELS -> "无已勾选扫描频点"
                        ScannerStopReason.TUNE_FAILED -> "调谐失败"
                        null -> "已停止"
                    }
                    emitLog("[扫频] $reasonLabel")
                }
                lastStatus = st.status
            }
        }
        if (audioEngine != null) {
            scope.launch {
                audioEngine.replayController.state.collect { rState ->
                    _uiState.value = _uiState.value.copy(replayState = rState)
                }
            }
            scope.launch {
                var wasRecording = false
                audioEngine.recordingState.collect { rec ->
                    _uiState.value = _uiState.value.copy(
                        isQsoRecording = rec.isRecording,
                        qsoRecordingFileName = rec.file?.name,
                        qsoRecordingDurationMs = rec.durationMs
                    )
                    if (wasRecording && !rec.isRecording) {
                        refreshQsoRecordings()
                    }
                    wasRecording = rec.isRecording
                }
            }
            scope.launch(Dispatchers.IO) {
                for ((shouldMute, isTx) in audioTxStateChannel) {
                    audioEngine.onTxStateChanged(
                        shouldMuteSpeaker = shouldMute,
                        isTransmitting = isTx
                    )
                }
            }
        }
    }

    private val targetCivAddress: Int
        get() = preferredCivAddress ?: transport?.radioCivAddress ?: CivFrame.ADDRESS_IC705

    fun connect(newTransport: RadioTransport, config: TransportConfig) {
        connectJob?.cancel()
        stopHoldRepeatTicker()
        scopeSubscribedToRadio = false
        connectJob = scope.launch {
            disconnectJob?.join()
            audioEngine?.stop()
            pollJob?.cancel()
            pollJob = null
            val oldTransport = transport
            if (oldTransport != null && oldTransport.state.value == LinkState.READY) {
                withTimeoutOrNull(BEFORE_DISCONNECT_TIMEOUT_MS) {
                    onBeforeDisconnect?.invoke(_uiState.value.transportKind)
                }
            }
            oldTransport?.disconnect()
            collectJob?.cancel()
            collectJob = null
            hardwarePtt.resetPressedState()
            scopeAssembler.reset()
            meterPoller.reset()
            txController.onLinkLost()

            when (newTransport) {
                is WifiUdpTransport -> newTransport.pttResultListener = txController
                is BluetoothSppTransport -> newTransport.pttResultListener = txController
            }
            transport = newTransport
            _uiState.value = _uiState.value.copy(
                linkState = LinkState.DISCOVERING,
                transportKind = newTransport.kind,
                lastTransportKind = newTransport.kind,
                capabilities = newTransport.capabilities,
                radioCivAddress = preferredCivAddress ?: newTransport.radioCivAddress,
                meters = emptyMap(),
                audioStats = AudioStats(),
                audioError = null,
                rxMuted = false
            )
            startTxTicker()
            emitLog("开始连接：$config")

            collectJob = scope.launch {
                launch {
                    newTransport.state.collectLatest { state ->
                        _uiState.value = _uiState.value.copy(
                            linkState = state,
                            radioCivAddress = preferredCivAddress ?: newTransport.radioCivAddress
                        )
                        if (state == LinkState.READY) {
                            scannerEngine.setLinkConnected(true)
                            swrSweepEngine.setLinkConnected(true)
                            if (newTransport.capabilities.audio && newTransport is AudioTransport) {
                                audioEngine?.start(newTransport)
                            } else {
                                audioEngine?.stop()
                            }
                            startRadioPolling(newTransport.capabilities)
                        } else {
                            scannerEngine.onConnectionLost()
                            swrSweepEngine.onConnectionLost()
                            scopeSubscribedToRadio = false
                            txController.onLinkLost()
                            stopRadioPolling()
                            audioEngine?.stop()
                        }
                        syncTxStateToUi()
                    }
                }
                launch {
                    newTransport.heartbeats.collect { atMs ->
                        txController.onHeartbeat(atMs)
                    }
                }
                launch {
                    newTransport.incoming.collect { frame ->
                        handleIncomingFrame(frame)
                    }
                }
                launch {
                    newTransport.logs.collect { log ->
                        emitLog(formatLog(log))
                    }
                }
                audioEngine?.let { engine ->
                    launch {
                        var lastStatsEmitMs = 0L
                        engine.stats.collect { stats ->
                            val now = clock()
                            if (shouldEmitAudioStats(_uiState.value.audioStats, stats, now, lastStatsEmitMs)) {
                                lastStatsEmitMs = now
                                _uiState.value = _uiState.value.copy(audioStats = stats)
                            }
                        }
                    }
                    launch {
                        engine.error.collect { err ->
                            _uiState.value = _uiState.value.copy(audioError = err)
                            if (err != null) emitLog("[E] $err")
                        }
                    }
                }
            }

            val ok = newTransport.connect(config)
            if (!ok) {
                emitLog("连接未成功（见上方错误日志）")
            }
        }
    }

    fun setRecordAudioPermission(granted: Boolean) {
        _uiState.value = _uiState.value.copy(hasRecordAudioPermission = granted)
    }

    fun disconnect() {
        scannerEngine.onConnectionLost()
        swrSweepEngine.onConnectionLost()
        connectJob?.cancel()
        connectJob = null
        scopeSubscribedToRadio = false
        stopHoldRepeatTicker()
        stopRadioPolling()
        txTickerJob?.cancel()
        txTickerJob = null
        hardwarePtt.resetPressedState()
        txController.onLinkLost()
        audioEngine?.stop()
        syncTxStateToUi()
        val active = transport
        val activeKind = _uiState.value.transportKind
        disconnectJob?.cancel()
        disconnectJob = scope.launch {
            if (active != null && active.state.value == LinkState.READY) {
                withTimeoutOrNull(BEFORE_DISCONNECT_TIMEOUT_MS) {
                    onBeforeDisconnect?.invoke(activeKind)
                }
            }
            collectJob?.cancel()
            collectJob = null
            if (transport === active) {
                transport = null
            }
            active?.disconnect()
            _uiState.value = _uiState.value.copy(linkState = LinkState.DISCONNECTED)
            emitLog("已断开")
        }
    }

    /**
     * 同步阻塞断开（限时 500ms）：用于 `onTaskRemoved` 或 `onDestroy`，
     * 确保进程被系统销毁前把 TOKEN_REMOVE + DISCONNECT UDP 包发给电台。
     */
    fun disconnectBlocking(timeoutMs: Long = 500L) {
        scannerEngine.onConnectionLost()
        swrSweepEngine.onConnectionLost()
        disconnectJob?.cancel()
        disconnectJob = null
        stopHoldRepeatTicker()
        stopRadioPolling()
        txTickerJob?.cancel()
        txTickerJob = null
        collectJob?.cancel()
        collectJob = null
        connectJob?.cancel()
        connectJob = null
        scopeSubscribedToRadio = false
        hardwarePtt.resetPressedState()
        txController.onLinkLost()
        audioEngine?.stop()
        val active = transport
        val activeKind = _uiState.value.transportKind
        if (active != null) {
            runBlocking(Dispatchers.IO) {
                if (active.state.value == LinkState.READY && onBeforeDisconnect != null) {
                    withTimeoutOrNull(minOf(250L, timeoutMs / 2)) {
                        onBeforeDisconnect?.invoke(activeKind)
                    }
                }
                if (transport === active) {
                    transport = null
                }
                withTimeoutOrNull(timeoutMs) {
                    active.disconnect()
                }
            }
        } else {
            transport = null
        }
        _uiState.value = _uiState.value.copy(linkState = LinkState.DISCONNECTED)
    }

    /**
     * 只读查询电台当前 DATA OFF MOD (0x1A 0x05 0x01 0x18) 设置并做严格格式校验。
     * 超时、电台拒绝(FA)或回帧不匹配 01 18 <00..03> 时均返回 null。
     */
    suspend fun queryDataOffMod(timeoutMs: Long = 1_200L): DataOffModInput? {
        val active = transport ?: return null
        if (active.state.value != LinkState.READY) return null
        val civTarget = preferredCivAddress ?: active.radioCivAddress
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    active.incoming.mapNotNull { frame ->
                        when {
                            CivReplies.isNg(frame) -> Result.failure<DataOffModInput>(IllegalStateException("NG"))
                            else -> CivReplies.dataOffMod(frame)?.let { Result.success(it) }
                        }
                    }.firstOrNull()
                }
                val sent = active.send(CivCommands.readDataOffMod(to = civTarget))
                if (!sent) {
                    waiter.cancel()
                    null
                } else {
                    waiter.await()?.getOrNull()
                }
            }
        }
    }

    /**
     * 写入电台 DATA OFF MOD (0x1A 0x05 0x01 0x18 <00..03>) 并等待电台 FB 确认。
     */
    suspend fun setDataOffMod(target: DataOffModInput, timeoutMs: Long = 1_200L): Boolean {
        val active = transport ?: return false
        if (active.state.value != LinkState.READY) return false
        val civTarget = preferredCivAddress ?: active.radioCivAddress
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    active.incoming.mapNotNull { frame ->
                        when {
                            CivReplies.isAck(frame) -> true
                            CivReplies.isNg(frame) -> false
                            else -> null
                        }
                    }.firstOrNull()
                }
                val sent = active.send(CivCommands.setDataOffMod(target, to = civTarget))
                if (!sent) {
                    waiter.cancel()
                    false
                } else {
                    waiter.await() == true
                }
            }
        } ?: false
    }

    fun release() {
        disconnectBlocking()
    }

    // ---------------- 阶段 5/6A 主 PTT + 四通道实体侧键 / 环境状态 ----------------

    fun restorePrimaryPtt(config: PrimaryPttConfig) {
        val cleared = hardwarePtt.restorePrimaryPtt(config)
        syncHoldRepeatTicker()
        syncHardwareStateToUi()
        if (cleared.isNotEmpty()) {
            onCustomSlotsChanged?.invoke(hardwarePtt.getSlotConfigs())
        }
    }

    fun setPrimaryPttLocked(locked: Boolean) {
        val updated = hardwarePtt.setPrimaryPttLocked(locked)
        syncHardwareStateToUi()
        emitLog("[主PTT] ${if (locked) "已锁定（防误操作）" else "已解锁（可检测绑定或清除）"}")
        onPrimaryPttChanged?.invoke(updated)
    }

    fun toggleLearnPrimaryPtt(): Boolean {
        if (hardwarePtt.learningPrimaryPtt) {
            hardwarePtt.cancelLearning()
            emitLog("[主PTT] 已取消检测绑定")
            syncHardwareStateToUi()
            return false
        }
        val started = hardwarePtt.startLearningPrimaryPtt()
        if (!started) {
            val msg = "主 PTT 已锁定，请先解锁再检测绑定"
            emitLog("[主PTT] $msg")
            onLearnFeedback?.invoke(msg)
            syncHardwareStateToUi()
            return false
        }
        emitLog("[主PTT] 请按下要绑定为主实体 PTT 的物理按键…")
        syncHardwareStateToUi()
        return true
    }

    fun clearPrimaryPtt(): Boolean {
        val cleared = hardwarePtt.clearPrimaryPtt()
        if (cleared == null) {
            val msg = "主 PTT 已锁定，请先解锁再清除"
            emitLog("[主PTT] $msg")
            onLearnFeedback?.invoke(msg)
            return false
        }
        syncHardwareStateToUi()
        emitLog("[主PTT] 已清除主实体 PTT 绑定")
        onPrimaryPttChanged?.invoke(cleared)
        return true
    }

    fun cancelAnyKeyLearning() {
        if (hardwarePtt.learningPrimaryPtt || hardwarePtt.learningSlot != null) {
            hardwarePtt.cancelLearning()
            syncHardwareStateToUi()
        }
        onExternalKeyLearningCancelled?.invoke()
    }

    fun restoreCustomSlots(configs: List<CustomSlotConfig>) {
        hardwarePtt.restoreSlots(configs)
        syncHardwareStateToUi()
    }

    fun toggleLearnCustomSlot(slotIndex: Int): Boolean {
        val current = hardwarePtt.learningSlot
        return if (current == slotIndex) {
            hardwarePtt.cancelLearning()
            emitLog("[录键] 已取消通道 $slotIndex 录制")
            syncHardwareStateToUi()
            false
        } else {
            hardwarePtt.startLearningSlot(slotIndex)
            emitLog("[录键] 请按下要绑定到通道 $slotIndex 的物理侧键…")
            syncHardwareStateToUi()
            true
        }
    }

    fun clearCustomSlot(slotIndex: Int) {
        hardwarePtt.clearSlot(slotIndex)
        syncHoldRepeatTicker()
        syncHardwareStateToUi()
        emitLog("[录键] 已清空通道 $slotIndex")
        onCustomSlotsChanged?.invoke(hardwarePtt.getSlotConfigs())
    }

    fun setCustomSlotAction(slotIndex: Int, action: CustomKeyAction) {
        hardwarePtt.setSlotAction(slotIndex, action)
        syncHoldRepeatTicker()
        syncHardwareStateToUi()
        emitLog("[通道$slotIndex] 功能已设为: ${action.label}")
        onCustomSlotsChanged?.invoke(hardwarePtt.getSlotConfigs())
    }

    fun triggerCustomAction(action: CustomKeyAction, isRepeat: Boolean = false) {
        executeCustomAction(action, isRepeat)
    }

    fun logExternalMessage(message: String) {
        emitLog(message)
    }

    fun onHardwareKeyEvent(event: PttKeyEvent): Boolean {
        if (onHardwareKeyIntercept?.invoke(event) == true) {
            return true
        }
        val outcome = hardwarePtt.onKeyEvent(event)
        syncHoldRepeatTicker()
        return when (outcome) {
            PttDispatchOutcome.Ignored -> false
            PttDispatchOutcome.ConsumedNoAction -> true
            is PttDispatchOutcome.PrimaryPttLearned -> {
                syncHardwareStateToUi()
                val conflictNote = if (outcome.clearedSlotIndices.isNotEmpty()) {
                    "（已自动清除通道 ${outcome.clearedSlotIndices.joinToString("/")} 冲突键）"
                } else {
                    ""
                }
                val msg = "主实体 PTT 已绑定 ${outcome.config.keyDisplayLabel()}$conflictNote"
                emitLog("[主PTT] $msg（${outcome.path.label}）")
                onLearnFeedback?.invoke(msg)
                onPrimaryPttChanged?.invoke(outcome.config)
                if (outcome.clearedSlotIndices.isNotEmpty()) {
                    onCustomSlotsChanged?.invoke(hardwarePtt.getSlotConfigs())
                }
                true
            }
            is PttDispatchOutcome.PrimaryPttLearnRejected -> {
                syncHardwareStateToUi()
                emitLog("[主PTT拒绝] ${outcome.reason}")
                onLearnFeedback?.invoke(outcome.reason)
                true
            }
            is PttDispatchOutcome.SlotLearned -> {
                syncHardwareStateToUi()
                val msg = "通道 ${outcome.config.slotIndex} 已绑定 ${outcome.config.keyDisplayLabel()}"
                emitLog("[录键] $msg（${outcome.path.label}）")
                onLearnFeedback?.invoke(msg)
                onCustomSlotsChanged?.invoke(hardwarePtt.getSlotConfigs())
                true
            }
            is PttDispatchOutcome.SlotLearnRejected -> {
                emitLog("[录键拒绝] ${outcome.reason}")
                onLearnFeedback?.invoke(outcome.reason)
                true
            }
            is PttDispatchOutcome.TriggerPressed -> {
                syncHardwareStateToUi()
                emitLog("[实体PTT] 按下 ${outcome.keyName}(keyCode=${outcome.keyCode}) 路径=${outcome.path.label}")
                onPttPressed(outcome.source)
                true
            }
            is PttDispatchOutcome.TriggerReleased -> {
                syncHardwareStateToUi()
                emitLog("[实体PTT] 松开 ${outcome.keyName}(keyCode=${outcome.keyCode}) 路径=${outcome.path.label}")
                onPttReleased()
                true
            }
            is PttDispatchOutcome.CustomActionTriggered -> {
                if (!outcome.isRepeat) {
                    emitLog("[通道${outcome.slotIndex}] ${outcome.keyName}(${outcome.keyCode}) -> ${outcome.action.label}")
                }
                executeCustomAction(outcome.action, outcome.isRepeat)
                true
            }
        }
    }

    fun updateHardwareEnvironment(
        wakeLockHeld: Boolean? = null,
        batteryOptimizationIgnored: Boolean? = null
    ) {
        _uiState.value = _uiState.value.copy(
            wakeLockHeld = wakeLockHeld ?: _uiState.value.wakeLockHeld,
            batteryOptimizationIgnored = batteryOptimizationIgnored ?: _uiState.value.batteryOptimizationIgnored
        )
    }

    // ---------------- 阶段 6B 模块显隐与停流联动 ----------------

    fun setPreferredCivAddress(address: Int?) {
        val valid = address?.takeIf { it in 0x01..0xDF }
        preferredCivAddress = valid
        val resolved = valid ?: transport?.radioCivAddress ?: CivFrame.ADDRESS_IC705
        _uiState.value = _uiState.value.copy(radioCivAddress = resolved)
    }

    fun setLastTransportKind(kind: TransportKind) {
        _uiState.value = _uiState.value.copy(lastTransportKind = kind)
    }

    fun setTouchPttToggleMode(enabled: Boolean) {
        val prev = _uiState.value
        if (prev.touchPttToggleMode == enabled) return
        _uiState.value = prev.copy(touchPttToggleMode = enabled)
        onTouchPttToggleModeChanged?.invoke(enabled)
        if (!enabled && prev.txState !is TxState.Idle) {
            onPttReleased()
        }
    }

    fun setModuleVisibility(
        showMeters: Boolean = _uiState.value.showMeters,
        showScope: Boolean = _uiState.value.showScope,
        showFunctionsAndLevels: Boolean = _uiState.value.showFunctionsAndLevels,
        showTouchPtt: Boolean = _uiState.value.showTouchPtt
    ) {
        val prev = _uiState.value
        val metersRestored = !prev.showMeters && showMeters
        _uiState.value = prev.copy(
            showMeters = showMeters,
            showScope = showScope,
            showFunctionsAndLevels = showFunctionsAndLevels,
            showTouchPtt = showTouchPtt
        )
        if (metersRestored) {
            meterPoller.reset()
        }
        if (prev.showScope && !showScope) {
            scopeAssembler.reset()
        }
        syncScopeSubscriptionIfNeeded()
    }

    fun setControlLevelConfig(count: Int, items: List<ControlLevelItem>) {
        val validCount = count.coerceIn(1, ControlLevelItem.entries.size)
        val normalized = items.distinct().toMutableList()
        for (fallback in ControlLevelItem.entries) {
            if (normalized.size >= validCount) break
            if (fallback !in normalized) normalized += fallback
        }
        val finalItems = normalized.take(validCount)
        _uiState.value = _uiState.value.copy(
            controlLevelCount = validCount,
            controlLevelItems = finalItems
        )
        onControlLevelPrefsChanged?.invoke(validCount, finalItems)
    }

    fun setShowMainStatusBar(enabled: Boolean) {
        if (_uiState.value.showMainStatusBar == enabled) return
        _uiState.value = _uiState.value.copy(showMainStatusBar = enabled)
        onShowMainStatusBarChanged?.invoke(enabled)
    }

    fun applyPerfSettings(lowPerformanceMode: Boolean, scopeFps: Int) {
        val validFps = ScopeFpsOption.fromFps(scopeFps).fps
        if (_uiState.value.lowPerformanceMode == lowPerformanceMode && _uiState.value.scopeFps == validFps) {
            return
        }
        _uiState.value = _uiState.value.copy(
            lowPerformanceMode = lowPerformanceMode,
            scopeFps = validFps
        )
    }

    fun setLowPerformanceMode(enabled: Boolean) {
        if (_uiState.value.lowPerformanceMode == enabled) return
        _uiState.value = _uiState.value.copy(lowPerformanceMode = enabled)
        onLowPerformanceModeChanged?.invoke(enabled)
    }

    fun setScopeFps(fps: Int) {
        val validFps = ScopeFpsOption.fromFps(fps).fps
        if (_uiState.value.scopeFps == validFps) return
        _uiState.value = _uiState.value.copy(scopeFps = validFps)
        onScopeFpsChanged?.invoke(validFps)
    }

    fun setUiForeground(foreground: Boolean) {
        if (uiForeground == foreground) return
        uiForeground = foreground
        if (foreground) {
            if (_uiState.value.showMeters) {
                meterPoller.reset()
            }
        } else {
            swrSweepEngine.cancel()
            scopeAssembler.reset()
        }
        syncScopeSubscriptionIfNeeded()
    }

    private fun syncHardwareStateToUi() {
        _uiState.value = _uiState.value.copy(
            primaryPtt = hardwarePtt.getPrimaryPttConfig(),
            learningPrimaryPtt = hardwarePtt.learningPrimaryPtt,
            learningSlot = hardwarePtt.learningSlot,
            customSlots = hardwarePtt.getSlotConfigs(),
            activePttPathLabel = hardwarePtt.lastActivePath.label
        )
    }

    private fun executeCustomAction(action: CustomKeyAction, isRepeat: Boolean) {
        if (action == CustomKeyAction.NONE) return
        if (action == CustomKeyAction.OPEN_FAVORITES) {
            if (!isRepeat) requestOpenFavorites()
            return
        }
        if (action == CustomKeyAction.TOGGLE_RX_MUTE) {
            toggleRxMuted()
            return
        }
        val voiceSlot = action.txAudioSlotIndexOrNull()
        if (voiceSlot != null) {
            if (!isRepeat) {
                triggerVoiceTxSlot(voiceSlot)
            }
            return
        }
        if (_uiState.value.linkState != LinkState.READY) {
            if (!isRepeat) emitLog("[侧键] 未连接电台，已忽略 ${action.label}")
            return
        }
        when (action) {
            CustomKeyAction.NONE,
            CustomKeyAction.TOGGLE_RX_MUTE,
            CustomKeyAction.PTT_HOLD,
            CustomKeyAction.PTT_TOGGLE -> Unit
            CustomKeyAction.FREQ_UP -> stepFrequency(_uiState.value.tuningStepHz)
            CustomKeyAction.FREQ_DOWN -> stepFrequency(-_uiState.value.tuningStepHz)
            CustomKeyAction.CYCLE_MODE -> cycleMode()
            CustomKeyAction.TOGGLE_PREAMP -> toggleFunction(CivCommands.FUNC_PREAMP)
            CustomKeyAction.TOGGLE_NR -> toggleFunction(CivCommands.FUNC_NR)
            CustomKeyAction.TOGGLE_NB -> toggleFunction(CivCommands.FUNC_NB)
            CustomKeyAction.TOGGLE_ANF -> toggleFunction(CivCommands.FUNC_ANF)
            CustomKeyAction.CYCLE_ATT -> cycleAttenuator()
            CustomKeyAction.CYCLE_STEP -> cycleTuningStep()
            CustomKeyAction.TOGGLE_VFO -> selectVfo(!_uiState.value.vfoA)
            CustomKeyAction.TOGGLE_SPLIT -> toggleSplit()
            CustomKeyAction.MEMORY_CH_UP -> stepMemoryChannel(1)
            CustomKeyAction.MEMORY_CH_DOWN -> stepMemoryChannel(-1)
            CustomKeyAction.TOGGLE_VFO_MEMORY -> setMemoryMode(!_uiState.value.memoryMode)
            CustomKeyAction.OPEN_FAVORITES -> if (!isRepeat) requestOpenFavorites()
            CustomKeyAction.TOGGLE_FAVORITE_SCAN -> if (!isRepeat) toggleFavoriteScan()
            CustomKeyAction.NEXT_FAVORITE_CHANNEL -> if (!isRepeat) nextFavoriteChannel()
            CustomKeyAction.REPLAY_RECENT_15S -> if (!isRepeat) replayRecentSeconds(15)
            CustomKeyAction.TOGGLE_QSO_RECORDING -> if (!isRepeat) toggleQsoRecording()
            CustomKeyAction.TX_AUDIO_SLOT_1,
            CustomKeyAction.TX_AUDIO_SLOT_2,
            CustomKeyAction.TX_AUDIO_SLOT_3,
            CustomKeyAction.TX_AUDIO_SLOT_4,
            CustomKeyAction.TX_AUDIO_SLOT_5,
            CustomKeyAction.TX_AUDIO_SLOT_6 -> Unit
        }
    }

    fun toggleRxMuted() {
        val state = _uiState.value
        if (!state.capabilities.audio || audioEngine == null) {
            emitLog("[侧键] 当前链路不支持本地音频静音")
            onLearnFeedback?.invoke("蓝牙模式不支持本地音频静音")
            return
        }
        val next = !state.rxMuted
        _uiState.value = state.copy(rxMuted = next)
        audioEngine.setManualMute(next)
        emitLog(if (next) "[语音] 本地接收已静音" else "[语音] 已取消本地接收静音")
    }

    fun cycleMode() {
        val s = _uiState.value
        val idx = CYCLE_MODES.indexOf(s.mode)
        val next = CYCLE_MODES[(idx + 1) % CYCLE_MODES.size]
        setMode(next, data = s.dataMode, filter = s.filter)
    }

    fun cycleTuningStep() {
        val cur = _uiState.value.tuningStepHz
        val idx = TUNING_STEPS_HZ.indexOf(cur)
        val next = TUNING_STEPS_HZ[(idx + 1) % TUNING_STEPS_HZ.size]
        setTuningStep(next)
        emitLog("[步进] 已切换至 ${next}Hz")
    }

    // ---------------- PTT（全部走 TxController） ----------------

    fun setMicPrewarmEnabled(enabled: Boolean) {
        if (_uiState.value.micPrewarmEnabled == enabled) return
        _uiState.value = _uiState.value.copy(micPrewarmEnabled = enabled)
        audioEngine?.let { engine ->
            scope.launch(Dispatchers.IO) {
                engine.setMicPrewarmEnabled(enabled)
            }
        }
        onMicPrewarmChanged?.invoke(enabled)
    }

    fun applyTxAudioSourceSettings(
        supportsPlaybackBridge: Boolean,
        mode: TxAudioSourceKind,
        gainDb: Int,
        fileUri: String?,
        fileName: String?,
        loopEnabled: Boolean,
        projectionReady: Boolean,
        txAudioSlots: List<TxAudioSlotConfig> = _uiState.value.txAudioSlots,
        selectedTxAudioSlot: Int = _uiState.value.selectedTxAudioSlot
    ) {
        val effectiveMode = if (!supportsPlaybackBridge && mode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE) {
            TxAudioSourceKind.MIC
        } else {
            mode
        }
        val normalizedSlots = (1..AppSettingsStore.TX_AUDIO_SLOT_COUNT).map { idx ->
            txAudioSlots.firstOrNull { it.slotIndex == idx } ?: TxAudioSlotConfig(idx)
        }
        val validSlot = selectedTxAudioSlot.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
        val activeSlot = normalizedSlots.firstOrNull { it.slotIndex == validSlot }
        val next = _uiState.value.copy(
            supportsPlaybackBridge = supportsPlaybackBridge,
            txAudioSourceMode = effectiveMode,
            txBridgeGainDb = gainDb.coerceIn(TxPcmProcessor.MIN_GAIN_DB, TxPcmProcessor.MAX_GAIN_DB),
            localAudioFileUri = activeSlot?.uri ?: fileUri,
            localAudioFileName = activeSlot?.displayName ?: fileName,
            localAudioLoopEnabled = loopEnabled,
            txAudioSlots = normalizedSlots,
            selectedTxAudioSlot = validSlot,
            mediaProjectionReady = projectionReady
        )
        _uiState.value = next
        onTxAudioSourceChanged?.invoke(next)
    }

    fun setTxAudioSlot(slotIndex: Int, uri: String?, displayName: String?) {
        val idx = slotIndex.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
        val cleanUri = uri?.takeIf { it.isNotBlank() }
        val cleanName = displayName?.takeIf { it.isNotBlank() }?.let { AppSettingsStore.stripFileExtension(it) }
        val updated = TxAudioSlotConfig(idx, cleanUri, cleanName)
        val nextList = _uiState.value.txAudioSlots.map { if (it.slotIndex == idx) updated else it }
        val isSelected = _uiState.value.selectedTxAudioSlot == idx
        val next = _uiState.value.copy(
            txAudioSlots = nextList,
            localAudioFileUri = if (isSelected) cleanUri else _uiState.value.localAudioFileUri,
            localAudioFileName = if (isSelected) cleanName else _uiState.value.localAudioFileName
        )
        _uiState.value = next
        onTxAudioSlotChanged?.invoke(updated)
        if (isSelected) {
            onLocalAudioFileChanged?.invoke(cleanUri, cleanName)
        }
        onTxAudioSourceChanged?.invoke(next)
    }

    fun clearTxAudioSlot(slotIndex: Int) {
        setTxAudioSlot(slotIndex, null, null)
    }

    fun selectTxAudioSlot(slotIndex: Int) {
        val idx = slotIndex.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
        val slot = _uiState.value.txAudioSlots.firstOrNull { it.slotIndex == idx }
        val next = _uiState.value.copy(
            selectedTxAudioSlot = idx,
            localAudioFileUri = slot?.uri,
            localAudioFileName = slot?.displayName
        )
        _uiState.value = next
        onSelectedTxAudioSlotChanged?.invoke(idx)
        onLocalAudioFileChanged?.invoke(slot?.uri, slot?.displayName)
        onTxAudioSourceChanged?.invoke(next)
    }

    fun triggerVoiceTxSlot(slotIndex: Int): PttRequestResult {
        val idx = slotIndex.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
        val state = _uiState.value
        if (state.activeVoiceTxSlot != null) {
            // 语音发射过程中再次按同一实体键（或任意语音键）立即停发并还原音源
            onPttReleased()
            return PttRequestResult.REFUSED_ABORTED
        }
        if (state.linkState != LinkState.READY) {
            val msg = "未连接电台，无法语音发射 T$idx"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.REFUSED_NO_LINK
        }
        if (!state.capabilities.audio) {
            val msg = "蓝牙仅控制模式不支持语音发射 T$idx"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.REFUSED_NO_LINK
        }
        val slot = state.txAudioSlots.firstOrNull { it.slotIndex == idx }
        if (slot == null || !slot.isBound()) {
            val msg = "槽位 T$idx 未绑定音频文件，请在功能设置中选择"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.REFUSED_ABORTED
        }

        savedVoiceTxRestoreMode = state.txAudioSourceMode
        val tempState = state.copy(
            txAudioSourceMode = TxAudioSourceKind.LOCAL_AUDIO_FILE,
            activeVoiceTxSlot = idx
        )
        _uiState.value = tempState
        onTxAudioSourceChanged?.invoke(tempState)

        val result = txController.onPttPressed(PttSource.HARDWARE_KEY)
        if (result == PttRequestResult.STARTED) {
            val ch = transport as? PttCommandChannel
            if (ch != null) {
                txController.drainCommands().forEach { ch.dispatch(it) }
            }
            emitLog("[语音槽位] 一键发射 T$idx：${slot.shortLabel()}")
            syncTxStateToUi()
        } else {
            restoreVoiceTxSourceIfNeeded()
            emitLog("[语音槽位] 发射被拒绝：$result")
            syncTxStateToUi()
        }
        return result
    }

    fun onVoiceTxPlaybackEnded() {
        if (_uiState.value.activeVoiceTxSlot == null) return
        emitLog("[语音槽位] T${_uiState.value.activeVoiceTxSlot} 播完自动停发并还原音源")
        onPttReleased()
    }

    private fun restoreVoiceTxSourceIfNeeded() {
        val restore = savedVoiceTxRestoreMode ?: return
        savedVoiceTxRestoreMode = null
        val next = _uiState.value.copy(
            txAudioSourceMode = restore,
            activeVoiceTxSlot = null
        )
        _uiState.value = next
        onTxAudioSourceChanged?.invoke(next)
    }

    fun setTxAudioSourceMode(mode: TxAudioSourceKind): Boolean {
        val prev = _uiState.value
        if (mode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE && !prev.supportsPlaybackBridge) {
            val fallback = prev.copy(txAudioSourceMode = TxAudioSourceKind.MIC)
            _uiState.value = fallback
            emitLog("[音源] 当前系统低于 Android 10 (API < 29)，不支持应用音频桥接，已回退麦克风")
            onTxAudioSourceChanged?.invoke(fallback)
            return false
        }
        if (prev.txAudioSourceMode == mode) return true
        val next = prev.copy(txAudioSourceMode = mode)
        _uiState.value = next
        emitLog("[音源] 切换发射音源：${mode.label}")
        onTxAudioSourceChanged?.invoke(next)
        return true
    }

    fun setTxBridgeGainDb(gainDb: Int) {
        val clamped = gainDb.coerceIn(TxPcmProcessor.MIN_GAIN_DB, TxPcmProcessor.MAX_GAIN_DB)
        if (_uiState.value.txBridgeGainDb == clamped) return
        val next = _uiState.value.copy(txBridgeGainDb = clamped)
        _uiState.value = next
        onTxBridgeGainChanged?.invoke(clamped)
    }

    fun setLocalAudioFile(uri: String?, name: String?) {
        val next = _uiState.value.copy(
            localAudioFileUri = uri?.takeIf { it.isNotBlank() },
            localAudioFileName = name?.takeIf { it.isNotBlank() }
        )
        _uiState.value = next
        onLocalAudioFileChanged?.invoke(next.localAudioFileUri, next.localAudioFileName)
        onTxAudioSourceChanged?.invoke(next)
    }

    fun setLocalAudioLoopEnabled(enabled: Boolean) {
        if (_uiState.value.localAudioLoopEnabled == enabled) return
        val next = _uiState.value.copy(localAudioLoopEnabled = enabled)
        _uiState.value = next
        onLocalAudioLoopChanged?.invoke(enabled)
        onTxAudioSourceChanged?.invoke(next)
    }

    fun setMediaProjectionReady(ready: Boolean) {
        if (_uiState.value.mediaProjectionReady == ready) return
        val next = _uiState.value.copy(mediaProjectionReady = ready)
        _uiState.value = next
        onTxAudioSourceChanged?.invoke(next)
    }

    fun onMediaProjectionRevoked(reason: String = "媒体内录授权已取消，已自动切回麦克风") {
        val prev = _uiState.value
        val wasBridge = prev.txAudioSourceMode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE
        if (wasBridge && prev.txState !is TxState.Idle) {
            onPttReleased()
        }
        val next = _uiState.value.copy(
            mediaProjectionReady = false,
            txAudioSourceMode = if (wasBridge) TxAudioSourceKind.MIC else _uiState.value.txAudioSourceMode
        )
        _uiState.value = next
        emitLog("[音源] $reason")
        onLearnFeedback?.invoke(reason)
        onTxAudioSourceChanged?.invoke(next)
    }

    fun onPttPressed(source: PttSource = PttSource.PTT_BUTTON): PttRequestResult {
        scannerEngine.onPttPressed()
        swrSweepEngine.cancel()
        audioEngine?.replayController?.onPttPressed()
        val state = _uiState.value
        if (state.activeVoiceTxSlot != null) {
            // T1-T6 语音发射期间按主 PTT 键立即中断停发并还原音源
            onPttReleased()
            return PttRequestResult.REFUSED_ABORTED
        }
        if (state.capabilities.audio) {
            when (state.txAudioSourceMode) {
                TxAudioSourceKind.MIC -> {
                    if (!state.hasRecordAudioPermission) {
                        emitLog("缺少麦克风权限，拒绝发射")
                        syncTxStateToUi()
                        return PttRequestResult.REFUSED_ABORTED
                    }
                }
                TxAudioSourceKind.LOCAL_AUDIO_FILE -> {
                    val selectedSlot = state.txAudioSlots.firstOrNull { it.slotIndex == state.selectedTxAudioSlot }
                    val effectiveUri = selectedSlot?.uri ?: state.localAudioFileUri
                    if (effectiveUri.isNullOrBlank()) {
                        val msg = "未选择本地音频文件，请在功能设置中选择后再发射"
                        emitLog("[音源] $msg")
                        onLearnFeedback?.invoke(msg)
                        syncTxStateToUi()
                        return PttRequestResult.REFUSED_ABORTED
                    }
                }
                TxAudioSourceKind.APP_PLAYBACK_BRIDGE -> {
                    if (!state.supportsPlaybackBridge || !state.mediaProjectionReady) {
                        val msg = "应用音频桥接未授权或不可用，请在功能设置授权"
                        emitLog("[音源] $msg")
                        onLearnFeedback?.invoke(msg)
                        syncTxStateToUi()
                        return PttRequestResult.REFUSED_ABORTED
                    }
                    if (!state.hasRecordAudioPermission) {
                        emitLog("应用音频桥接缺少录音权限，拒绝发射")
                        syncTxStateToUi()
                        return PttRequestResult.REFUSED_ABORTED
                    }
                }
            }
        }
        val result = txController.onPttPressed(source)
        if (result == PttRequestResult.STARTED) {
            // 稳妥低延迟：第一时间派发 CI-V 发射指令，再异步切换音频通路
            val ch = transport as? PttCommandChannel
            if (ch != null) {
                txController.drainCommands().forEach { ch.dispatch(it) }
            }
        } else {
            emitLog("发射被拒绝：$result")
        }
        syncTxStateToUi()
        return result
    }

    fun onPttReleased() {
        scannerEngine.onPttReleased()
        audioEngine?.replayController?.onPttReleased()
        txController.onPttReleased()
        // 稳妥低延迟：第一时间派发 CI-V 停发指令，不被音频停止阻塞
        val ch = transport as? PttCommandChannel
        if (ch != null) {
            txController.drainCommands().forEach { ch.dispatch(it) }
        }
        restoreVoiceTxSourceIfNeeded()
        syncTxStateToUi()
    }

    fun acknowledgeOffAlarm() {
        txController.acknowledgeOffAlarm()
        syncTxStateToUi()
    }

    // ---------------- 电台控制操作（全部透传 targetCivAddress） ----------------

    fun setFrequency(hz: Long) {
        if (hz !in 30_000L..470_000_000L) return
        scannerEngine.onManualFrequencyChanged(hz)
        _uiState.value = _uiState.value.copy(frequencyHz = hz)
        sendCiv(CivCommands.setFrequency(hz, to = targetCivAddress))
    }

    fun stepFrequency(deltaHz: Long) {
        val cur = _uiState.value.frequencyHz ?: return
        val next = (cur + deltaHz).coerceIn(30_000L, 470_000_000L)
        setFrequency(next)
    }

    fun setTuningStep(stepHz: Long) {
        _uiState.value = _uiState.value.copy(tuningStepHz = stepHz)
    }

    fun setMode(mode: Mode, data: Boolean = _uiState.value.dataMode, filter: FilterSlot = _uiState.value.filter) {
        _uiState.value = _uiState.value.copy(mode = mode, dataMode = data, filter = filter)
        sendCiv(CivCommands.setVfoMode(mode, data, filter, to = targetCivAddress))
    }

    fun selectVfo(vfoA: Boolean) {
        _uiState.value = _uiState.value.copy(vfoA = vfoA)
        sendCiv(CivCommands.selectVfo(vfoA, to = targetCivAddress))
    }

    fun toggleSplit() {
        val next = !_uiState.value.split
        _uiState.value = _uiState.value.copy(split = next)
        sendCiv(CivCommands.setSplit(next, to = targetCivAddress))
    }

    // ---------------- 阶段 8A 城市 U/V 中继与只读存储信道 ----------------

    fun setDuplexMode(duplex: DuplexMode) {
        _uiState.value = _uiState.value.copy(duplexMode = duplex)
        sendCiv(CivCommands.setDuplexMode(duplex, to = targetCivAddress))
    }

    fun setOffsetFrequency(offsetHz: Long) {
        val clamped = offsetHz.coerceAtLeast(0L)
        _uiState.value = _uiState.value.copy(offsetHz = clamped)
        sendCiv(CivCommands.setOffsetFrequency(clamped, to = targetCivAddress))
    }

    fun setToneMode(mode: ToneMode) {
        _uiState.value = _uiState.value.copy(toneMode = mode)
        val to = targetCivAddress
        when (mode) {
            ToneMode.OFF -> {
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to))
            }
            ToneMode.TONE -> {
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TONE, 1, to = to))
            }
            ToneMode.TSQL -> {
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TSQL, 1, to = to))
            }
            ToneMode.DTCS -> {
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to))
                sendCiv(CivCommands.setFunction(CivCommands.FUNC_DTCS, 1, to = to))
            }
        }
    }

    fun setToneFrequency(tenthsHz: Int) {
        val clamped = tenthsHz.coerceIn(600, 2600)
        _uiState.value = _uiState.value.copy(toneTenthsHz = clamped)
        val to = targetCivAddress
        if (_uiState.value.toneMode == ToneMode.TSQL) {
            sendCiv(CivCommands.setTsqlFrequency(clamped, to = to))
        } else {
            sendCiv(CivCommands.setToneFrequency(clamped, to = to))
        }
    }

    fun setDtcs(code: Int, polarity: DtcsPolarity = _uiState.value.dtcsPolarity) {
        val valid = code.coerceIn(1, 777)
        _uiState.value = _uiState.value.copy(dtcsCode = valid, dtcsPolarity = polarity)
        sendCiv(CivCommands.setDtcsCode(valid, polarity, to = targetCivAddress))
    }

    fun setTxMeterConfig(count: Int, selectedIds: List<MeterId>) {
        val validCount = if (count == 3) 3 else 2
        val normalized = selectedIds
            .filter { it in AppSettingsStore.ALLOWED_TX_METERS }
            .distinct()
            .toMutableList()
        for (fallback in AppSettingsStore.ALLOWED_TX_METERS) {
            if (normalized.size >= validCount) break
            if (fallback !in normalized) normalized += fallback
        }
        val finalIds = normalized.take(validCount)
        _uiState.value = _uiState.value.copy(
            txMeterCount = validCount,
            txMeterIds = finalIds
        )
        onTxMeterPrefsChanged?.invoke(validCount, finalIds)
    }

    fun setMemoryMode(enabled: Boolean) {
        val cur = _uiState.value
        _uiState.value = cur.copy(memoryMode = enabled)
        val to = targetCivAddress
        if (enabled) {
            memoryScanJob?.cancel()
            memoryScanJob = scope.launch {
                val active = transport ?: return@launch
                if (active.state.value != LinkState.READY) return@launch
                active.send(CivCommands.selectMemoryMode(to = to))
                delay(40L)
                active.send(CivCommands.selectMemoryGroup(cur.memoryGroup, to = to))
                delay(40L)
                active.send(CivCommands.selectMemoryChannel(cur.memoryChannel, to = to))
                delay(40L)
                active.send(CivCommands.readMemoryChannel(cur.memoryGroup, cur.memoryChannel, to = to))
            }
        } else {
            sendCiv(CivCommands.setVfoModeSelected(to = to))
        }
    }

    fun selectMemoryChannel(channel: Int, group: Int = _uiState.value.memoryGroup) {
        val validCh = channel.coerceIn(1, 109)
        val validGroup = group.coerceIn(0, 99)
        val prevGroup = _uiState.value.memoryGroup
        val cached = _uiState.value.memoryChannels.firstOrNull {
            it.group == validGroup && it.channel == validCh
        }
        _uiState.value = _uiState.value.copy(
            memoryMode = true,
            memoryGroup = validGroup,
            memoryChannel = validCh,
            memoryChannelName = cached?.name ?: ""
        )
        val to = targetCivAddress
        memoryScanJob?.cancel()
        memoryScanJob = scope.launch {
            val active = transport ?: return@launch
            if (active.state.value != LinkState.READY) return@launch
            active.send(CivCommands.selectMemoryMode(to = to))
            delay(40L)
            if (validGroup != prevGroup) {
                active.send(CivCommands.selectMemoryGroup(validGroup, to = to))
                delay(40L)
            }
            active.send(CivCommands.selectMemoryChannel(validCh, to = to))
            delay(40L)
            active.send(CivCommands.readMemoryChannel(validGroup, validCh, to = to))
        }
    }

    fun stepMemoryChannel(delta: Int) {
        val cur = _uiState.value
        val next = (((cur.memoryChannel - 1 + delta) % 99) + 99) % 99 + 1
        selectMemoryChannel(next, cur.memoryGroup)
    }

    /** 纯只读批量查询普通存储信道（1A 00），单协程串行节流发包，严禁写入/修改/清空电台内存。 */
    fun scanMemoryChannels(group: Int = _uiState.value.memoryGroup, range: IntRange = 1..20) {
        val validGroup = group.coerceIn(0, 99)
        _uiState.value = _uiState.value.copy(
            memoryGroup = validGroup,
            memoryChannels = _uiState.value.memoryChannels.filter { it.group != validGroup }
        )
        val to = targetCivAddress
        memoryScanJob?.cancel()
        memoryScanJob = scope.launch {
            val active = transport ?: return@launch
            if (active.state.value != LinkState.READY) return@launch
            emitLog("[只读扫描] 开始串行读取分组 %02d 信道 %d~%d".format(validGroup, range.first, range.last))
            for (ch in range) {
                if (!isActive) break
                if (ch in 1..109) {
                    active.send(CivCommands.readMemoryChannel(validGroup, ch, to = to))
                    delay(65L)
                }
            }
        }
    }

    fun setLevel(sub: Int, raw: Int) {
        val clamped = raw.coerceIn(0, 255)
        _uiState.value = when (sub) {
            CivCommands.LEVEL_AF -> _uiState.value.copy(afLevel = clamped)
            CivCommands.LEVEL_RF -> _uiState.value.copy(rfLevel = clamped)
            CivCommands.LEVEL_SQL -> _uiState.value.copy(sqlLevel = clamped)
            CivCommands.LEVEL_RF_POWER -> _uiState.value.copy(rfPowerLevel = clamped)
            else -> _uiState.value
        }
        sendCiv(CivCommands.setLevel(sub, clamped, to = targetCivAddress))
    }

    fun toggleFunction(sub: Int) {
        val cur = _uiState.value
        val next = when (sub) {
            CivCommands.FUNC_PREAMP -> !cur.preamp
            CivCommands.FUNC_NB -> !cur.nb
            CivCommands.FUNC_NR -> !cur.nr
            CivCommands.FUNC_ANF -> !cur.anf
            CivCommands.FUNC_COMP -> !cur.comp
            else -> return
        }
        _uiState.value = when (sub) {
            CivCommands.FUNC_PREAMP -> cur.copy(preamp = next)
            CivCommands.FUNC_NB -> cur.copy(nb = next)
            CivCommands.FUNC_NR -> cur.copy(nr = next)
            CivCommands.FUNC_ANF -> cur.copy(anf = next)
            CivCommands.FUNC_COMP -> cur.copy(comp = next)
            else -> cur
        }
        sendCiv(CivCommands.setFunction(sub, if (next) 1 else 0, to = targetCivAddress))
    }

    fun cycleAttenuator() {
        val next = if (_uiState.value.attenuatorDb == 0) 12 else 0
        _uiState.value = _uiState.value.copy(attenuatorDb = next)
        sendCiv(CivCommands.setAttenuator(next, to = targetCivAddress))
    }

    fun toggleScopeEnabled() {
        if (!_uiState.value.capabilities.scope) return
        val next = !_uiState.value.scopeEnabled
        _uiState.value = _uiState.value.copy(scopeEnabled = next)
        if (!next) {
            scopeAssembler.reset()
        }
        syncScopeSubscriptionIfNeeded()
    }

    private fun syncScopeSubscriptionIfNeeded() {
        val active = transport ?: run {
            scopeSubscribedToRadio = false
            return
        }
        val state = _uiState.value
        val desired = uiForeground &&
            active.state.value == LinkState.READY &&
            active.capabilities.scope &&
            state.scopeEnabled &&
            state.showScope
        if (desired == scopeSubscribedToRadio) return
        scopeSubscribedToRadio = desired
        val addr = targetCivAddress
        scope.launch {
            // 仅控制 CI-V 频谱数据输出 (27 11 01/00)，严禁发送 27 10 01/00 以免改变电台本机屏幕状态
            active.send(CivCommands.setScopeDataOutput(desired, to = addr))
        }
    }

    fun toggleScopeMode() {
        if (!_uiState.value.capabilities.scope) return
        val next = if (_uiState.value.scopeMode == ScopeMode.CENTER) ScopeMode.FIXED else ScopeMode.CENTER
        _uiState.value = _uiState.value.copy(scopeMode = next)
        sendCiv(CivCommands.setScopeMode(next == ScopeMode.CENTER, to = targetCivAddress))
    }

    fun cycleScopeSpan() {
        if (!_uiState.value.capabilities.scope) return
        val idx = SCOPE_SPANS_HZ.indexOf(_uiState.value.scopeSpanHz)
        val next = SCOPE_SPANS_HZ[(idx + 1) % SCOPE_SPANS_HZ.size]
        _uiState.value = _uiState.value.copy(scopeSpanHz = next)
        sendCiv(CivCommands.setScopeSpan(next, to = targetCivAddress))
    }

    // ---------------- 内部调度 ----------------

    private fun sendCiv(frame: CivFrame) {
        val active = transport ?: return
        if (active.state.value != LinkState.READY) return
        scope.launch { active.send(frame) }
    }

    // ---------------- F2 30秒瞬时回放与通联 WAV 录音 ----------------

    fun isWifiAudioModeReady(): Boolean {
        val s = _uiState.value
        return s.linkState == LinkState.READY && s.capabilities.audio && audioEngine != null
    }

    fun replayRecentSeconds(seconds: Int): Boolean {
        val s = _uiState.value
        if (!s.capabilities.audio || s.linkState != LinkState.READY || audioEngine == null) {
            emitLog("[语音回放] 仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            onLearnFeedback?.invoke("仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            return false
        }
        val pcm = audioEngine.snapshotRecentPcm(seconds)
        if (pcm.isEmpty()) {
            emitLog("[语音回放] 接收缓冲为空，暂无可回放语音")
            onLearnFeedback?.invoke("暂无可回放的接收语音")
            return false
        }
        val started = audioEngine.startPcmReplay(pcm)
        if (started) {
            emitLog("[语音回放] 开始回放最近 ${seconds}s 接收语音 (${pcm.size} B)")
        } else {
            emitLog("[语音回放] 当前发射中，无法启动回放")
        }
        return started
    }

    fun playRecordedWav(file: File): Boolean {
        val s = _uiState.value
        if (!s.capabilities.audio || s.linkState != LinkState.READY || audioEngine == null) {
            emitLog("[语音回放] 仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            onLearnFeedback?.invoke("仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            return false
        }
        if (!file.exists() || file.length() <= QsoWavRecorder.WAV_HEADER_BYTES) {
            emitLog("[语音回放] 录音文件无效：${file.name}")
            onLearnFeedback?.invoke("录音文件无效或为空")
            return false
        }
        val allBytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        val pcm = allBytes.copyOfRange(QsoWavRecorder.WAV_HEADER_BYTES, allBytes.size)
        val started = audioEngine.startPcmReplay(pcm)
        if (started) {
            emitLog("[语音回放] 试听录音：${file.name}")
        }
        return started
    }

    fun stopAudioReplay() {
        audioEngine?.stopReplay()
    }

    fun toggleQsoRecording(): Boolean {
        val engine = audioEngine
        val s = _uiState.value
        if (engine != null && s.isQsoRecording) {
            val saved = engine.stopQsoRecording()
            refreshQsoRecordings()
            if (saved != null) {
                emitLog("[通联录音] 已保存：${saved.name}")
                onLearnFeedback?.invoke("录音已保存：${saved.name}")
            }
            return true
        }
        if (!s.capabilities.audio || s.linkState != LinkState.READY || engine == null) {
            emitLog("[通联录音] 仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            onLearnFeedback?.invoke("仅 Wi-Fi 语音模式支持瞬时回放与通联录音")
            return false
        }
        val dir = qsoRecordingsDir ?: run {
            emitLog("[通联录音] 未配置录音保存目录")
            return false
        }
        dir.mkdirs()
        val freq = s.frequencyHz ?: 0L
        val fileName = QsoWavRecorder.buildFileName(clock(), freq, s.mode.label)
        val target = File(dir, fileName)
        val ok = engine.startQsoRecording(target)
        if (ok) {
            emitLog("[通联录音] 开始录制：$fileName")
        }
        return ok
    }

    fun refreshQsoRecordings() {
        val dir = qsoRecordingsDir
        if (dir == null || !dir.exists()) {
            _uiState.value = _uiState.value.copy(qsoRecordings = emptyList())
            return
        }
        val bytesPerSec = (AudioConfig.SAMPLE_RATE_HZ * AudioConfig.CHANNELS * AudioConfig.BYTES_PER_SAMPLE).toLong()
        val items = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                val dataBytes = (f.length() - QsoWavRecorder.WAV_HEADER_BYTES).coerceAtLeast(0L)
                val durSec = if (bytesPerSec > 0L) dataBytes / bytesPerSec else 0L
                QsoRecordingItem(file = f, name = f.name, sizeBytes = f.length(), durationSec = durSec)
            }
            .orEmpty()
        _uiState.value = _uiState.value.copy(qsoRecordings = items)
    }

    fun deleteQsoRecording(file: File) {
        if (_uiState.value.qsoRecordingFileName == file.name && _uiState.value.isQsoRecording) {
            audioEngine?.stopQsoRecording()
        }
        if (file.exists()) {
            file.delete()
        }
        refreshQsoRecordings()
    }

    // ---------------- F3 便携天线 SWR 扫频 ----------------

    fun startSwrSweep(
        stepHz: Long,
        pointCount: Int,
        powerPercent: Int = SwrSweepConfig.DEFAULT_TX_POWER_PERCENT,
        bandPreset: AmateurBandSweepPreset? = null
    ): Boolean {
        val s = _uiState.value
        if (s.linkState != LinkState.READY) {
            emitLog("[SWR扫频] 未连接电台，无法启动扫频")
            onLearnFeedback?.invoke("未连接电台，无法启动 SWR 扫频")
            return false
        }
        val centerFreq = bandPreset?.centerHz ?: s.frequencyHz
        if (centerFreq == null || centerFreq <= 0L) {
            emitLog("[SWR扫频] 当前频率无效，无法启动扫频")
            onLearnFeedback?.invoke("当前频率无效，请先同步电台频率")
            return false
        }
        if (txController.isTransmitting) {
            emitLog("[SWR扫频] 正在语音发射，拒绝启动扫频")
            onLearnFeedback?.invoke("发射中禁止启动 SWR 扫频")
            return false
        }
        if (s.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        val safePower = powerPercent.coerceIn(1, SwrSweepConfig.HARD_MAX_POWER_PERCENT)
        val effStepHz = bandPreset?.stepHz ?: stepHz
        val effPoints = bandPreset?.pointCount ?: pointCount
        val cfg = SwrSweepConfig(
            centerFrequencyHz = centerFreq,
            stepHz = effStepHz,
            pointCount = effPoints,
            txPowerPercent = safePower,
            bandPreset = bandPreset
        )
        if (bandPreset != null) {
            emitLog(
                "[SWR扫频] 全波段启动：${bandPreset.label} (%.3f-%.3f MHz, %d点, 功率 %d%%)".format(
                    bandPreset.startHz / 1_000_000.0,
                    bandPreset.endHz / 1_000_000.0,
                    effPoints,
                    safePower
                )
            )
        } else {
            emitLog("[SWR扫频] 启动：中心 %.3f MHz，步进 %d kHz，%d 点，功率 %d%%".format(centerFreq / 1_000_000.0, effStepHz / 1_000L, effPoints, safePower))
        }
        return swrSweepEngine.start(cfg)
    }

    fun cancelSwrSweep() {
        swrSweepEngine.cancel()
    }

    fun tuneToSwrBestPoint(): Boolean {
        val best = _uiState.value.swrSweepState.bestPoint ?: return false
        if (_uiState.value.linkState != LinkState.READY) return false
        setFrequency(best.frequencyHz)
        emitLog("[SWR扫频] 已切至最低驻波点：%.3f MHz (SWR %.2f)".format(best.frequencyHz / 1_000_000.0, best.swr))
        return true
    }

    // ---------------- F1 本地收藏夹与自动扫频 ----------------

    fun loadFavorites(list: List<FavoriteChannel>) {
        _uiState.value = _uiState.value.copy(favorites = list)
    }

    fun setScanSpeedPreset(preset: ScanSpeedPreset) {
        if (_uiState.value.scanSpeedPreset != preset) {
            _uiState.value = _uiState.value.copy(scanSpeedPreset = preset)
            onScanSpeedChanged?.invoke(preset)
            emitLog("[扫频] 步进速度已切换：${preset.label}")
        }
        scannerEngine.updateConfig(preset.toScannerConfig())
    }

    fun requestOpenFavorites() {
        _openFavoritesEvents.tryEmit(Unit)
    }

    fun saveCurrentAsFavorite(rawName: String): FavoriteChannel? {
        val s = _uiState.value
        val freq = s.frequencyHz ?: return null
        val trimmedName = rawName.trim().ifEmpty {
            val mhz = freq / 1_000_000.0
            String.format(java.util.Locale.US, "%.3f %s", mhz, s.mode.label)
        }
        val item = FavoriteChannel(
            id = java.util.UUID.randomUUID().toString(),
            name = trimmedName,
            frequencyHz = freq,
            mode = s.mode,
            filter = s.filter,
            dataMode = s.dataMode,
            duplex = s.duplexMode,
            repeaterOffsetHz = if (s.offsetHz > 0L) s.offsetHz else null,
            toneMode = s.toneMode,
            toneTenthsHz = if (s.toneMode == ToneMode.TONE || s.toneMode == ToneMode.TSQL) s.toneTenthsHz else null,
            dtcsCode = if (s.toneMode == ToneMode.DTCS) s.dtcsCode else null,
            dtcsPolarity = if (s.toneMode == ToneMode.DTCS) s.dtcsPolarity else null,
            scanEnabled = true
        )
        val updated = s.favorites + item
        _uiState.value = s.copy(favorites = updated)
        onFavoritesChanged?.invoke(updated)
        emitLog("[收藏夹] 已收藏：${item.name} (${item.frequencyHz} Hz ${item.mode.label})")
        return item
    }

    fun toggleFavoriteScanEnabled(id: String, enabled: Boolean) {
        val s = _uiState.value
        val updated = s.favorites.map { if (it.id == id) it.copy(scanEnabled = enabled) else it }
        _uiState.value = s.copy(favorites = updated)
        onFavoritesChanged?.invoke(updated)
    }

    fun deleteFavorite(id: String) {
        val s = _uiState.value
        val updated = s.favorites.filterNot { it.id == id }
        if (updated.size == s.favorites.size) return
        if (s.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        _uiState.value = _uiState.value.copy(favorites = updated)
        onFavoritesChanged?.invoke(updated)
    }

    fun tuneToFavorite(channel: FavoriteChannel) {
        if (_uiState.value.linkState != LinkState.READY) {
            emitLog("[收藏夹] 未连接电台，无法切换频点")
            onLearnFeedback?.invoke("未连接电台，无法切换收藏频点")
            return
        }
        if (_uiState.value.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        scope.launch {
            applyFavoriteChannelToRadio(channel)
            emitLog("[收藏夹] 已切换：${channel.name} (${channel.frequencyHz} Hz ${channel.mode.label})")
        }
    }

    fun toggleFavoriteScan() {
        if (_uiState.value.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
            return
        }
        if (_uiState.value.linkState != LinkState.READY) {
            emitLog("[扫频] 未连接电台，无法开始扫频")
            onLearnFeedback?.invoke("未连接电台，无法开始扫频")
            return
        }
        val favorites = _uiState.value.favorites
        if (favorites.none { it.scanEnabled }) {
            emitLog("[扫频] 没有勾选参与扫描的收藏频点")
            onLearnFeedback?.invoke("请先勾选至少一个参与扫描的频点")
            return
        }
        if (scannerEngine.start(favorites)) {
            emitLog("[扫频] 开始轮询收藏频点（共 ${favorites.count { it.scanEnabled }} 个）")
        }
    }

    fun nextFavoriteChannel() {
        val s = _uiState.value
        if (s.linkState != LinkState.READY) {
            emitLog("[收藏夹] 未连接电台，无法切换下一频点")
            return
        }
        val candidates = s.favorites.filter { it.scanEnabled }.ifEmpty { s.favorites }
        if (candidates.isEmpty()) {
            emitLog("[收藏夹] 收藏列表为空")
            onLearnFeedback?.invoke("收藏夹为空")
            return
        }
        val curFreq = s.frequencyHz
        val curMode = s.mode
        val curIdx = candidates.indexOfFirst { it.frequencyHz == curFreq && it.mode == curMode }
        val next = candidates[(curIdx + 1) % candidates.size]
        tuneToFavorite(next)
        onLearnFeedback?.invoke("切换收藏：${next.name}")
    }

    private suspend fun applyFavoriteChannelToRadio(channel: FavoriteChannel) {
        val active = transport ?: return
        if (active.state.value != LinkState.READY) return
        val prev = _uiState.value
        val to = targetCivAddress
        val commands = buildFavoriteTuneCommands(prev, channel, to)
        _uiState.value = prev.copy(
            frequencyHz = channel.frequencyHz,
            mode = channel.mode,
            dataMode = channel.dataMode,
            filter = channel.filter,
            duplexMode = channel.duplex,
            offsetHz = channel.repeaterOffsetHz ?: prev.offsetHz,
            toneMode = channel.toneMode,
            toneTenthsHz = channel.toneTenthsHz ?: prev.toneTenthsHz,
            dtcsCode = channel.dtcsCode ?: prev.dtcsCode,
            dtcsPolarity = channel.dtcsPolarity ?: prev.dtcsPolarity
        )
        for (cmd in commands) {
            active.send(cmd)
        }
    }

    /**
     * 差量构建收藏频点切换所需的 CI-V 指令：跳过未变化的模式/滤波/中继频差与亚音，
     * 大幅减少每跳串口/UDP 排队耗时。
     */
    internal fun buildFavoriteTuneCommands(
        prev: RadioUiState,
        target: FavoriteChannel,
        to: Int = targetCivAddress
    ): List<CivFrame> {
        val cmds = mutableListOf<CivFrame>()
        if (prev.frequencyHz != target.frequencyHz) {
            cmds += CivCommands.setFrequency(target.frequencyHz, to = to)
        }
        if (prev.mode != target.mode || prev.dataMode != target.dataMode || prev.filter != target.filter) {
            cmds += CivCommands.setVfoMode(target.mode, target.dataMode, target.filter, to = to)
        }
        if (prev.duplexMode != target.duplex) {
            cmds += CivCommands.setDuplexMode(target.duplex, to = to)
        }
        if (target.repeaterOffsetHz != null && prev.offsetHz != target.repeaterOffsetHz) {
            cmds += CivCommands.setOffsetFrequency(target.repeaterOffsetHz!!, to = to)
        }
        if (prev.toneMode != target.toneMode) {
            when (target.toneMode) {
                ToneMode.OFF -> {
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to)
                }
                ToneMode.TONE -> {
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 1, to = to)
                }
                ToneMode.TSQL -> {
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 1, to = to)
                }
                ToneMode.DTCS -> {
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to)
                    cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 1, to = to)
                }
            }
        }
        when (target.toneMode) {
            ToneMode.TONE -> {
                val tenths = target.toneTenthsHz
                if (tenths != null && (prev.toneMode != target.toneMode || prev.toneTenthsHz != tenths)) {
                    cmds += CivCommands.setToneFrequency(tenths.coerceIn(600, 2600), to = to)
                }
            }
            ToneMode.TSQL -> {
                val tenths = target.toneTenthsHz
                if (tenths != null && (prev.toneMode != target.toneMode || prev.toneTenthsHz != tenths)) {
                    cmds += CivCommands.setTsqlFrequency(tenths.coerceIn(600, 2600), to = to)
                }
            }
            ToneMode.DTCS -> {
                val code = target.dtcsCode
                val pol = target.dtcsPolarity ?: DtcsPolarity.NORMAL_NORMAL
                if (code != null && (prev.toneMode != target.toneMode || prev.dtcsCode != code || prev.dtcsPolarity != pol)) {
                    cmds += CivCommands.setDtcsCode(code.coerceIn(1, 777), pol, to = to)
                }
            }
            ToneMode.OFF -> Unit
        }
        return cmds
    }

    private fun startTxTicker() {
        if (txTickerJob?.isActive == true) return
        txTickerJob = scope.launch {
            while (isActive) {
                // 仅推进超时/重发状态机；绝不在这里喂假心跳，也不跑侧键空转轮询。
                txController.tick()
                val channel = transport as? PttCommandChannel
                if (channel != null) {
                    txController.drainCommands().forEach { channel.dispatch(it) }
                }
                syncTxStateToUi()
                delay(TX_TICKER_INTERVAL_MS)
            }
        }
    }

    /**
     * 按需启停短生命周期侧键长按连发协程：
     * 仅在 FREQ_UP / FREQ_DOWN 等支持按住连发的侧键处于按下态时启动，松手或断开即刻取消，常态下零空转协程。
     */
    private fun syncHoldRepeatTicker() {
        if (!hardwarePtt.hasActiveHoldRepeat()) {
            stopHoldRepeatTicker()
            return
        }
        if (holdRepeatJob?.isActive == true) return
        holdRepeatJob = scope.launch {
            while (isActive && hardwarePtt.hasActiveHoldRepeat()) {
                delay(TX_TICKER_INTERVAL_MS)
                if (!isActive || !hardwarePtt.hasActiveHoldRepeat()) break
                hardwarePtt.tickRepeats().forEach { repeatEvt ->
                    executeCustomAction(repeatEvt.action, isRepeat = true)
                }
            }
        }
    }

    private fun stopHoldRepeatTicker() {
        holdRepeatJob?.cancel()
        holdRepeatJob = null
    }

    private fun startRadioPolling(caps: TransportCapabilities) {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            val active = transport ?: return@launch
            val addr = targetCivAddress
            _uiState.value = _uiState.value.copy(radioCivAddress = addr)

            // 初始同步一次频率、模式、电平和功能开关
            val initialQueries = listOf(
                CivCommands.readFrequency(to = addr),
                CivCommands.readVfoMode(to = addr),
                CivCommands.readLevel(CivCommands.LEVEL_AF, to = addr),
                CivCommands.readLevel(CivCommands.LEVEL_RF, to = addr),
                CivCommands.readLevel(CivCommands.LEVEL_SQL, to = addr),
                CivCommands.readLevel(CivCommands.LEVEL_RF_POWER, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_PREAMP, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_NB, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_NR, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_ANF, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_COMP, to = addr)
            )
            for (cmd in initialQueries) {
                if (!isActive || active.state.value != LinkState.READY) return@launch
                active.send(cmd)
                delay(45)
            }
            syncScopeSubscriptionIfNeeded()

            var lastSlowPollMs = 0L
            while (isActive && active.state.value == LinkState.READY) {
                val now = clock()
                if (uiForeground && _uiState.value.showMeters) {
                    val sub = meterPoller.next(txController.isTransmitting, now)
                    if (sub != null) {
                        active.send(CivCommands.readMeter(sub, to = addr))
                    }
                }
                if (now - lastSlowPollMs >= SLOW_POLL_INTERVAL_MS) {
                    lastSlowPollMs = now
                    active.send(CivCommands.readFrequency(to = addr))
                    delay(35)
                    active.send(CivCommands.readVfoMode(to = addr))
                }
                delay(POLL_TICK_MS)
            }
        }
    }

    private fun stopRadioPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun handleIncomingFrame(frame: CivFrame) {
        val sweep = scopeAssembler.offer(frame)
        if (sweep != null) {
            val s = _uiState.value
            if (uiForeground && s.capabilities.scope && s.showScope && s.scopeEnabled) {
                _sweeps.tryEmit(sweep)
            }
            return
        }

        CivReplies.frequency(frame)?.let { hz ->
            pendingFreqDeferred?.complete(hz)
            if (_uiState.value.swrSweepState.status == SwrSweepStatus.IDLE ||
                _uiState.value.swrSweepState.status == SwrSweepStatus.COMPLETED ||
                _uiState.value.swrSweepState.status == SwrSweepStatus.ABORTED
            ) {
                scannerEngine.onManualFrequencyChanged(hz)
            }
            _uiState.value = _uiState.value.copy(frequencyHz = hz)
            return
        }
        CivReplies.vfoMode(frame)?.let { vfo ->
            pendingVfoModeDeferred?.complete(vfo)
            _uiState.value = _uiState.value.copy(
                mode = vfo.mode,
                dataMode = vfo.data,
                filter = vfo.filter
            )
            return
        }
        CivReplies.mode(frame)?.let { m ->
            _uiState.value = _uiState.value.copy(mode = m)
            return
        }
        CivReplies.level(frame)?.let { level ->
            _uiState.value = when (level.subCommand) {
                CivCommands.LEVEL_AF -> _uiState.value.copy(afLevel = level.raw)
                CivCommands.LEVEL_RF -> _uiState.value.copy(rfLevel = level.raw)
                CivCommands.LEVEL_SQL -> _uiState.value.copy(sqlLevel = level.raw)
                CivCommands.LEVEL_RF_POWER -> {
                    pendingRfPowerDeferred?.complete(level.raw)
                    _uiState.value.copy(rfPowerLevel = level.raw)
                }
                else -> _uiState.value
            }
            return
        }
        CivReplies.squelchOpen(frame)?.let { open ->
            pendingSquelchDeferred?.complete(open)
            return
        }
        CivReplies.meter(frame)?.let { m ->
            val id = meterIdFromSub(m.subCommand) ?: return
            if (id == MeterId.S_METER) {
                pendingSMeterDeferred?.complete(m.raw)
            } else if (id == MeterId.SWR) {
                pendingSwrDeferred?.complete(m.raw)
            }
            val reading = MeterCalibration.reading(id, m.raw)
            val updated = _uiState.value.meters.toMutableMap()
            updated[id] = reading
            _uiState.value = _uiState.value.copy(meters = updated)
            if (txController.isTransmitting && id != MeterId.S_METER) {
                emitLog("[TX仪表] ${id.name} raw=${m.raw}")
            }
            return
        }
        CivReplies.function(frame)?.let { (sub, value) ->
            val on = value != 0
            _uiState.value = when (sub) {
                CivCommands.FUNC_PREAMP -> _uiState.value.copy(preamp = on)
                CivCommands.FUNC_NB -> _uiState.value.copy(nb = on)
                CivCommands.FUNC_NR -> _uiState.value.copy(nr = on)
                CivCommands.FUNC_ANF -> _uiState.value.copy(anf = on)
                CivCommands.FUNC_COMP -> _uiState.value.copy(comp = on)
                CivCommands.FUNC_TONE -> if (on) _uiState.value.copy(toneMode = ToneMode.TONE)
                else if (_uiState.value.toneMode == ToneMode.TONE) _uiState.value.copy(toneMode = ToneMode.OFF)
                else _uiState.value
                CivCommands.FUNC_TSQL -> if (on) _uiState.value.copy(toneMode = ToneMode.TSQL)
                else if (_uiState.value.toneMode == ToneMode.TSQL) _uiState.value.copy(toneMode = ToneMode.OFF)
                else _uiState.value
                CivCommands.FUNC_DTCS -> if (on) _uiState.value.copy(toneMode = ToneMode.DTCS)
                else if (_uiState.value.toneMode == ToneMode.DTCS) _uiState.value.copy(toneMode = ToneMode.OFF)
                else _uiState.value
                else -> _uiState.value
            }
            return
        }
        CivReplies.attenuator(frame)?.let { db ->
            _uiState.value = _uiState.value.copy(attenuatorDb = db)
            return
        }
        CivReplies.duplex(frame)?.let { dup ->
            _uiState.value = _uiState.value.copy(duplexMode = dup)
            return
        }
        CivReplies.offsetFrequency(frame)?.let { offset ->
            _uiState.value = _uiState.value.copy(offsetHz = offset)
            return
        }
        CivReplies.toneFrequency(frame)?.let { tenths ->
            _uiState.value = _uiState.value.copy(toneTenthsHz = tenths)
            return
        }
        CivReplies.tsqlFrequency(frame)?.let { tenths ->
            _uiState.value = _uiState.value.copy(toneTenthsHz = tenths)
            return
        }
        CivReplies.dtcsCode(frame)?.let { (code, pol) ->
            _uiState.value = _uiState.value.copy(dtcsCode = code, dtcsPolarity = pol)
            return
        }
        if (frame.command == 0xFA) {
            emitLog("[CI-V NG] 电台拒绝指令 (FA) from=0x%02X".format(frame.from))
            return
        }
        if (frame.command == 0x1A && frame.subCommand == 0x00) {
            val hexPreview = frame.data.take(24).joinToString(" ") { "%02X".format(it) }
            val parsed = CivReplies.memoryChannel(frame)
            if (parsed == null) {
                emitLog("[只读信道RX] 1A 00 解析失败 len=${frame.data.size} data=$hexPreview")
                return
            }
            if (!parsed.isEmpty) {
                emitLog("[只读信道RX] grp=${parsed.group} ch=${parsed.channel} name=${parsed.name} len=${frame.data.size}")
                val updatedList = (_uiState.value.memoryChannels.filterNot {
                    it.group == parsed.group && it.channel == parsed.channel
                } + parsed).sortedWith(compareBy({ it.group }, { it.channel }))
                var nextState = _uiState.value.copy(memoryChannels = updatedList)
                if (parsed.group == nextState.memoryGroup && parsed.channel == nextState.memoryChannel) {
                    nextState = nextState.copy(
                        memoryChannelName = parsed.name,
                        frequencyHz = parsed.rxFrequencyHz ?: nextState.frequencyHz,
                        mode = parsed.mode ?: nextState.mode,
                        filter = parsed.filter ?: nextState.filter,
                        duplexMode = parsed.duplex,
                        toneMode = parsed.toneMode,
                        toneTenthsHz = parsed.toneTenthsHz ?: nextState.toneTenthsHz,
                        dtcsCode = parsed.dtcsCode ?: nextState.dtcsCode,
                        dtcsPolarity = parsed.dtcsPolarity ?: nextState.dtcsPolarity
                    )
                }
                _uiState.value = nextState
            }
            return
        }
    }

    private fun meterIdFromSub(sub: Int): MeterId? = when (sub) {
        CivCommands.METER_S_METER -> MeterId.S_METER
        CivCommands.METER_POWER -> MeterId.POWER
        CivCommands.METER_SWR -> MeterId.SWR
        CivCommands.METER_ALC -> MeterId.ALC
        CivCommands.METER_COMP -> MeterId.COMP
        CivCommands.METER_VD -> MeterId.VD
        CivCommands.METER_ID -> MeterId.ID
        else -> null
    }

    private fun syncTxStateToUi() {
        val state = txController.state
        val remSec = if (state is TxState.Transmitting) {
            ((safetyConfig.totMs - (clock() - state.startedAtMs)).coerceAtLeast(0L) / 1000L).toInt()
        } else {
            0
        }
        if (audioEngine != null) {
            audioTxStateChannel.trySend(txController.shouldMuteSpeaker to txController.isTransmitting)
        }
        _uiState.value = _uiState.value.copy(
            txState = state,
            offUnconfirmedAlarm = txController.offUnconfirmedAlarm,
            totRemainingSec = remSec
        )
    }

    private fun emitLog(msg: String) {
        _logs.tryEmit(msg)
    }

    private fun formatLog(log: TransportLog): String {
        val level = when (log.level) {
            TransportLog.Level.INFO -> "I"
            TransportLog.Level.WARN -> "W"
            TransportLog.Level.ERROR -> "E"
        }
        return "[$level] ${log.message}"
    }

    companion object {
        private const val TX_TICKER_INTERVAL_MS = 200L
        private const val POLL_TICK_MS = 120L
        private const val SLOW_POLL_INTERVAL_MS = 1_000L
        private const val BEFORE_DISCONNECT_TIMEOUT_MS = 800L
        const val AUDIO_STATS_THROTTLE_MS = 350L

        fun shouldEmitAudioStats(
            prev: AudioStats,
            next: AudioStats,
            nowMs: Long,
            lastEmitMs: Long
        ): Boolean {
            val stateChanged = (next.rxFrames == 0L && prev.rxFrames != 0L) ||
                (next.txFrames == 0L && prev.txFrames != 0L) ||
                (next.rxFrames > 0L && prev.rxFrames == 0L) ||
                (next.txFrames > 0L && prev.txFrames == 0L) ||
                ((next.rxPeak >= HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD) !=
                    (prev.rxPeak >= HalfDuplexAudioEngine.RX_SIGNAL_PEAK_THRESHOLD))
            return stateChanged || (nowMs - lastEmitMs >= AUDIO_STATS_THROTTLE_MS)
        }
        val SCOPE_SPANS_HZ = longArrayOf(
            2_500L, 5_000L, 10_000L, 25_000L, 50_000L, 100_000L, 250_000L, 500_000L
        )
        val CYCLE_MODES = listOf(
            Mode.LSB, Mode.USB, Mode.FM, Mode.AM, Mode.CW, Mode.RTTY, Mode.DV
        )
        val TUNING_STEPS_HZ = longArrayOf(10L, 100L, 1_000L, 5_000L, 12_500L, 25_000L)
    }
}
