package com.ic705.app

import com.ic705.audio.AudioConfig
import com.ic705.audio.AudioStats
import com.ic705.audio.ClassicTailTone
import com.ic705.audio.HalfDuplexAudioEngine
import com.ic705.audio.QsoWavRecorder
import com.ic705.audio.ReplayState
import com.ic705.audio.TxAudioSourceKind
import com.ic705.audio.TxPcmProcessor
import com.ic705.audio.TxTailAudioCache
import com.ic705.audio.TxTailMode
import com.ic705.audio.TxTailTiming
import java.io.File
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.HardwarePttDispatcher
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.hardware.PttDispatchOutcome
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.civ.AgcMode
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
import com.ic705.protocol.favorites.ChannelGroup
import com.ic705.protocol.favorites.ChannelLibrary
import com.ic705.protocol.favorites.ChannelLibraryJson
import com.ic705.protocol.favorites.ChannelScanScope
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.favorites.RepeaterDuplexMath
import com.ic705.protocol.mdc1200.Mdc1200Decoder
import com.ic705.protocol.mdc1200.Mdc1200Encoder
import com.ic705.protocol.mdc1200.Mdc1200Packet
import com.ic705.protocol.mdc1200.MdcProtocol
import com.ic705.protocol.mdc1200.MdcTimingParams
import com.ic705.protocol.mdc1200.SignalingStandard
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.meter.MeterPoller
import com.ic705.protocol.meter.MeterReading
import com.ic705.protocol.civ.CivScanCommands
import com.ic705.protocol.civ.DeltaFSpan
import com.ic705.protocol.scanner.ChannelScannerEngine
import com.ic705.protocol.scanner.DeltaFHit
import com.ic705.protocol.scanner.DeltaFScanConfig
import com.ic705.protocol.scanner.DeltaFScanEngine
import com.ic705.protocol.scanner.DeltaFScanRadioPort
import com.ic705.protocol.scanner.DeltaFScanState
import com.ic705.protocol.scanner.DeltaFScanStatus
import com.ic705.protocol.scanner.DeltaFStopReason
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.scanner.ScannerRadioPort
import com.ic705.protocol.scanner.ScannerState
import com.ic705.protocol.scanner.ScannerStatus
import com.ic705.protocol.scanner.ScannerStopReason
import com.ic705.protocol.scope.ScopeAssembler
import com.ic705.protocol.scope.ScopeFixedEdgePlanner
import com.ic705.protocol.scope.ScopeFixedEdgeWindow
import com.ic705.protocol.scope.ScopeMode
import com.ic705.protocol.scope.ScopeSweep
import com.ic705.protocol.scope.SpectrumPeakDetector
import com.ic705.protocol.scope.SpectrumSentinelEngine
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
import com.ic705.protocol.transport.ConnectionStateMachine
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

/**
 * 编辑窗「从当前电台读取」返回的完整快照（MEMO 走 1A 00 + 实时补查，VFO 串行查全 0x03/0x26/0x0F/0x0C/0x16/0x1B）。
 */
data class RadioChannelSnapshot(
    val frequencyHz: Long,
    val mode: Mode,
    val filter: FilterSlot,
    val dataMode: Boolean,
    val duplex: DuplexMode,
    val offsetHz: Long,
    val toneMode: ToneMode,
    val toneTenthsHz: Int,
    val dtcsCode: Int,
    val dtcsPolarity: DtcsPolarity,
    val name: String = "",
    val fromMemoryMode: Boolean = false,
    val liveRepliesReceived: Int = 0,
    val txFrequencyHz: Long? = null
)

data class SpectrumPeakSummary(
    val frequencyHz: Long,
    val amplitude: Int,
    val rawAmplitude: Int
)

enum class PeakWindowStrategy(val id: String, val label: String) {
    PLAN_B_SCROLL_F("plan_b_scroll_f", "方案B · SCROLL-F"),
    PLAN_A_FIX_EDGE_4("plan_a_fix_edge_4", "方案A · FIX Edge4(±500k)");

    companion object {
        fun fromId(raw: String?): PeakWindowStrategy =
            entries.firstOrNull { it.id == raw } ?: PLAN_B_SCROLL_F
    }
}

enum class AppChannelToggleResult {
    ENTERED,
    EXITED,
    EMPTY_LIBRARY,
    NOT_CONNECTED
}

data class RadioUiState(
    val linkState: LinkState = LinkState.DISCONNECTED,
    val transportKind: TransportKind? = null,
    val linkRttMs: Int? = null,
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
    val agcMode: AgcMode = AgcMode.MID,
    val vox: Boolean = false,
    val monitor: Boolean = false,
    val dialLock: Boolean = false,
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
    val showMeters: Boolean = true,
    val txMeterCount: Int = 2,
    val txMeterIds: List<MeterId> = listOf(MeterId.POWER, MeterId.SWR),
    val showScope: Boolean = true,
    val showFunctionsAndLevels: Boolean = true,
    val showTouchPtt: Boolean = true,
    val showQuickScan: Boolean = true,
    val showQuickPeak: Boolean = true,
    val showQuickReplay: Boolean = true,
    val showQuickVoiceSlots: Boolean = true,
    val mainModuleOrder: List<MainPanelModule> = MainPanelModule.DEFAULT_ORDER,
    val controlLevelCount: Int = 4,
    val controlLevelItems: List<ControlLevelItem> = ControlLevelItem.entries,
    val showMainStatusBar: Boolean = false,
    val showExpPerfMonitor: Boolean = false,
    val stickyFreqBar: Boolean = false,
    val controlsVisibility: ControlsItemVisibility = ControlsItemVisibility(),
    val lowPerformanceMode: Boolean = false,
    val scopeFps: Int = 20,
    val lastTransportKind: TransportKind = TransportKind.WIFI_UDP,
    val touchPttToggleMode: Boolean = false,
    val micPrewarmEnabled: Boolean = true,
    val txAudioSourceMode: TxAudioSourceKind = TxAudioSourceKind.MIC,
    val txBridgeGainDb: Int = 0,
    val localAudioFileUri: String? = null,
    val localAudioFileName: String? = null,
    val localAudioLoopEnabled: Boolean = false,
    val txAudioSlots: List<TxAudioSlotConfig> = (1..AppSettingsStore.TX_AUDIO_SLOT_COUNT).map { TxAudioSlotConfig(it) },
    val selectedTxAudioSlot: Int = 1,
    val activeVoiceTxSlot: Int? = null,
    val activeVoiceTxSessionId: Long = 0L,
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
    val channelLibrary: ChannelLibrary = ChannelLibrary(),
    val activeAppChannelId: String? = null,
    val activeAppGroupId: String? = null,
    val appChannelPrimaryDisplay: AppChannelPrimaryDisplay = AppChannelPrimaryDisplay.CHANNEL_NAME,
    val scanScope: ChannelScanScope = ChannelScanScope.CURRENT_GROUP,
    val favorites: List<FavoriteChannel> = emptyList(),
    val scannerState: ScannerState = ScannerState(),
    val scanSpeedPreset: ScanSpeedPreset = ScanSpeedPreset.TURBO,
    val replayState: ReplayState = ReplayState.IDLE,
    val replayElapsedMs: Long = 0L,
    val replayTotalMs: Long = 0L,
    val ringBufferAvailableSec: Int = 0,
    val isQsoRecording: Boolean = false,
    val qsoRecordingFileName: String? = null,
    val qsoRecordingDurationMs: Long = 0L,
    val qsoRecordings: List<QsoRecordingItem> = emptyList(),
    val qsoTotalSizeBytes: Long = 0L,
    val qsoStorageWarning: String? = null,
    val swrSweepState: SwrSweepState = SwrSweepState(),
    val spectrumPeaks: List<SpectrumPeakSummary> = emptyList(),
    val peakThresholdDelta: Int = SpectrumPeakDetector.DEFAULT_THRESHOLD_DELTA,
    val peakWindowStrategy: PeakWindowStrategy = PeakWindowStrategy.PLAN_B_SCROLL_F,
    val currentNoiseFloor: Int = 0,
    val sentinelEnabled: Boolean = false,
    val sentinelAutoJumpEnabled: Boolean = false,
    val sentinelSquelchHolding: Boolean = false,
    val sentinelAutoRecordEnabled: Boolean = false,
    val peakLockStrongest: Boolean = false,
    val lockedPeakFrequencyHz: Long? = null,
    val peakDwellSeconds: Int = AppSettingsStore.DEFAULT_PEAK_DWELL_SECONDS,
    val peakDwellRemainingSec: Int = 0,
    val peakDwellPausedBySquelch: Boolean = false,
    val sentinelStatusText: String = "未开启",
    val ignoredPeakCount: Int = 0,
    val ignoredPeakMaxRemainingSec: Int = 0,
    val deltaFScanState: DeltaFScanState = DeltaFScanState(),
    val txTailPrefs: TxTailPrefs = TxTailPrefs(),
    val txTailPlaying: Boolean = false,
    val lastMdc1200Packet: Mdc1200Packet? = null,
    val recentMdc1200Packets: List<Mdc1200Packet> = emptyList(),
    val autoReconnectEnabled: Boolean = true,
    val reconnectAttempt: Int = 0,
    val reconnectNextDelaySec: Int = 0,
    val reconnectStatusText: String? = null
) {
    /** 当前是否处于 App 内置信道模式（底层电台运行在 VFO，与机内只读 MEMO 互斥）。 */
    val isAppChannelMode: Boolean
        get() = !memoryMode && activeAppChannelId != null

    val activeAppChannel: FavoriteChannel?
        get() = if (isAppChannelMode) {
            activeAppChannelId?.let { channelLibrary.findChannel(it) }
                ?: activeAppChannelId?.let { id -> favorites.firstOrNull { it.id == id } }
        } else {
            null
        }

    val activeAppGroup: ChannelGroup?
        get() {
            val gid = activeAppChannel?.groupId ?: activeAppGroupId ?: return null
            return channelLibrary.findGroup(gid)
        }
}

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
    hardwareKeyPolicy: HardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1,
    private val supportsBluetoothVoice: Boolean = false,
    private val supportsBluetoothLocalFileTx: Boolean = false,
    private val txMeterMinCount: Int = 2,
    private val txMeterMaxCount: Int = 3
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
    var onShowExpPerfMonitorChanged: ((Boolean) -> Unit)? = null
    var onStickyFreqBarChanged: ((Boolean) -> Unit)? = null
    var onControlsVisibilityChanged: ((ControlsItemVisibility) -> Unit)? = null
    var onLowPerformanceModeChanged: ((Boolean) -> Unit)? = null
    var onMainModuleOrderChanged: ((List<MainPanelModule>) -> Unit)? = null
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
    var onChannelLibraryChanged: ((ChannelLibrary) -> Unit)? = null
    var onScanSpeedChanged: ((ScanSpeedPreset) -> Unit)? = null
    var onScanScopeChanged: ((ChannelScanScope) -> Unit)? = null
    var onPeakThresholdDeltaChanged: ((Int) -> Unit)? = null
    var onPeakWindowStrategyChanged: ((PeakWindowStrategy) -> Unit)? = null
    var onSentinelAutoJumpChanged: ((Boolean) -> Unit)? = null
    var onSentinelAutoRecordChanged: ((Boolean) -> Unit)? = null
    var onPeakDwellSecondsChanged: ((Int) -> Unit)? = null
    var onAppChannelPrimaryDisplayChanged: ((AppChannelPrimaryDisplay) -> Unit)? = null
    var onTxTailPrefsChanged: ((TxTailPrefs) -> Unit)? = null
    var onAutoReconnectChanged: ((Boolean) -> Unit)? = null
    var transportFactory: ((TransportConfig) -> RadioTransport?)? = null
    private val connectionSm = ConnectionStateMachine()
    private var lastConnectedConfig: TransportConfig? = null
    @Volatile
    private var userRequestedDisconnect: Boolean = false
    @Volatile
    private var wasReadyInSession: Boolean = false
    @Volatile
    private var lastLinkActivityAtMs: Long = 0L
    private var reconnectJob: Job? = null
    val txTailAudioCache = TxTailAudioCache(
        mdcEncoderWithDuration = { unitId, isPost, amp, durationMs ->
            Mdc1200Encoder.encodePttIdFrames(unitId, isPost, amp, durationMs)
        }
    )
    private val mdc1200Decoder = Mdc1200Decoder(clock = clock, protocol = MdcProtocol.MDC1200)
    private val mdc600Decoder = Mdc1200Decoder(clock = clock, protocol = MdcProtocol.MDC600)
    private val txTailLock = Any()
    @Volatile
    private var txTailPlaying: Boolean = false
    private var txTailTimeoutJob: Job? = null
    var onStartBluetoothLocalFileTx: ((
        uriString: String,
        gainDb: Int,
        onPreparedToTransmit: suspend () -> Boolean,
        onCompleted: (errorMessage: String?) -> Unit
    ) -> Unit)? = null
    var onStopBluetoothLocalFileTx: (() -> Unit)? = null
    var qsoRecordingsDir: File? = null

    private val _openFavoritesEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val openFavoritesEvents: SharedFlow<Unit> = _openFavoritesEvents.asSharedFlow()

    @Volatile
    private var pendingSquelchDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingToneSquelchDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingScanAckDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingSMeterDeferred: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingFreqDeferred: CompletableDeferred<Long>? = null

    @Volatile
    private var pendingVfoModeDeferred: CompletableDeferred<VfoModeState>? = null

    @Volatile
    private var pendingDuplexDeferred: CompletableDeferred<DuplexMode>? = null

    @Volatile
    private var pendingOffsetDeferred: CompletableDeferred<Long>? = null

    @Volatile
    private var pendingToneFuncSub: Int? = null

    @Volatile
    private var pendingToneFuncDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingToneFreqDeferred: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingTsqlFreqDeferred: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingDtcsDeferred: CompletableDeferred<Pair<Int, DtcsPolarity>>? = null

    @Volatile
    private var pendingMemoryChannelDeferred: CompletableDeferred<MemoryChannelInfo>? = null

    @Volatile
    private var pendingTxFreqDeferred: CompletableDeferred<Long>? = null

    @Volatile
    private var activeDiagCmd: Int? = null

    @Volatile
    private var activeDiagSub: Int? = null

    @Volatile
    private var activeDiagRawHex: String? = null

    @Volatile
    private var activeDiagAckNg: String? = null

    @Volatile
    private var activeDiagNgDeferred: CompletableDeferred<Unit>? = null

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

    private val peakDetector = SpectrumPeakDetector()
    private val sentinelEngine = SpectrumSentinelEngine(detector = peakDetector)
    private var sentinelAutoRecordingActive = false
    private val sentinelJumpInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastManualPeakOpMs: Long = 0L
    private var manualOverrideUntilMs: Long = 0L
    private var peakDwellActive: Boolean = false
    private var peakDwellRemainingMs: Long = 0L
    private var peakDwellLastTickMs: Long = 0L
    private var peakDwellTargetHz: Long? = null
    private var lastScopeSweep: ScopeSweep? = null
    private var lastPeakProcessMs: Long = 0L
    private var lastSentinelJumpDispatchedMs: Long = 0L
    private var cachedScopeModeBeforeAutoScrollF: ScopeMode? = null
    private var lastScopeOutOfRange: Boolean = false
    private var lastScopeModeCommandMs: Long = 0L
    private var lastScopeSpanCommandMs: Long = 0L
    private var activePlanAEdge4Window: ScopeFixedEdgeWindow? = null
    private var lastPlanAEdge4UpdateMs: Long = 0L
    private var peakWindowSessionActive: Boolean = false

    private val deltaFPort = object : DeltaFScanRadioPort {
        override suspend fun isMemoryMode(): Boolean = _uiState.value.memoryMode

        override suspend fun isSplitEnabled(): Boolean = _uiState.value.split

        override suspend fun readNoiseSquelchOpen(timeoutMs: Long): Boolean? =
            scannerPort.readSquelchOpen(timeoutMs)

        override suspend fun readToneSquelchOpen(timeoutMs: Long): Boolean? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            pendingToneSquelchDeferred?.cancel()
            val deferred = CompletableDeferred<Boolean>()
            pendingToneSquelchDeferred = deferred
            return try {
                if (!active.send(CivScanCommands.readToneSquelchStatus(to = targetCivAddress))) {
                    null
                } else {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                }
            } finally {
                if (pendingToneSquelchDeferred === deferred) pendingToneSquelchDeferred = null
            }
        }

        override suspend fun setDeltaFSpan(span: DeltaFSpan): Boolean =
            sendScanCommandAwaitAck(CivScanCommands.setDeltaFSpan(span, to = targetCivAddress))

        override suspend fun setScanResume(on: Boolean): Boolean =
            sendScanCommandAwaitAck(CivScanCommands.setScanResume(on, to = targetCivAddress))

        override suspend fun startDeltaFScan(fine: Boolean): Boolean =
            sendScanCommandAwaitAck(CivScanCommands.startDeltaFScan(fine, to = targetCivAddress))

        override suspend fun cancelDeltaFScan(): Boolean {
            val active = transport ?: return false
            if (active.state.value != LinkState.READY) return false
            return active.send(CivScanCommands.cancelScan(to = targetCivAddress))
        }

        override suspend fun readCurrentFrequencyHz(timeoutMs: Long): Long? {
            val active = transport ?: return null
            if (active.state.value != LinkState.READY) return null
            pendingFreqDeferred?.cancel()
            val deferred = CompletableDeferred<Long>()
            pendingFreqDeferred = deferred
            return try {
                if (!active.send(CivCommands.readFrequency(to = targetCivAddress))) {
                    null
                } else {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                }
            } finally {
                if (pendingFreqDeferred === deferred) pendingFreqDeferred = null
            }
        }
    }

    private val deltaFScanEngine = DeltaFScanEngine(
        port = deltaFPort,
        scope = scope,
        clock = clock
    )

    private suspend fun sendScanCommandAwaitAck(frame: CivFrame, timeoutMs: Long = 350L): Boolean {
        val active = transport ?: return false
        if (active.state.value != LinkState.READY) return false
        pendingScanAckDeferred?.cancel()
        val deferred = CompletableDeferred<Boolean>()
        pendingScanAckDeferred = deferred
        return try {
            if (!active.send(frame)) {
                false
            } else {
                withTimeoutOrNull(timeoutMs) { deferred.await() } == true
            }
        } finally {
            if (pendingScanAckDeferred === deferred) pendingScanAckDeferred = null
        }
    }

    private val audioTxStateChannel = Channel<Pair<Boolean, Boolean>>(Channel.CONFLATED)

    private var transport: RadioTransport? = null

    private var connectJob: Job? = null
    private var disconnectJob: Job? = null
    private var collectJob: Job? = null
    private var pollJob: Job? = null
    private var txTickerJob: Job? = null
    private var memoryScanJob: Job? = null
    private var appChannelTuneJob: Job? = null
    private var lastActivatedAppChannelId: String? = null
    private var repeaterApplyJob: Job? = null
    private var holdRepeatJob: Job? = null

    @Volatile
    private var suppressNextUserStopRepeaterApply: Boolean = false

    @Volatile
    private var preferredCivAddress: Int? = null

    @Volatile
    private var scopeSubscribedToRadio: Boolean = false

    @Volatile
    private var uiForeground: Boolean = true

    private val voiceTxLock = Any()

    @Volatile
    private var savedVoiceTxRestoreMode: TxAudioSourceKind? = null

    @Volatile
    private var voiceTxSessionSeq: Long = 0L

    @Volatile
    private var activeVoiceTxSessionId: Long = 0L

    @Volatile
    private var voiceTxStarting: Boolean = false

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
        sentinelEngine.recorderEnabled = _uiState.value.sentinelAutoRecordEnabled
        scannerEngine.setLinkConnected(false)
        swrSweepEngine.setLinkConnected(false)
        deltaFScanEngine.setLinkConnected(false)
        scope.launch {
            var lastStatus: DeltaFScanStatus? = null
            deltaFScanEngine.state.collect { st ->
                _uiState.value = _uiState.value.copy(deltaFScanState = st)
                if (lastStatus != st.status) {
                    if (st.status == DeltaFScanStatus.IDLE && lastStatus != null && st.stopReason != null) {
                        emitLog("[∂F快扫] ${st.stopReason!!.message}")
                    }
                    lastStatus = st.status
                    syncScopeSubscriptionIfNeeded()
                }
            }
        }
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
                // 防御性过滤：引擎已被急停/切换至 IDLE 时，丢弃通道里可能残留的旧 SCANNING/HOLDING 快照
                if (st.status != ScannerStatus.IDLE && scannerEngine.state.value.status == ScannerStatus.IDLE) {
                    return@collect
                }
                _uiState.value = _uiState.value.copy(scannerState = st)
                // 进入 SCANNING 时自动暂停 27 11 01 频谱推流；回到 HOLDING / IDLE 时自动恢复
                if (lastStatus != st.status &&
                    (lastStatus == ScannerStatus.SCANNING || st.status == ScannerStatus.SCANNING)
                ) {
                    syncScopeSubscriptionIfNeeded()
                }
                if (st.status == ScannerStatus.HOLDING && st.currentChannel?.id != lastHoldId) {
                    val holdCh = st.currentChannel
                    lastHoldId = holdCh?.id
                    if (holdCh != null) {
                        lastActivatedAppChannelId = holdCh.id
                        _uiState.value = _uiState.value.copy(
                            memoryMode = false,
                            activeAppChannelId = holdCh.id,
                            activeAppGroupId = holdCh.groupId
                        )
                        launchRepeaterApply(holdCh)
                    }
                    emitLog("[扫频] 驻留：${holdCh?.name ?: ""} (${holdCh?.frequencyHz ?: 0} Hz)")
                } else if (st.status != ScannerStatus.HOLDING) {
                    if (lastHoldId != null && st.stopReason != ScannerStopReason.USER_STOP) {
                        repeaterApplyJob?.cancel()
                        repeaterApplyJob = null
                    }
                    lastHoldId = null
                }
                if (lastStatus != null && lastStatus != ScannerStatus.IDLE && st.status == ScannerStatus.IDLE) {
                    val skipApply = suppressNextUserStopRepeaterApply
                    suppressNextUserStopRepeaterApply = false
                    if (st.stopReason == ScannerStopReason.USER_STOP && st.currentChannel != null && !skipApply) {
                        val stopCh = st.currentChannel!!
                        _uiState.value = _uiState.value.copy(
                            memoryMode = false,
                            activeAppChannelId = stopCh.id,
                            activeAppGroupId = stopCh.groupId
                        )
                        launchRepeaterApply(stopCh)
                    }
                    val reasonLabel = when (st.stopReason) {
                        ScannerStopReason.PTT_PRESSED -> "PTT发射急停"
                        ScannerStopReason.MANUAL_FREQ_CHANGE -> "手动改频终止"
                        ScannerStopReason.LINK_LOST -> "链路断开终止"
                        ScannerStopReason.USER_STOP -> "用户停止"
                        ScannerStopReason.NO_SCAN_CHANNELS -> "无已勾选扫描频点"
                        ScannerStopReason.TUNE_FAILED -> "调谐失败"
                        null -> "已停止"
                    }
                    val detailSuffix = st.stopDetail?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""
                    emitLog("[扫频] $reasonLabel$detailSuffix")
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
                audioEngine.replayProgress.collect { prog ->
                    val prev = _uiState.value
                    if (prev.replayElapsedMs != prog.elapsedMs || prev.replayTotalMs != prog.totalMs) {
                        _uiState.value = prev.copy(
                            replayElapsedMs = prog.elapsedMs,
                            replayTotalMs = prog.totalMs
                        )
                    }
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
            audioEngine.setPreIdFramesProvider { providePreIdFrames() }
            audioEngine.setOnRxPcmFrame { pcm -> handleRxPcmForMdc1200(pcm) }
            audioEngine.setOnCustomTxSourceTerminated { reason ->
                scope.launch { onVoiceTxSourceTerminated(reason) }
            }
        }
    }

    private val targetCivAddress: Int
        get() = preferredCivAddress ?: transport?.radioCivAddress ?: CivFrame.ADDRESS_IC705

    fun connect(newTransport: RadioTransport, config: TransportConfig) {
        connectInternal(newTransport, config, fromReconnect = false)
    }

    private fun connectInternal(
        newTransport: RadioTransport,
        config: TransportConfig,
        fromReconnect: Boolean
    ) {
        if (!fromReconnect) {
            cancelReconnectInternal(clearUserFlag = true)
            wasReadyInSession = false
            lastConnectedConfig = config
            if (connectionSm.state == LinkState.DISCONNECTED) {
                connectionSm.onConnectRequested()
            } else if (connectionSm.state == LinkState.RECONNECTING || connectionSm.state == LinkState.FAILED) {
                connectionSm.onRetry()
            }
        }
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
            withTimeoutOrNull(OLD_DISCONNECT_TIMEOUT_MS) {
                oldTransport?.disconnect()
            }
            collectJob?.cancel()
            collectJob = null
            hardwarePtt.resetPressedState()
            scopeAssembler.reset()
            meterPoller.reset()
            txController.onLinkLost()
            abortTailPlayback()
            forceClearVoiceTxSlot()
            deltaFScanEngine.setLinkConnected(false)
            if (!newTransport.capabilities.scope) {
                stopSentinelInternal("切至蓝牙 SPP 自动停用自动寻峰")
            }

            when (newTransport) {
                is WifiUdpTransport -> newTransport.pttResultListener = txController
                is BluetoothSppTransport -> newTransport.pttResultListener = txController
            }
            transport = newTransport
            _uiState.value = _uiState.value.copy(
                linkState = if (fromReconnect) LinkState.RECONNECTING else LinkState.DISCOVERING,
                transportKind = newTransport.kind,
                linkRttMs = null,
                lastTransportKind = newTransport.kind,
                capabilities = newTransport.capabilities,
                radioCivAddress = preferredCivAddress ?: newTransport.radioCivAddress,
                meters = emptyMap(),
                audioStats = AudioStats(),
                audioError = null,
                rxMuted = false,
                reconnectStatusText = if (fromReconnect) _uiState.value.reconnectStatusText else null
            )
            startTxTicker()
            emitLog(if (fromReconnect) "正在重连：$config" else "开始连接：$config")

            collectJob = scope.launch {
                launch {
                    var thisTransportWasReady = false
                    newTransport.state.collectLatest { state ->
                        if (transport !== newTransport) return@collectLatest
                        val shouldKeepReconnectState = state == LinkState.RECONNECTING &&
                            reconnectJob?.isActive == true
                        _uiState.value = _uiState.value.copy(
                            linkState = state,
                            linkRttMs = if (state == LinkState.READY && newTransport.kind == TransportKind.WIFI_UDP) {
                                _uiState.value.linkRttMs
                            } else {
                                null
                            },
                            radioCivAddress = preferredCivAddress ?: newTransport.radioCivAddress,
                            reconnectStatusText = if (shouldKeepReconnectState) {
                                _uiState.value.reconnectStatusText
                            } else if (state == LinkState.READY || state == LinkState.DISCONNECTED || state == LinkState.FAILED) {
                                null
                            } else {
                                _uiState.value.reconnectStatusText
                            },
                            reconnectAttempt = if (state == LinkState.READY || state == LinkState.DISCONNECTED || state == LinkState.FAILED) 0 else _uiState.value.reconnectAttempt,
                            reconnectNextDelaySec = if (state == LinkState.READY || state == LinkState.DISCONNECTED || state == LinkState.FAILED) 0 else _uiState.value.reconnectNextDelaySec
                        )
                        if (state == LinkState.READY) {
                            thisTransportWasReady = true
                            wasReadyInSession = true
                            lastLinkActivityAtMs = clock()
                            lastConnectedConfig = config
                            if (connectionSm.state != LinkState.READY) {
                                if (connectionSm.state == LinkState.DISCONNECTED) {
                                    connectionSm.onConnectRequested()
                                }
                                if (connectionSm.state == LinkState.DISCOVERING) {
                                    connectionSm.onPeerFound()
                                }
                                if (connectionSm.state == LinkState.AUTHENTICATING ||
                                    connectionSm.state == LinkState.RECONNECTING
                                ) {
                                    if (connectionSm.state == LinkState.RECONNECTING) {
                                        connectionSm.onRetry()
                                        connectionSm.onPeerFound()
                                    }
                                    connectionSm.onReady()
                                }
                            }
                            scannerEngine.setLinkConnected(true)
                            swrSweepEngine.setLinkConnected(true)
                            deltaFScanEngine.setLinkConnected(true)
                            if (newTransport.capabilities.audio && newTransport is AudioTransport) {
                                audioEngine?.start(newTransport)
                            } else {
                                audioEngine?.stop()
                            }
                            startRadioPolling(newTransport.capabilities)
                        } else {
                            scannerEngine.onConnectionLost()
                            swrSweepEngine.onConnectionLost()
                            deltaFScanEngine.setLinkConnected(false)
                            stopSentinelInternal("链路断开")
                            scopeSubscribedToRadio = false
                            txController.onLinkLost()
                            abortTailPlayback()
                            forceClearVoiceTxSlot()
                            stopRadioPolling()
                            audioEngine?.stop()

                            if (state == LinkState.FAILED) {
                                // 致命错误（密码错误、电台占线、无蓝牙权限/适配器）：严禁进入死循环重连
                                cancelReconnectInternal(clearUserFlag = false)
                                if (connectionSm.state != LinkState.FAILED) {
                                    connectionSm.onAttemptFailed("连接失败", fatal = true)
                                }
                            } else if ((state == LinkState.DISCONNECTED || state == LinkState.RECONNECTING) &&
                                (!fromReconnect || thisTransportWasReady) &&
                                shouldAutoReconnectOnDrop()
                            ) {
                                scheduleAutoReconnect(config)
                            }
                        }
                        syncTxStateToUi()
                    }
                }
                launch {
                    newTransport.heartbeats.collect { atMs ->
                        lastLinkActivityAtMs = maxOf(lastLinkActivityAtMs, clock(), atMs)
                        txController.onHeartbeat(atMs)
                    }
                }
                launch {
                    newTransport.linkRttMs.collect { rtt ->
                        if (transport !== newTransport) return@collect
                        val effective = if (
                            _uiState.value.linkState == LinkState.READY &&
                            newTransport.kind == TransportKind.WIFI_UDP
                        ) {
                            rtt
                        } else {
                            null
                        }
                        if (_uiState.value.linkRttMs != effective) {
                            _uiState.value = _uiState.value.copy(linkRttMs = effective)
                        }
                    }
                }
                launch {
                    newTransport.incoming.collect { frame ->
                        if (frame.from != CivFrame.ADDRESS_CONTROLLER) {
                            lastLinkActivityAtMs = clock()
                        }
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

    fun setAutoReconnectEnabled(enabled: Boolean, persist: Boolean = true) {
        val wasEnabled = _uiState.value.autoReconnectEnabled
        _uiState.value = _uiState.value.copy(autoReconnectEnabled = enabled)
        if (!enabled && (reconnectJob?.isActive == true || _uiState.value.linkState == LinkState.RECONNECTING)) {
            cancelReconnectInternal(clearUserFlag = false)
            _uiState.value = _uiState.value.copy(
                linkState = LinkState.DISCONNECTED,
                reconnectAttempt = 0,
                reconnectNextDelaySec = 0,
                reconnectStatusText = null
            )
            emitLog("已关闭自动重连，停止重连")
        }
        if (persist && wasEnabled != enabled) {
            onAutoReconnectChanged?.invoke(enabled)
        } else if (persist) {
            onAutoReconnectChanged?.invoke(enabled)
        }
    }

    private fun shouldAutoReconnectOnDrop(): Boolean =
        _uiState.value.autoReconnectEnabled &&
            !userRequestedDisconnect &&
            wasReadyInSession &&
            lastConnectedConfig != null &&
            transportFactory != null &&
            reconnectJob?.isActive != true

    private fun cancelReconnectInternal(clearUserFlag: Boolean) {
        reconnectJob?.cancel()
        reconnectJob = null
        if (clearUserFlag) {
            userRequestedDisconnect = false
        }
        connectionSm.onDisconnected()
    }

    private fun scheduleAutoReconnect(config: TransportConfig) {
        if (reconnectJob?.isActive == true) return
        if (connectionSm.state != LinkState.RECONNECTING) {
            if (connectionSm.state == LinkState.DISCONNECTED) {
                connectionSm.onConnectRequested()
            }
            connectionSm.onLinkLost()
        }
        reconnectJob = scope.launch {
            while (isActive && !userRequestedDisconnect && _uiState.value.autoReconnectEnabled) {
                connectionSm.onAttemptFailed("意外断链", fatal = false)
                val attempt = connectionSm.consecutiveFailures
                val delayMs = connectionSm.nextRetryDelayMs()
                var remainingSec = ((delayMs + 999L) / 1000L).toInt().coerceAtLeast(1)
                while (remainingSec > 0 && isActive && !userRequestedDisconnect && _uiState.value.autoReconnectEnabled) {
                    val statusText = "重连中（第 $attempt 次，${remainingSec}s 后重试）…"
                    _uiState.value = _uiState.value.copy(
                        linkState = LinkState.RECONNECTING,
                        reconnectAttempt = attempt,
                        reconnectNextDelaySec = remainingSec,
                        reconnectStatusText = statusText
                    )
                    delay(1_000L)
                    remainingSec--
                }
                if (!isActive || userRequestedDisconnect || !_uiState.value.autoReconnectEnabled) {
                    break
                }
                val factory = transportFactory ?: break
                // 每次重连前确保旧 transport 与音频引擎完全释放，杜绝双实例抢占端口或音频线程
                audioEngine?.stop()
                stopRadioPolling()
                val staleTransport = transport
                transport = null
                if (staleTransport != null) {
                    withTimeoutOrNull(1_500L) {
                        runCatching { staleTransport.disconnect() }
                    }
                }
                val nextTransport = factory(config) ?: break
                emitLog("意外断链，尝试第 $attempt 次自动重连…")
                connectionSm.onRetry()
                connectInternal(nextTransport, config, fromReconnect = true)
                val attemptTimeoutMs = when (config) {
                    is TransportConfig.Wifi -> RECONNECT_WIFI_CONNECT_TIMEOUT_MS
                    is TransportConfig.Bluetooth -> RECONNECT_BT_CONNECT_TIMEOUT_MS
                }
                val completed = withTimeoutOrNull(attemptTimeoutMs) {
                    connectJob?.join()
                    true
                } ?: false
                if (!completed) {
                    emitLog("第 $attempt 次重连超时（${attemptTimeoutMs / 1000}s），强制清理后继续退避重试")
                    connectJob?.cancel()
                    connectJob = null
                    collectJob?.cancel()
                    collectJob = null
                    audioEngine?.stop()
                    withTimeoutOrNull(1_500L) {
                        runCatching { nextTransport.disconnect() }
                    }
                    if (transport === nextTransport) transport = null
                    continue
                }
                if (!isActive || userRequestedDisconnect || !_uiState.value.autoReconnectEnabled) {
                    break
                }
                if (nextTransport.state.value == LinkState.READY) {
                    emitLog("自动重连成功（第 $attempt 次）")
                    break
                }
                if (nextTransport.state.value == LinkState.FAILED) {
                    emitLog("重连遇到致命错误，已停止自动重连")
                    break
                }
            }
            reconnectJob = null
            if (userRequestedDisconnect || !_uiState.value.autoReconnectEnabled) {
                _uiState.value = _uiState.value.copy(
                    linkState = LinkState.DISCONNECTED,
                    reconnectAttempt = 0,
                    reconnectNextDelaySec = 0,
                    reconnectStatusText = null
                )
            }
        }
    }

    fun disconnect() {
        userRequestedDisconnect = true
        wasReadyInSession = false
        cancelReconnectInternal(clearUserFlag = false)
        scannerEngine.onConnectionLost()
        swrSweepEngine.onConnectionLost()
        deltaFScanEngine.setLinkConnected(false)
        stopSentinelInternal("主动断开")
        connectJob?.cancel()
        connectJob = null
        scopeSubscribedToRadio = false
        stopHoldRepeatTicker()
        stopRadioPolling()
        txTickerJob?.cancel()
        txTickerJob = null
        hardwarePtt.resetPressedState()
        txController.onLinkLost()
        abortTailPlayback()
        forceClearVoiceTxSlot()
        mdc1200Decoder.reset()
        mdc600Decoder.reset()
        audioEngine?.stop()
        syncTxStateToUi()
        _uiState.value = _uiState.value.copy(
            linkState = LinkState.DISCONNECTED,
            linkRttMs = null,
            reconnectAttempt = 0,
            reconnectNextDelaySec = 0,
            reconnectStatusText = null
        )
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
        userRequestedDisconnect = true
        wasReadyInSession = false
        cancelReconnectInternal(clearUserFlag = false)
        scannerEngine.onConnectionLost()
        swrSweepEngine.onConnectionLost()
        deltaFScanEngine.setLinkConnected(false)
        stopSentinelInternal("阻塞断开")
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
        abortTailPlayback()
        forceClearVoiceTxSlot()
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

    fun setMainModuleOrder(order: List<MainPanelModule>, persist: Boolean = true) {
        val normalized = MainPanelModule.normalizeOrder(order.map { it.id })
        if (_uiState.value.mainModuleOrder == normalized) return
        _uiState.value = _uiState.value.copy(mainModuleOrder = normalized)
        if (persist) onMainModuleOrderChanged?.invoke(normalized)
    }

    fun moveMainModuleUp(module: MainPanelModule) {
        setMainModuleOrder(MainPanelModule.moveUp(_uiState.value.mainModuleOrder, module))
    }

    fun moveMainModuleDown(module: MainPanelModule) {
        setMainModuleOrder(MainPanelModule.moveDown(_uiState.value.mainModuleOrder, module))
    }

    fun resetMainModuleOrder() {
        setMainModuleOrder(MainPanelModule.DEFAULT_ORDER)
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
        showTouchPtt: Boolean = _uiState.value.showTouchPtt,
        showQuickScan: Boolean = _uiState.value.showQuickScan,
        showQuickPeak: Boolean = _uiState.value.showQuickPeak,
        showQuickReplay: Boolean = _uiState.value.showQuickReplay,
        showQuickVoiceSlots: Boolean = _uiState.value.showQuickVoiceSlots
    ) {
        val prev = _uiState.value
        val metersRestored = !prev.showMeters && showMeters
        _uiState.value = prev.copy(
            showMeters = showMeters,
            showScope = showScope,
            showFunctionsAndLevels = showFunctionsAndLevels,
            showTouchPtt = showTouchPtt,
            showQuickScan = showQuickScan,
            showQuickPeak = showQuickPeak,
            showQuickReplay = showQuickReplay,
            showQuickVoiceSlots = showQuickVoiceSlots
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

    fun setShowExpPerfMonitor(enabled: Boolean) {
        if (_uiState.value.showExpPerfMonitor == enabled) return
        _uiState.value = _uiState.value.copy(showExpPerfMonitor = enabled)
        onShowExpPerfMonitorChanged?.invoke(enabled)
    }

    fun setStickyFreqBar(enabled: Boolean) {
        if (_uiState.value.stickyFreqBar == enabled) return
        _uiState.value = _uiState.value.copy(stickyFreqBar = enabled)
        onStickyFreqBarChanged?.invoke(enabled)
    }

    fun setControlsItemVisibility(vis: ControlsItemVisibility) {
        if (_uiState.value.controlsVisibility == vis) return
        _uiState.value = _uiState.value.copy(controlsVisibility = vis)
        onControlsVisibilityChanged?.invoke(vis)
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
            // Wi-Fi 哨兵激活时息屏必须保持 27 11 不断流，严禁重置 scopeAssembler
            if (!_uiState.value.sentinelEnabled) {
                scopeAssembler.reset()
            }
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
            CustomKeyAction.MEMORY_CH_UP -> {
                if (_uiState.value.isAppChannelMode) stepAppChannel(1) else stepMemoryChannel(1)
            }
            CustomKeyAction.MEMORY_CH_DOWN -> {
                if (_uiState.value.isAppChannelMode) stepAppChannel(-1) else stepMemoryChannel(-1)
            }
            CustomKeyAction.TOGGLE_VFO_MEMORY -> setMemoryMode(!_uiState.value.memoryMode)
            CustomKeyAction.OPEN_FAVORITES -> if (!isRepeat) requestOpenFavorites()
            CustomKeyAction.TOGGLE_FAVORITE_SCAN -> if (!isRepeat) toggleFavoriteScan()
            CustomKeyAction.NEXT_FAVORITE_CHANNEL -> if (!isRepeat) nextFavoriteChannel()
            CustomKeyAction.REPLAY_RECENT_15S -> if (!isRepeat) replayRecentSeconds(15)
            CustomKeyAction.TOGGLE_QSO_RECORDING -> if (!isRepeat) toggleQsoRecording()
            CustomKeyAction.PEAK_JUMP_MAX -> if (!isRepeat) jumpToMaxPeak()
            CustomKeyAction.PEAK_NEXT -> if (!isRepeat) jumpToNextPeak()
            CustomKeyAction.IGNORE_CURRENT_PEAK -> if (!isRepeat) ignoreCurrentPeak()
            CustomKeyAction.TOGGLE_SENTINEL -> if (!isRepeat) toggleSentinel()
            CustomKeyAction.TOGGLE_DF_SCAN -> if (!isRepeat) toggleDeltaFScan()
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
        val activeSlot = state.activeVoiceTxSlot
        val tailPlaying = synchronized(txTailLock) { txTailPlaying }
        // 若正在播放松手尾音时再次点击：
        // - 语音槽位发射中：立即中止尾音并停发归位，禁止切回"采麦"误重开文件源
        // - 普通麦克风发射中：立即取消尾音无缝切回实时采麦，TxController 保持发射不断连
        if (tailPlaying) {
            if (activeSlot != null) {
                emitLog("[语音槽位] 尾音期间手动中断 T$activeSlot，立即停发并归位")
                abortTailPlayback()
                releasePttImmediate()
                return PttRequestResult.REFUSED_ABORTED
            }
            cancelTailAndResumeMicInternal()
            syncTxStateToUi()
            return PttRequestResult.ALREADY_TRANSMITTING
        }
        if (activeSlot != null) {
            val txState = txController.state
            if (txState is TxState.Idle || txState is TxState.Aborted) {
                emitLog("[语音槽位] 检测到 T$activeSlot 残留状态（$txState），已强制归位")
                forceClearVoiceTxSlot()
                syncTxStateToUi()
                return PttRequestResult.REFUSED_ABORTED
            }
            if (idx == activeSlot) {
                // 边界保护 2：正常播放中再次点击当前正在发射的同一槽位，直接主动停发并归位（不进尾音）
                emitLog("[语音槽位] 手动停发 T$activeSlot 并归位")
                releasePttImmediate()
                return PttRequestResult.REFUSED_ABORTED
            }
            val msg = "当前正在发射 T$activeSlot，请先停止后再触发 T$idx"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.ALREADY_TRANSMITTING
        }
        if (state.linkState != LinkState.READY) {
            val msg = "未连接电台，无法语音发射 T$idx"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.REFUSED_NO_LINK
        }
        if (!state.capabilities.audio) {
            if (!supportsBluetoothVoice) {
                val msg = "蓝牙仅控制模式不支持语音发射 T$idx"
                emitLog("[语音槽位] $msg")
                onLearnFeedback?.invoke(msg)
                return PttRequestResult.REFUSED_NO_LINK
            }
            if (!supportsBluetoothLocalFileTx) {
                val msg = "蓝牙 HFP 麦发话已解禁，但本地文件槽注入 HFP 需先完成混音器探测"
                emitLog("[语音槽位] $msg")
                onLearnFeedback?.invoke(msg)
                return PttRequestResult.REFUSED_ABORTED
            }
        }
        scannerEngine.onPttPressed()
        deltaFScanEngine.onPttPressed()
        swrSweepEngine.cancel()
        stopSentinelInternal("语音槽位发射")
        val slot = state.txAudioSlots.firstOrNull { it.slotIndex == idx }
        if (slot == null || !slot.isBound()) {
            val msg = "槽位 T$idx 未绑定音频文件，请在功能设置中选择"
            emitLog("[语音槽位] $msg")
            onLearnFeedback?.invoke(msg)
            return PttRequestResult.REFUSED_ABORTED
        }

        if (!state.capabilities.audio && supportsBluetoothVoice && supportsBluetoothLocalFileTx) {
            val uri = slot.uri
            val starter = onStartBluetoothLocalFileTx
            if (uri.isNullOrBlank() || starter == null) {
                val msg = if (uri.isNullOrBlank()) "槽位 T$idx URI 为空，无法发射" else "蓝牙本地注入器未注册"
                emitLog("[IC705_BT_TX] $msg")
                onLearnFeedback?.invoke(msg)
                return PttRequestResult.REFUSED_ABORTED
            }
            val sessionId = synchronized(voiceTxLock) { ++voiceTxSessionSeq }
            emitLog("[IC705_BT_TX] 准备蓝牙注入 T$idx（先解码与切换混音器，再进 PTT）")
            starter.invoke(
                uri,
                state.txBridgeGainDb,
                {
                    kotlinx.coroutines.withContext(scope.coroutineContext) {
                        val cur = _uiState.value
                        if (cur.linkState != LinkState.READY || cur.activeVoiceTxSlot != null) {
                            return@withContext false
                        }
                        if (savedVoiceTxRestoreMode == null) {
                            savedVoiceTxRestoreMode = cur.txAudioSourceMode
                        }
                        activeVoiceTxSessionId = sessionId
                        voiceTxStarting = true
                        try {
                            val tempState = cur.copy(
                                txAudioSourceMode = TxAudioSourceKind.LOCAL_AUDIO_FILE,
                                activeVoiceTxSlot = idx,
                                activeVoiceTxSessionId = sessionId
                            )
                            _uiState.value = tempState
                            onTxAudioSourceChanged?.invoke(tempState)
                            val pttResult = txController.onPttPressed(PttSource.HARDWARE_KEY)
                            if (pttResult == PttRequestResult.STARTED) {
                                val ch = transport as? PttCommandChannel
                                ch?.let { txController.drainCommands().forEach { cmd -> it.dispatch(cmd) } }
                                emitLog("[语音槽位] 蓝牙一键发射 T$idx：${slot.shortLabel()}")
                                true
                            } else {
                                forceClearVoiceTxSlot()
                                emitLog("[语音槽位] 蓝牙发射被拒绝：$pttResult")
                                false
                            }
                        } finally {
                            voiceTxStarting = false
                            syncTxStateToUi()
                        }
                    }
                },
                { errorMessage ->
                    scope.launch {
                        if (!errorMessage.isNullOrBlank()) {
                            onLearnFeedback?.invoke(errorMessage)
                        }
                        onVoiceTxPlaybackEnded(sessionId)
                    }
                }
            )
            return PttRequestResult.STARTED
        }

        if (savedVoiceTxRestoreMode == null) {
            savedVoiceTxRestoreMode = state.txAudioSourceMode
        }
        val sessionId = synchronized(voiceTxLock) { ++voiceTxSessionSeq }
        activeVoiceTxSessionId = sessionId
        voiceTxStarting = true
        return try {
            val tempState = state.copy(
                txAudioSourceMode = TxAudioSourceKind.LOCAL_AUDIO_FILE,
                activeVoiceTxSlot = idx,
                activeVoiceTxSessionId = sessionId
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
            } else {
                forceClearVoiceTxSlot()
                emitLog("[语音槽位] 发射被拒绝：$result")
            }
            result
        } finally {
            voiceTxStarting = false
            syncTxStateToUi()
        }
    }

    fun onVoiceTxPlaybackEnded(sessionId: Long? = null) {
        val activeSlot = _uiState.value.activeVoiceTxSlot ?: return
        val currentSession = activeVoiceTxSessionId
        if (sessionId != null && sessionId != currentSession) {
            emitLog("[语音槽位] 忽略过期播完回调（T$activeSlot, cb=$sessionId, cur=$currentSession）")
            return
        }
        emitLog("[语音槽位] T$activeSlot 播完自动停发并还原音源")
        onPttReleased()
    }

    fun onVoiceTxSourceTerminated(reason: String) {
        val activeSlot = _uiState.value.activeVoiceTxSlot ?: return
        emitLog("[语音槽位] T$activeSlot 音频源异常退出（$reason），自动停发并归位")
        onLearnFeedback?.invoke("T$activeSlot 音频异常，已停发：$reason")
        abortTailPlayback()
        releasePttImmediate()
    }

    private fun forceClearVoiceTxSlot() {
        val restore = savedVoiceTxRestoreMode
        savedVoiceTxRestoreMode = null
        activeVoiceTxSessionId = 0L
        val cur = _uiState.value
        val targetMode = restore ?: cur.txAudioSourceMode
        if (cur.activeVoiceTxSlot == null && cur.activeVoiceTxSessionId == 0L && cur.txAudioSourceMode == targetMode) {
            return
        }
        val next = cur.copy(
            txAudioSourceMode = targetMode,
            activeVoiceTxSlot = null,
            activeVoiceTxSessionId = 0L
        )
        _uiState.value = next
        if (restore != null || cur.activeVoiceTxSlot != null) {
            onTxAudioSourceChanged?.invoke(next)
        }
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
        deltaFScanEngine.onPttPressed()
        swrSweepEngine.cancel()
        stopSentinelAutoRecordingIfActive()
        audioEngine?.replayController?.onPttPressed()
        val state = _uiState.value
        // 若正在播放松手尾音时用户再次按下 PTT：
        // - 语音槽位发射中：立即中止尾音并停发归位，禁止误重开文件源
        // - 普通麦克风发射中：立即取消尾音无缝切回实时采麦，TxController 保持发射不断连
        if (synchronized(txTailLock) { txTailPlaying }) {
            if (state.activeVoiceTxSlot != null) {
                emitLog("[语音槽位] 尾音期间按下主 PTT，立即停发 T${state.activeVoiceTxSlot} 并归位")
                abortTailPlayback()
                releasePttImmediate()
                return PttRequestResult.REFUSED_ABORTED
            }
            cancelTailAndResumeMicInternal()
            syncTxStateToUi()
            return PttRequestResult.ALREADY_TRANSMITTING
        }
        if (state.activeVoiceTxSlot != null) {
            // T1-T6 语音发射期间按主 PTT 键立即中断停发并还原音源（脏状态则直接强制清槽）
            if (txController.state is TxState.Idle || txController.state is TxState.Aborted) {
                forceClearVoiceTxSlot()
                syncTxStateToUi()
            } else {
                releasePttImmediate()
            }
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
        onStopBluetoothLocalFileTx?.invoke()
        scannerEngine.onPttReleased()
        deltaFScanEngine.onPttReleased()
        audioEngine?.replayController?.onPttReleased()

        // 仅在正常 Wi-Fi 发射态且开启松手尾音时，先播完预缓存 480B 尾音帧再调用 txController.onPttReleased()
        if (tryBeginPostTailBeforeRelease()) {
            return
        }
        releasePttImmediate()
    }

    private fun releasePttImmediate() {
        txController.onPttReleased()
        // 稳妥低延迟：第一时间派发 CI-V 停发指令，不被音频停止阻塞
        val ch = transport as? PttCommandChannel
        if (ch != null) {
            txController.drainCommands().forEach { ch.dispatch(it) }
        }
        restoreVoiceTxSlotOnRelease()
        syncTxStateToUi()
    }

    private fun restoreVoiceTxSlotOnRelease() {
        forceClearVoiceTxSlot()
    }

    private fun isWifiAudioTxTailEligible(): Boolean {
        val st = _uiState.value
        return st.txTailPrefs.enabled &&
            st.capabilities.audio &&
            st.transportKind == TransportKind.WIFI_UDP &&
            audioEngine != null
    }

    private fun providePreIdFrames(): List<ByteArray> {
        if (!isWifiAudioTxTailEligible()) return emptyList()
        val timing = TxTailTiming.fromId(_uiState.value.txTailPrefs.timingId)
        if (timing != TxTailTiming.PRE_ID && timing != TxTailTiming.BOTH) return emptyList()
        return txTailAudioCache.getPreFrames()
    }

    private fun tryBeginPostTailBeforeRelease(): Boolean {
        if (!txController.isTransmitting) return false
        if (!isWifiAudioTxTailEligible()) return false
        val timing = TxTailTiming.fromId(_uiState.value.txTailPrefs.timingId)
        if (timing != TxTailTiming.POST_ID && timing != TxTailTiming.BOTH) return false
        val frames = txTailAudioCache.getPostFrames()
        if (frames.isEmpty()) return false
        val engine = audioEngine ?: return false

        synchronized(txTailLock) {
            if (txTailPlaying) return true
            txTailPlaying = true
        }
        val started = engine.startTailFrames(frames) {
            finishTailAndReleasePtt()
        }
        if (!started) {
            synchronized(txTailLock) { txTailPlaying = false }
            return false
        }
        _uiState.value = _uiState.value.copy(txTailPlaying = true)
        txTailTimeoutJob?.cancel()
        val totalTailFrames = frames.size + HalfDuplexAudioEngine.TX_TAIL_DRAIN_FRAMES
        val dynamicTimeoutMs = maxOf(TX_TAIL_HARD_TIMEOUT_MS, totalTailFrames * 20L + 900L)
            .coerceAtMost(TX_TAIL_MAX_HARD_TIMEOUT_MS)
        txTailTimeoutJob = scope.launch {
            delay(dynamicTimeoutMs)
            finishTailAndReleasePtt()
        }
        return true
    }

    private fun finishTailAndReleasePtt() {
        val shouldRelease = synchronized(txTailLock) {
            if (!txTailPlaying) return
            txTailPlaying = false
            txTailTimeoutJob?.cancel()
            txTailTimeoutJob = null
            true
        }
        if (shouldRelease) {
            _uiState.value = _uiState.value.copy(txTailPlaying = false)
            releasePttImmediate()
        }
    }

    private fun cancelTailAndResumeMicInternal() {
        synchronized(txTailLock) {
            if (!txTailPlaying) return
            txTailPlaying = false
            txTailTimeoutJob?.cancel()
            txTailTimeoutJob = null
        }
        audioEngine?.cancelTailAndResumeMic()
        _uiState.value = _uiState.value.copy(txTailPlaying = false)
    }

    private fun abortTailPlayback() {
        val wasPlaying = synchronized(txTailLock) {
            val prev = txTailPlaying
            txTailPlaying = false
            txTailTimeoutJob?.cancel()
            txTailTimeoutJob = null
            prev
        }
        if (wasPlaying) {
            audioEngine?.cancelTailFrames()
            _uiState.value = _uiState.value.copy(txTailPlaying = false)
        }
    }

    fun setTxTailPrefs(prefs: TxTailPrefs, persist: Boolean = true) {
        val normalized = prefs.copy(
            mdcUnitIdHex = prefs.mdcUnitIdHex.trim().uppercase().ifEmpty { "1234" },
            mdcDurationMs = prefs.mdcDurationMs.coerceIn(170, 450),
            pretimeMs = prefs.pretimeMs.coerceIn(0, 500),
            preambleBytes = prefs.preambleBytes.coerceIn(0, 40),
            packetCount = prefs.packetCount.coerceIn(1, 2),
            postHoldMs = prefs.postHoldMs.coerceIn(40, 200),
            dtmfCode = prefs.dtmfCode.trim().uppercase().ifEmpty { "1234" },
            fiveToneCode = prefs.fiveToneCode.trim().ifEmpty { "12345" },
            callsign = prefs.callsign.trim().uppercase().ifEmpty { "73" },
            cwWpm = prefs.cwWpm.coerceIn(22, 32),
            levelPercent = prefs.levelPercent.coerceIn(20, 90)
        )
        _uiState.value = _uiState.value.copy(txTailPrefs = normalized)
        rebuildTxTailFrames(normalized)
        if (persist) {
            onTxTailPrefsChanged?.invoke(normalized)
        }
    }

    fun rebuildTxTailFrames(prefs: TxTailPrefs = _uiState.value.txTailPrefs) {
        val mode = TxTailMode.fromId(prefs.modeId)
        val tone = ClassicTailTone.fromId(prefs.classicToneId)
        val standard = SignalingStandard.fromId(prefs.signalingStandardId)
        val timing = MdcTimingParams(
            pretimeMs = prefs.pretimeMs,
            preambleBytes = prefs.preambleBytes,
            packetCount = prefs.packetCount,
            postHoldMs = prefs.postHoldMs
        )
        val validUnitId = runCatching { Mdc1200Encoder.normalizeUnitId(prefs.mdcUnitIdHex) }
            .getOrDefault("1234")
        runCatching {
            txTailAudioCache.buildFrames(
                mode = mode,
                mdcUnitIdHex = validUnitId,
                classicTone = tone,
                callsign = prefs.callsign,
                levelPercent = prefs.levelPercent,
                isPostId = true,
                mdcDurationMs = prefs.mdcDurationMs,
                signalingStandard = standard,
                timing = timing,
                dtmfCode = prefs.dtmfCode,
                fiveToneCode = prefs.fiveToneCode,
                cwWpm = prefs.cwWpm,
                useCpsTiming = true
            )
        }
    }

    fun previewTxTail(): Boolean {
        if (txController.state !is TxState.Idle || txController.shouldMuteSpeaker || txTailPlaying) {
            return false
        }
        val engine = audioEngine ?: return false
        rebuildTxTailFrames(_uiState.value.txTailPrefs)
        val frames = txTailAudioCache.getPostFrames().ifEmpty { txTailAudioCache.getPreFrames() }
        return engine.playLocalPreviewFrames(frames)
    }

    private fun handleRxPcmForMdc1200(pcm: ByteArray) {
        val st = _uiState.value
        if (!st.txTailPrefs.rxDecodeEnabled || st.transportKind != TransportKind.WIFI_UDP) return
        val packets1200 = mdc1200Decoder.feedPcm16Le(pcm)
        val packets600 = mdc600Decoder.feedPcm16Le(pcm)
        if (packets1200.isEmpty() && packets600.isEmpty()) return
        for (pkt in packets1200) {
            emitLog("[MDC1200] ${pkt.formatBadge()}")
            val current = _uiState.value
            val updated = (listOf(pkt) + current.recentMdc1200Packets).take(MAX_RECENT_MDC_PACKETS)
            _uiState.value = current.copy(
                lastMdc1200Packet = pkt,
                recentMdc1200Packets = updated
            )
        }
        for (pkt in packets600) {
            emitLog("[MDC600] ${pkt.formatBadge()}")
            val current = _uiState.value
            val updated = (listOf(pkt) + current.recentMdc1200Packets).take(MAX_RECENT_MDC_PACKETS)
            _uiState.value = current.copy(
                lastMdc1200Packet = pkt,
                recentMdc1200Packets = updated
            )
        }
    }

    fun acknowledgeOffAlarm() {
        txController.acknowledgeOffAlarm()
        syncTxStateToUi()
    }

    // ---------------- 电台控制操作（全部透传 targetCivAddress） ----------------

    fun setFrequency(hz: Long) {
        setFrequencyInternal(hz, isManual = true)
    }

    private fun setFrequencyInternal(hz: Long, isManual: Boolean) {
        if (hz !in 30_000L..470_000_000L) return
        if (isManual) {
            scannerEngine.onManualFrequencyChanged(hz, fromUserInput = true)
        }
        val prev = _uiState.value
        val shouldUnlock = isManual && prev.peakLockStrongest
        if (isManual) {
            clearPeakDwellState()
        }
        if (prev.sentinelEnabled || shouldUnlock) {
            val profile = SpectrumPeakDetector.modeProfile(prev.mode)
            if (isManual) {
                manualOverrideUntilMs = clock() + MANUAL_OVERRIDE_YIELD_MS
            }
            sentinelJumpInFlight.set(false)
            val movedOutside = prev.frequencyHz == null || kotlin.math.abs(hz - prev.frequencyHz) > profile.excludeVfoRadiusHz
            if (movedOutside) {
                sentinelEngine.squelchHolding = false
                _uiState.value = prev.copy(
                    frequencyHz = hz,
                    sentinelSquelchHolding = false,
                    activeAppChannelId = null,
                    peakLockStrongest = if (shouldUnlock) false else prev.peakLockStrongest,
                    lockedPeakFrequencyHz = if (shouldUnlock) null else prev.lockedPeakFrequencyHz,
                    peakDwellRemainingSec = if (isManual) 0 else prev.peakDwellRemainingSec,
                    peakDwellPausedBySquelch = if (isManual) false else prev.peakDwellPausedBySquelch,
                    sentinelStatusText = if (shouldUnlock) "已解除最强峰锁定" else prev.sentinelStatusText
                )
            } else {
                _uiState.value = prev.copy(
                    frequencyHz = hz,
                    activeAppChannelId = null,
                    peakLockStrongest = if (shouldUnlock) false else prev.peakLockStrongest,
                    lockedPeakFrequencyHz = if (shouldUnlock) null else prev.lockedPeakFrequencyHz,
                    peakDwellRemainingSec = if (isManual) 0 else prev.peakDwellRemainingSec,
                    peakDwellPausedBySquelch = if (isManual) false else prev.peakDwellPausedBySquelch,
                    sentinelStatusText = if (shouldUnlock) "已解除最强峰锁定" else prev.sentinelStatusText
                )
            }
        } else {
            _uiState.value = prev.copy(
                frequencyHz = hz,
                activeAppChannelId = null,
                peakDwellRemainingSec = if (isManual) 0 else prev.peakDwellRemainingSec,
                peakDwellPausedBySquelch = if (isManual) false else prev.peakDwellPausedBySquelch
            )
        }
        sendCiv(CivCommands.setFrequency(hz, to = targetCivAddress))
        maybeRecenterPlanAEdge4(hz, sweepOutOfRange = false)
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
        _uiState.value = _uiState.value.copy(vfoA = vfoA, activeAppChannelId = null)
        sendCiv(CivCommands.selectVfo(vfoA, to = targetCivAddress))
    }

    fun toggleSplit() {
        val next = !_uiState.value.split
        _uiState.value = _uiState.value.copy(split = next)
        sendCiv(CivCommands.setSplit(next, to = targetCivAddress))
    }

    // ---------------- 阶段 8A 城市 U/V 中继与只读存储信道 ----------------

    fun setDuplexMode(duplex: DuplexMode) {
        repeaterApplyJob?.cancel()
        repeaterApplyJob = null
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
        val validCount = count.coerceIn(txMeterMinCount, txMeterMaxCount)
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
        val exitingAppChannelToVfo = !enabled && cur.isAppChannelMode
        if (exitingAppChannelToVfo) {
            appChannelTuneJob?.cancel()
            appChannelTuneJob = null
            repeaterApplyJob?.cancel()
            repeaterApplyJob = null
            _uiState.value = cur.copy(
                memoryMode = false,
                activeAppChannelId = null,
                duplexMode = DuplexMode.SIMPLEX,
                toneMode = ToneMode.OFF
            )
        } else {
            _uiState.value = cur.copy(memoryMode = enabled, activeAppChannelId = null)
        }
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
        } else if (exitingAppChannelToVfo) {
            val cleanupCmds = buildExitAppChannelCleanupCommands(to = to)
            appChannelTuneJob = scope.launch {
                val active = transport ?: return@launch
                if (active.state.value != LinkState.READY) return@launch
                active.send(CivCommands.setVfoModeSelected(to = to))
                delay(40L)
                for ((idx, cmd) in cleanupCmds.withIndex()) {
                    active.send(cmd)
                    if (idx < cleanupCmds.lastIndex) {
                        delay(15L)
                    }
                }
            }
        } else {
            sendCiv(CivCommands.setVfoModeSelected(to = to))
        }
    }

    fun selectMemoryChannel(channel: Int, group: Int = _uiState.value.memoryGroup) {
        val validCh = channel.coerceIn(MEMORY_CHANNEL_MIN, MEMORY_CHANNEL_MAX)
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
        val span = MEMORY_CHANNEL_MAX - MEMORY_CHANNEL_MIN + 1
        val next = (((cur.memoryChannel - MEMORY_CHANNEL_MIN + delta) % span) + span) % span + MEMORY_CHANNEL_MIN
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
                if (ch in MEMORY_CHANNEL_MIN..MEMORY_CHANNEL_MAX) {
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
            CivCommands.FUNC_VOX -> !cur.vox
            CivCommands.FUNC_MONITOR -> !cur.monitor
            CivCommands.FUNC_DIAL_LOCK -> !cur.dialLock
            else -> return
        }
        _uiState.value = when (sub) {
            CivCommands.FUNC_PREAMP -> cur.copy(preamp = next)
            CivCommands.FUNC_NB -> cur.copy(nb = next)
            CivCommands.FUNC_NR -> cur.copy(nr = next)
            CivCommands.FUNC_ANF -> cur.copy(anf = next)
            CivCommands.FUNC_COMP -> cur.copy(comp = next)
            CivCommands.FUNC_VOX -> cur.copy(vox = next)
            CivCommands.FUNC_MONITOR -> cur.copy(monitor = next)
            CivCommands.FUNC_DIAL_LOCK -> cur.copy(dialLock = next)
            else -> cur
        }
        sendCiv(CivCommands.setFunction(sub, if (next) 1 else 0, to = targetCivAddress))
    }

    fun cycleAgcMode() {
        val next = _uiState.value.agcMode.next()
        _uiState.value = _uiState.value.copy(agcMode = next)
        sendCiv(CivCommands.setAgcMode(next, to = targetCivAddress))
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
            lastScopeOutOfRange = false
            if (!_uiState.value.sentinelEnabled) {
                restoreCachedScopeModeIfNeeded(sendToRadio = true)
            }
        }
        syncScopeSubscriptionIfNeeded()
    }

    private fun syncScopeSubscriptionIfNeeded() {
        val active = transport ?: run {
            scopeSubscribedToRadio = false
            return
        }
        val state = _uiState.value
        val activeSentinel = state.sentinelEnabled && active.capabilities.scope
        val scannerHopping = scannerEngine.state.value.status == ScannerStatus.SCANNING
        val desired = active.state.value == LinkState.READY &&
            active.capabilities.scope &&
            !scannerHopping &&
            ((uiForeground && state.scopeEnabled && state.showScope) || activeSentinel)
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
        cachedScopeModeBeforeAutoScrollF = null
        peakWindowSessionActive = false
        activePlanAEdge4Window = null
        val next = when (_uiState.value.scopeMode) {
            ScopeMode.CENTER -> ScopeMode.FIXED
            ScopeMode.FIXED -> ScopeMode.SCROLL_F
            ScopeMode.SCROLL_F -> ScopeMode.SCROLL_C
            ScopeMode.SCROLL_C -> ScopeMode.CENTER
        }
        setScopeModeInternal(next, sendToRadio = true)
    }

    private fun setScopeModeInternal(mode: ScopeMode, sendToRadio: Boolean = true) {
        if (_uiState.value.scopeMode != mode) {
            _uiState.value = _uiState.value.copy(scopeMode = mode)
        }
        if (sendToRadio) {
            lastScopeModeCommandMs = clock()
            sendCiv(CivCommands.setScopeMode(mode, to = targetCivAddress))
        }
    }

    private fun ensureScrollFForPeakOrSentinelIfNeeded(forceReapply: Boolean = false) {
        val s = _uiState.value
        if (!s.capabilities.scope) return
        if (s.peakWindowStrategy == PeakWindowStrategy.PLAN_A_FIX_EDGE_4) {
            if (!forceReapply && peakWindowSessionActive && activePlanAEdge4Window != null) return
            if (cachedScopeModeBeforeAutoScrollF == null) {
                cachedScopeModeBeforeAutoScrollF = s.scopeMode
            }
            peakWindowSessionActive = true
            val vfo = s.frequencyHz ?: 0L
            programPlanAEdge4Window(vfo)
            return
        }

        peakWindowSessionActive = true
        val needSwitch = forceReapply ||
            s.scopeMode == ScopeMode.CENTER ||
            (s.scopeMode == ScopeMode.FIXED && lastScopeOutOfRange)
        if (!needSwitch) return
        if (cachedScopeModeBeforeAutoScrollF == null) {
            cachedScopeModeBeforeAutoScrollF = s.scopeMode
        }
        setScopeModeInternal(ScopeMode.SCROLL_F, sendToRadio = true)
        emitLog("[频谱] 自动寻峰自动切至 SCROLL-F（已缓存原模式 ${cachedScopeModeBeforeAutoScrollF?.shortLabel}）")
    }

    private fun programPlanAEdge4Window(vfoHz: Long) {
        val planned = ScopeFixedEdgePlanner.planEdge4(vfoHz)
        if (planned == null) {
            emitLog("[频谱] 方案A：当前频率不在 17 段范围内，安全跳过 27 1E")
            return
        }
        val addr = targetCivAddress
        lastPlanAEdge4UpdateMs = clock()
        activePlanAEdge4Window = planned
        sendCiv(CivCommands.setScopeFixedEdge4(planned, to = addr))
        sendCiv(CivCommands.setScopeEdgeNumber(4, to = addr))
        setScopeModeInternal(ScopeMode.FIXED, sendToRadio = true)
        emitLog("[频谱] 方案A：Edge4 已设 ${planned.lowHz / 1_000L}~${planned.highHz / 1_000L} kHz（band=${planned.bandCode}）")
    }

    private fun maybeRecenterPlanAEdge4(vfoHz: Long, sweepOutOfRange: Boolean) {
        val s = _uiState.value
        if (s.peakWindowStrategy != PeakWindowStrategy.PLAN_A_FIX_EDGE_4 ||
            !peakWindowSessionActive ||
            !s.capabilities.scope ||
            s.linkState != LinkState.READY
        ) {
            return
        }
        val currentWindow = activePlanAEdge4Window ?: return
        val outOfWindow = !currentWindow.contains(vfoHz)
        if (!outOfWindow && !sweepOutOfRange) return
        val now = clock()
        if (now - lastPlanAEdge4UpdateMs < PLAN_A_RECENTER_THROTTLE_MS) return
        val planned = ScopeFixedEdgePlanner.planEdge4(vfoHz) ?: return
        if (planned.lowHz == currentWindow.lowHz && planned.highHz == currentWindow.highHz && !sweepOutOfRange) {
            return
        }
        programPlanAEdge4Window(vfoHz)
    }

    private fun restoreCachedScopeModeIfNeeded(sendToRadio: Boolean = true) {
        peakWindowSessionActive = false
        activePlanAEdge4Window = null
        lastPlanAEdge4UpdateMs = 0L
        val prev = cachedScopeModeBeforeAutoScrollF ?: return
        cachedScopeModeBeforeAutoScrollF = null
        val s = _uiState.value
        val canSend = sendToRadio && s.linkState == LinkState.READY && s.capabilities.scope
        setScopeModeInternal(prev, sendToRadio = canSend)
        emitLog("[频谱] 已恢复原模式 ${prev.shortLabel}")
    }

    fun cycleScopeSpan() {
        if (!_uiState.value.capabilities.scope) return
        val cur = _uiState.value.scopeSpanHz
        val exactIdx = SCOPE_SPANS_HZ.indexOf(cur)
        val idx = if (exactIdx >= 0) exactIdx else {
            SCOPE_SPANS_HZ.indices.minByOrNull { kotlin.math.abs(SCOPE_SPANS_HZ[it] - cur) } ?: 0
        }
        val next = SCOPE_SPANS_HZ[(idx + 1) % SCOPE_SPANS_HZ.size]
        lastScopeSpanCommandMs = clock()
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

    fun refreshRingBufferAvailableSec() {
        val avail = audioEngine?.ringBufferAvailableSeconds() ?: 0
        if (_uiState.value.ringBufferAvailableSec != avail) {
            _uiState.value = _uiState.value.copy(ringBufferAvailableSec = avail)
        }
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
            _uiState.value = _uiState.value.copy(
                qsoRecordings = emptyList(),
                qsoTotalSizeBytes = 0L,
                qsoStorageWarning = null
            )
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
        val totalBytes = items.sumOf { it.sizeBytes }
        val usableFreeBytes = dir.usableSpace
        val warning = buildQsoStorageWarning(totalBytes, usableFreeBytes)
        _uiState.value = _uiState.value.copy(
            qsoRecordings = items,
            qsoTotalSizeBytes = totalBytes,
            qsoStorageWarning = warning
        )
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
        if (s.deltaFScanState.status != DeltaFScanStatus.IDLE) {
            deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
        }
        if (s.sentinelEnabled) {
            stopSentinelInternal("启动 SWR 扫频")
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

    // ---------------- F1 / App 内置中继信道库与自动扫频 ----------------

    private fun persistChannelLibrary(updated: ChannelLibrary, clearActiveIfRemoved: Boolean = true) {
        val normalized = updated.normalized()
        val prev = _uiState.value
        val nextActiveCh = if (clearActiveIfRemoved && prev.activeAppChannelId != null &&
            normalized.findChannel(prev.activeAppChannelId) == null
        ) {
            null
        } else {
            prev.activeAppChannelId
        }
        val nextActiveGrp = if (nextActiveCh != null) {
            normalized.findChannel(nextActiveCh)?.groupId
        } else {
            prev.activeAppGroupId?.takeIf { normalized.findGroup(it) != null }
        }
        _uiState.value = prev.copy(
            channelLibrary = normalized,
            favorites = normalized.channels,
            activeAppChannelId = nextActiveCh,
            activeAppGroupId = nextActiveGrp
        )
        if (onChannelLibraryChanged != null) {
            onChannelLibraryChanged?.invoke(normalized)
        } else {
            onFavoritesChanged?.invoke(normalized.channels)
        }
    }

    fun exportChannelLibraryJson(): String = ChannelLibraryJson.encode(_uiState.value.channelLibrary)

    /**
     * 导入信道库备份（`overwrite = false` 合并追加，`true` 覆盖替换）。
     * 返回最终信道库的 `(groupCount, channelCount)`。
     */
    fun importChannelLibrary(imported: ChannelLibrary, overwrite: Boolean): Pair<Int, Int> {
        val target = if (overwrite) {
            imported.normalized()
        } else {
            _uiState.value.channelLibrary.mergeFrom(imported)
        }
        if (overwrite && _uiState.value.scannerState.status != ScannerStatus.IDLE) {
            stopChannelLibraryScan()
        }
        persistChannelLibrary(target, clearActiveIfRemoved = overwrite)
        val modeLabel = if (overwrite) "覆盖替换" else "合并追加"
        emitLog("[信道库] 已$modeLabel：共 ${target.groups.size} 组 / ${target.channels.size} 条信道")
        return target.groups.size to target.channels.size
    }

    fun loadChannelLibrary(library: ChannelLibrary) {
        val normalized = library.normalized()
        _uiState.value = _uiState.value.copy(
            channelLibrary = normalized,
            favorites = normalized.channels
        )
    }

    fun loadFavorites(list: List<FavoriteChannel>) {
        val migrated = if (list.any { it.groupId != ChannelGroup.DEFAULT_GROUP_ID }) {
            val currentGroups = _uiState.value.channelLibrary.groups
            ChannelLibrary(
                groups = currentGroups,
                channels = list,
                activeGroupId = _uiState.value.channelLibrary.activeGroupId
            ).normalized()
        } else {
            ChannelLibrary.fromLegacyChannels(list)
        }
        _uiState.value = _uiState.value.copy(
            channelLibrary = migrated,
            favorites = migrated.channels
        )
    }

    fun selectChannelLibraryGroup(groupId: String) {
        val updated = _uiState.value.channelLibrary.selectActiveGroup(groupId)
        if (updated !== _uiState.value.channelLibrary) {
            persistChannelLibrary(updated, clearActiveIfRemoved = false)
        }
    }

    fun addChannelGroup(rawName: String): ChannelGroup? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        val newId = "grp-" + java.util.UUID.randomUUID().toString().take(8)
        val updated = _uiState.value.channelLibrary.addGroup(newId, trimmed)
        val added = updated.findGroup(newId) ?: return null
        persistChannelLibrary(updated.selectActiveGroup(newId), clearActiveIfRemoved = false)
        emitLog("[信道库] 已新增分组：${added.name}")
        return added
    }

    fun renameChannelGroup(groupId: String, rawName: String): Boolean {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return false
        val prev = _uiState.value.channelLibrary
        val updated = prev.renameGroup(groupId, trimmed)
        if (updated == prev) return false
        persistChannelLibrary(updated, clearActiveIfRemoved = false)
        emitLog("[信道库] 分组已重命名为：$trimmed")
        return true
    }

    fun deleteChannelGroup(groupId: String, moveChannelsToFallback: Boolean = true): Boolean {
        val prev = _uiState.value.channelLibrary
        if (prev.groups.size <= 1) return false
        if (!moveChannelsToFallback && _uiState.value.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        val updated = prev.deleteGroup(groupId, moveChannelsToFallback)
        if (updated == prev) return false
        persistChannelLibrary(updated)
        emitLog("[信道库] 已删除分组（迁移信道=$moveChannelsToFallback）")
        return true
    }

    fun moveChannelGroupUp(groupId: String) {
        val prev = _uiState.value.channelLibrary
        val updated = prev.moveGroupUp(groupId)
        if (updated != prev) persistChannelLibrary(updated, clearActiveIfRemoved = false)
    }

    fun moveChannelGroupDown(groupId: String) {
        val prev = _uiState.value.channelLibrary
        val updated = prev.moveGroupDown(groupId)
        if (updated != prev) persistChannelLibrary(updated, clearActiveIfRemoved = false)
    }

    fun upsertAppChannel(channel: FavoriteChannel): FavoriteChannel {
        val prev = _uiState.value
        val updated = prev.channelLibrary.upsertChannel(channel)
        val stored = updated.findChannel(channel.id) ?: channel
        // 自动切到已保存信道所在分组，确保 MENU → 信道库 与 DUP 下半屏立即可见
        persistChannelLibrary(updated.selectActiveGroup(stored.groupId), clearActiveIfRemoved = false)
        emitLog("[信道库] 已保存信道：${stored.name} (${stored.frequencyHz} Hz ${stored.mode.label})")
        return stored
    }

    fun moveAppChannelUp(channelId: String) {
        val prev = _uiState.value.channelLibrary
        val updated = prev.moveChannelUpInGroup(channelId)
        if (updated != prev) persistChannelLibrary(updated, clearActiveIfRemoved = false)
    }

    fun moveAppChannelDown(channelId: String) {
        val prev = _uiState.value.channelLibrary
        val updated = prev.moveChannelDownInGroup(channelId)
        if (updated != prev) persistChannelLibrary(updated, clearActiveIfRemoved = false)
    }

    fun setScanSpeedPreset(preset: ScanSpeedPreset) {
        if (_uiState.value.scanSpeedPreset != preset) {
            _uiState.value = _uiState.value.copy(scanSpeedPreset = preset)
            onScanSpeedChanged?.invoke(preset)
            emitLog("[扫频] 步进速度已切换：${preset.label}")
        }
        scannerEngine.updateConfig(preset.toScannerConfig())
    }

    /**
     * 最高优先级非阻塞急停：立即取消扫频协程及补发任务，并同步把 UI 状态落回 IDLE。
     */
    fun stopChannelLibraryScan() {
        repeaterApplyJob?.cancel()
        repeaterApplyJob = null
        scannerEngine.stop()
        val stopped = scannerEngine.state.value
        if (_uiState.value.scannerState != stopped) {
            _uiState.value = _uiState.value.copy(scannerState = stopped)
        }
    }

    fun setChannelScanScope(scope: ChannelScanScope) {
        val scanning = scannerEngine.state.value.status != ScannerStatus.IDLE ||
            _uiState.value.scannerState.status != ScannerStatus.IDLE
        if (scanning) {
            stopChannelLibraryScan()
            emitLog("[扫频] 切换范围至「${scope.label}」，已停止当前扫频")
        }
        if (_uiState.value.scanScope != scope) {
            _uiState.value = _uiState.value.copy(scanScope = scope)
            onScanScopeChanged?.invoke(scope)
            emitLog("[扫频] 扫描范围已切换：${scope.label}")
        }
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
            scanEnabled = true,
            groupId = s.channelLibrary.activeGroupId
        )
        return upsertAppChannel(item)
    }

    fun toggleFavoriteScanEnabled(id: String, enabled: Boolean) {
        val updated = _uiState.value.channelLibrary.toggleChannelScanEnabled(id, enabled)
        persistChannelLibrary(updated, clearActiveIfRemoved = false)
    }

    fun deleteFavorite(id: String) {
        val s = _uiState.value
        val updatedLib = s.channelLibrary.deleteChannel(id)
        if (updatedLib.channels.size == s.channelLibrary.channels.size) return
        if (s.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        if (s.deltaFScanState.status != DeltaFScanStatus.IDLE) {
            deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
        }
        if (s.sentinelEnabled) {
            stopSentinelInternal("删除信道")
        }
        persistChannelLibrary(updatedLib)
    }

    fun tuneToFavorite(channel: FavoriteChannel) {
        tuneToAppChannel(channel)
    }

    fun setAppChannelPrimaryDisplay(mode: AppChannelPrimaryDisplay, persist: Boolean = true) {
        if (_uiState.value.appChannelPrimaryDisplay == mode) return
        _uiState.value = _uiState.value.copy(appChannelPrimaryDisplay = mode)
        if (persist) onAppChannelPrimaryDisplayChanged?.invoke(mode)
    }

    fun toggleAppChannelPrimaryDisplay() {
        val next = when (_uiState.value.appChannelPrimaryDisplay) {
            AppChannelPrimaryDisplay.CHANNEL_NAME -> AppChannelPrimaryDisplay.FREQUENCY
            AppChannelPrimaryDisplay.FREQUENCY -> AppChannelPrimaryDisplay.CHANNEL_NAME
        }
        setAppChannelPrimaryDisplay(next)
    }

    /**
     * 主界面 `CH` 键同级切换：
     * - 已在 App 信道模式：切回普通 VFO 模式（保留当前频率）；
     * - 未在 App 信道模式：切至上次激活的 App 信道（无则取当前组第 1 条，再无则取库内第 1 条）；
     * - 若整个信道库为空：发出明确提示并返回 [AppChannelToggleResult.EMPTY_LIBRARY]。
     */
    fun toggleAppChannelMode(): AppChannelToggleResult {
        val s = _uiState.value
        if (s.isAppChannelMode) {
            if (scannerEngine.state.value.status != ScannerStatus.IDLE ||
                s.scannerState.status != ScannerStatus.IDLE
            ) {
                suppressNextUserStopRepeaterApply = true
                stopChannelLibraryScan()
            }
            appChannelTuneJob?.cancel()
            appChannelTuneJob = null
            repeaterApplyJob?.cancel()
            repeaterApplyJob = null
            val to = targetCivAddress
            _uiState.value = _uiState.value.copy(
                activeAppChannelId = null,
                memoryMode = false,
                duplexMode = DuplexMode.SIMPLEX,
                toneMode = ToneMode.OFF
            )
            if (s.linkState == LinkState.READY) {
                val cleanupCmds = buildExitAppChannelCleanupCommands(to = to)
                appChannelTuneJob = scope.launch {
                    val active = transport ?: return@launch
                    if (active.state.value != LinkState.READY) return@launch
                    for ((idx, cmd) in cleanupCmds.withIndex()) {
                        active.send(cmd)
                        if (idx < cleanupCmds.lastIndex) {
                            delay(15L)
                        }
                    }
                }
            }
            emitLog("[信道库] 已切回普通 VFO 模式（已清除频差与亚音）")
            return AppChannelToggleResult.EXITED
        }
        val lib = s.channelLibrary
        val target = lastActivatedAppChannelId?.let { lib.findChannel(it) }
            ?: lib.channelsInGroup(lib.activeGroupId).firstOrNull()
            ?: lib.channels.firstOrNull()
        if (target == null) {
            onLearnFeedback?.invoke("信道库为空，请先在 MENU → 信道库添加")
            emitLog("[信道库] 信道库为空，无法进入 CH 模式")
            return AppChannelToggleResult.EMPTY_LIBRARY
        }
        if (s.linkState != LinkState.READY) {
            onLearnFeedback?.invoke("未连接电台，无法切换信道")
            emitLog("[信道库] 未连接电台，无法进入 CH 模式")
            return AppChannelToggleResult.NOT_CONNECTED
        }
        tuneToAppChannel(target)
        return AppChannelToggleResult.ENTERED
    }

    fun tuneToAppChannel(channel: FavoriteChannel) {
        if (_uiState.value.linkState != LinkState.READY) {
            emitLog("[信道库] 未连接电台，无法下发信道")
            onLearnFeedback?.invoke("未连接电台，无法切换信道")
            return
        }
        lastActivatedAppChannelId = channel.id
        val needVfoSwitch = _uiState.value.memoryMode
        appChannelTuneJob?.cancel()
        appChannelTuneJob = null
        repeaterApplyJob?.cancel()
        repeaterApplyJob = null
        val scanningNow = scannerEngine.state.value.status != ScannerStatus.IDLE ||
            _uiState.value.scannerState.status != ScannerStatus.IDLE
        if (scanningNow) {
            suppressNextUserStopRepeaterApply = true
            scannerEngine.stop()
            val stopped = scannerEngine.state.value
            if (_uiState.value.scannerState != stopped) {
                _uiState.value = _uiState.value.copy(scannerState = stopped)
            }
            syncScopeSubscriptionIfNeeded()
        }
        if (_uiState.value.deltaFScanState.status != DeltaFScanStatus.IDLE) {
            deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
        }
        appChannelTuneJob = scope.launch {
            applyAppChannelFullToRadio(channel, needVfoSwitch = needVfoSwitch)
            val grpName = _uiState.value.channelLibrary.findGroup(channel.groupId)?.name ?: ""
            emitLog("[信道库] 已下发：${if (grpName.isNotEmpty()) "$grpName · " else ""}${channel.name} (${channel.frequencyHz} Hz ${channel.mode.label})")
        }
    }

    fun stepAppChannel(delta: Int) {
        val s = _uiState.value
        val groupId = s.activeAppGroupId ?: s.channelLibrary.activeGroupId
        val next = s.channelLibrary.stepChannelInGroup(groupId, s.activeAppChannelId, delta)
        if (next == null) {
            onLearnFeedback?.invoke("当前分组暂无信道")
            return
        }
        tuneToAppChannel(next)
    }

    fun toggleFavoriteScan() {
        toggleChannelLibraryScan(scopeOverride = null)
    }

    fun toggleChannelLibraryScan(scopeOverride: ChannelScanScope? = null, groupIdOverride: String? = null) {
        val runningNow = scannerEngine.state.value.status != ScannerStatus.IDLE ||
            _uiState.value.scannerState.status != ScannerStatus.IDLE
        if (runningNow) {
            stopChannelLibraryScan()
            return
        }
        if (_uiState.value.linkState != LinkState.READY) {
            emitLog("[扫频] 未连接电台，无法开始扫频")
            onLearnFeedback?.invoke("未连接电台，无法开始扫频")
            return
        }
        val effectiveScope = scopeOverride ?: _uiState.value.scanScope
        if (scopeOverride != null && scopeOverride != _uiState.value.scanScope) {
            setChannelScanScope(scopeOverride)
        }
        val effectiveGroupId = groupIdOverride ?: _uiState.value.channelLibrary.activeGroupId
        if (groupIdOverride != null && groupIdOverride != _uiState.value.channelLibrary.activeGroupId) {
            selectChannelLibraryGroup(groupIdOverride)
        }
        val targets = _uiState.value.channelLibrary.scanTargets(effectiveScope, effectiveGroupId)
        if (targets.isEmpty()) {
            val hint = if (effectiveScope == ChannelScanScope.CURRENT_GROUP) {
                "当前分组无已勾选扫描的信道"
            } else {
                "信道库无已勾选扫描的信道"
            }
            emitLog("[扫频] $hint")
            onLearnFeedback?.invoke(hint)
            return
        }
        if (_uiState.value.deltaFScanState.status != DeltaFScanStatus.IDLE) {
            deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
        }
        if (_uiState.value.sentinelEnabled) {
            stopSentinelInternal("启动信道扫频")
        }
        suppressNextUserStopRepeaterApply = false
        repeaterApplyJob?.cancel()
        repeaterApplyJob = null
        if (scannerEngine.start(targets)) {
            _uiState.value = _uiState.value.copy(scannerState = scannerEngine.state.value)
            syncScopeSubscriptionIfNeeded()
            emitLog("[扫频] 开始扫描${effectiveScope.label}（共 ${targets.size} 个信道）")
        }
    }

    private fun launchRepeaterApply(channel: FavoriteChannel) {
        repeaterApplyJob?.cancel()
        repeaterApplyJob = scope.launch {
            try {
                ensureAppChannelRepeaterApplied(channel)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                emitLog("[扫频] 补发频差/亚音异常：${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * 完整只读查询当前电台信道参数（编辑窗「从当前电台读取」专用，总超时默认 1.5s）：
     * - 机内 MEMO 模式：先查 `0x1A 00` 读取完整内存信道结构体，若已含有效 DUP+offset 则优先保留；
     *   同时发出 `0x0F` / `0x0C` / `0x1C 03` 单次诊断读取并在连接日志输出原始 Hex 与解析结果；
     * - VFO 模式：串行查全 `0x03 / 0x26 / 0x0F / 0x0C / 0x1C 03 / 0x16 42/43/4B / 0x1B 00/01/02`；
     * - 当 `0x1C 03` 返回有效实际 TX 频率且与 RX 不同时，可用于补齐/校验 `DUP` 与 `offsetHz`。
     */
    suspend fun readCurrentRadioChannelSnapshot(
        totalTimeoutMs: Long = 1_500L,
        perCommandTimeoutMs: Long = 260L
    ): RadioChannelSnapshot? {
        val initial = _uiState.value
        val active = transport
        if (active == null || active.state.value != LinkState.READY) {
            val fallbackFreq = initial.frequencyHz ?: return null
            return RadioChannelSnapshot(
                frequencyHz = fallbackFreq,
                mode = initial.mode,
                filter = initial.filter,
                dataMode = initial.dataMode,
                duplex = initial.duplexMode,
                offsetHz = initial.offsetHz,
                toneMode = initial.toneMode,
                toneTenthsHz = initial.toneTenthsHz,
                dtcsCode = initial.dtcsCode,
                dtcsPolarity = initial.dtcsPolarity,
                name = initial.memoryChannelName,
                fromMemoryMode = initial.memoryMode,
                liveRepliesReceived = 0
            )
        }

        val addr = targetCivAddress
        val deadlineMs = clock() + totalTimeoutMs
        fun remainingBudget(): Long = (deadlineMs - clock()).coerceAtLeast(0L).coerceAtMost(perCommandTimeoutMs)

        suspend fun <T> queryOne(
            frame: CivFrame,
            register: (CompletableDeferred<T>) -> Unit,
            clear: (CompletableDeferred<T>) -> Unit,
            diagLabel: String? = null
        ): T? {
            val budget = remainingBudget()
            if (budget <= 0L) {
                if (diagLabel != null) emitLog("[读取诊断] $diagLabel TIMEOUT(无剩余预算)")
                return null
            }
            val deferred = CompletableDeferred<T>()
            val ngDeferred = CompletableDeferred<Unit>()
            register(deferred)
            if (diagLabel != null) {
                activeDiagCmd = frame.command
                activeDiagSub = frame.subCommand
                activeDiagRawHex = null
                activeDiagAckNg = null
                activeDiagNgDeferred = ngDeferred
            }
            val result: T? = try {
                if (!active.send(frame)) {
                    if (diagLabel != null) activeDiagAckNg = "SEND_FAIL"
                    null
                } else {
                    withTimeoutOrNull(budget) {
                        kotlinx.coroutines.selects.select<T?> {
                            deferred.onAwait { it }
                            ngDeferred.onAwait { null }
                        }
                    }
                }
            } finally {
                clear(deferred)
                if (diagLabel != null && activeDiagNgDeferred === ngDeferred) {
                    val raw = activeDiagRawHex
                    val ackNg = activeDiagAckNg
                    activeDiagCmd = null
                    activeDiagSub = null
                    activeDiagRawHex = null
                    activeDiagAckNg = null
                    activeDiagNgDeferred = null
                    if (raw == null) {
                        emitLog("[读取诊断] $diagLabel 无解析结果 status=${ackNg ?: "TIMEOUT"}")
                    }
                }
            }
            return result
        }

        var replies = 0
        var rxFreq = initial.frequencyHz
        var mode = initial.mode
        var filter = initial.filter
        var dataMode = initial.dataMode
        var duplex = initial.duplexMode
        var offsetHz = initial.offsetHz
        var toneMode = initial.toneMode
        var toneTenthsHz = initial.toneTenthsHz
        var dtcsCode = initial.dtcsCode
        var dtcsPolarity = initial.dtcsPolarity
        var name = if (initial.memoryMode) initial.memoryChannelName else ""
        var memoInfo: MemoryChannelInfo? = null
        var liveDuplex: DuplexMode? = null
        var liveOffsetHz: Long? = null
        var liveTxFreqHz: Long? = null

        emitLog("[读取诊断] 开始读取 mode=${if (initial.memoryMode) "MEMO grp=${initial.memoryGroup} ch=${initial.memoryChannel}" else "VFO"}")

        if (initial.memoryMode) {
            memoInfo = queryOne<MemoryChannelInfo>(
                frame = CivCommands.readMemoryChannel(initial.memoryGroup, initial.memoryChannel, to = addr),
                register = { pendingMemoryChannelDeferred = it },
                clear = { if (pendingMemoryChannelDeferred === it) pendingMemoryChannelDeferred = null },
                diagLabel = "1A 00"
            )
            if (memoInfo != null && !memoInfo.isEmpty) {
                replies++
                memoInfo.rxFrequencyHz?.let { rxFreq = it }
                memoInfo.mode?.let { mode = it }
                memoInfo.filter?.let { filter = it }
                dataMode = memoInfo.dataMode
                duplex = memoInfo.duplex
                memoInfo.offsetHz?.let { offsetHz = it }
                toneMode = memoInfo.toneMode
                memoInfo.toneTenthsHz?.let { toneTenthsHz = it }
                memoInfo.dtcsCode?.let { dtcsCode = it }
                memoInfo.dtcsPolarity?.let { dtcsPolarity = it }
                if (memoInfo.name.isNotBlank()) name = memoInfo.name
                emitLog(
                    "[读取诊断] 1A 00 解析: rx=${memoInfo.rxFrequencyHz} mode=${memoInfo.mode} dup=${memoInfo.duplex} offset=${memoInfo.offsetHz} tone=${memoInfo.toneMode}/${memoInfo.toneTenthsHz}"
                )
            }
        }

        // 若为 VFO 模式，或 MEMO 模式下 1A 00 未返回/需补齐实时值，串行查询 VFO 实时参数
        val needFreqMode = !initial.memoryMode || memoInfo == null || memoInfo.isEmpty
        if (needFreqMode) {
            queryOne<Long>(
                frame = CivCommands.readFrequency(to = addr),
                register = { pendingFreqDeferred = it },
                clear = { if (pendingFreqDeferred === it) pendingFreqDeferred = null }
            )?.let { rxFreq = it; replies++ }

            queryOne<VfoModeState>(
                frame = CivCommands.readVfoMode(to = addr),
                register = { pendingVfoModeDeferred = it },
                clear = { if (pendingVfoModeDeferred === it) pendingVfoModeDeferred = null }
            )?.let { vfo ->
                mode = vfo.mode
                dataMode = vfo.data
                filter = vfo.filter
                replies++
            }
        }

        // 单次诊断查询：频差方向（0x0F）、频差值（0x0C）、实际发射频率（0x1C 03）
        liveDuplex = queryOne<DuplexMode>(
            frame = CivCommands.readSplitOrDuplex(to = addr),
            register = { pendingDuplexDeferred = it },
            clear = { if (pendingDuplexDeferred === it) pendingDuplexDeferred = null },
            diagLabel = "0x0F"
        )
        if (liveDuplex != null) {
            replies++
            emitLog("[读取诊断] 0x0F 解析: dup=$liveDuplex")
        }

        liveOffsetHz = queryOne<Long>(
            frame = CivCommands.readOffsetFrequency(to = addr),
            register = { pendingOffsetDeferred = it },
            clear = { if (pendingOffsetDeferred === it) pendingOffsetDeferred = null },
            diagLabel = "0x0C"
        )
        if (liveOffsetHz != null) {
            replies++
            emitLog("[读取诊断] 0x0C 解析: offsetHz=$liveOffsetHz")
        }

        liveTxFreqHz = queryOne<Long>(
            frame = CivCommands.readTxFrequency(to = addr),
            register = { pendingTxFreqDeferred = it },
            clear = { if (pendingTxFreqDeferred === it) pendingTxFreqDeferred = null },
            diagLabel = "1C 03"
        )
        if (liveTxFreqHz != null) {
            replies++
            emitLog("[读取诊断] 1C 03 解析: txHz=$liveTxFreqHz")
        }

        // 实时查询亚音模式（0x16 42/43/4B）
        var queriedToneMode: ToneMode? = null
        var anyToneFuncReplied = false
        for ((sub, mappedMode) in listOf(
            CivCommands.FUNC_TONE to ToneMode.TONE,
            CivCommands.FUNC_TSQL to ToneMode.TSQL,
            CivCommands.FUNC_DTCS to ToneMode.DTCS
        )) {
            val isOn = queryOne<Boolean>(
                frame = CivCommands.readFunction(sub, to = addr),
                register = { d ->
                    pendingToneFuncSub = sub
                    pendingToneFuncDeferred = d
                },
                clear = { d ->
                    if (pendingToneFuncDeferred === d) {
                        pendingToneFuncDeferred = null
                        pendingToneFuncSub = null
                    }
                }
            )
            if (isOn != null) {
                anyToneFuncReplied = true
                replies++
                if (isOn) queriedToneMode = mappedMode
            }
        }
        if (anyToneFuncReplied) {
            toneMode = queriedToneMode ?: ToneMode.OFF
        }

        // 按亚音模式查询频点/DTCS 码
        when (toneMode) {
            ToneMode.TONE -> queryOne<Int>(
                frame = CivCommands.readToneFrequency(to = addr),
                register = { pendingToneFreqDeferred = it },
                clear = { if (pendingToneFreqDeferred === it) pendingToneFreqDeferred = null }
            )?.let { toneTenthsHz = it; replies++ }
            ToneMode.TSQL -> queryOne<Int>(
                frame = CivCommands.readTsqlFrequency(to = addr),
                register = { pendingTsqlFreqDeferred = it },
                clear = { if (pendingTsqlFreqDeferred === it) pendingTsqlFreqDeferred = null }
            )?.let { toneTenthsHz = it; replies++ }
            ToneMode.DTCS -> queryOne<Pair<Int, DtcsPolarity>>(
                frame = CivCommands.readDtcsCode(to = addr),
                register = { pendingDtcsDeferred = it },
                clear = { if (pendingDtcsDeferred === it) pendingDtcsDeferred = null }
            )?.let { (code, pol) ->
                dtcsCode = code
                dtcsPolarity = pol
                replies++
            }
            ToneMode.OFF -> Unit
        }

        val finalFreq = rxFreq ?: return null
        // 频差与实际发射频率裁决策略：
        // 1) MEMO 模式下若 1A 00 已带出有效非空 duplex+offsetHz，优先保留 1A 00（绝不被波段默认 0x0C 覆盖）；
        // 2) 否则若 1C 03 返回了合法实际 TX 频率且与 RX 不同，直接由 RX/TX 反推出精确方向与频差；
        // 3) 否则采纳实时 0x0F + 0x0C。
        val memoOffsetHz = memoInfo?.takeIf { !it.isEmpty }?.offsetHz
        val memoHasAuthoritativeDuplexOffset =
            memoInfo != null && !memoInfo.isEmpty && memoOffsetHz != null && memoOffsetHz > 0L && memoInfo.duplex != DuplexMode.SIMPLEX
        if (memoHasAuthoritativeDuplexOffset && memoInfo != null && memoOffsetHz != null) {
            duplex = memoInfo.duplex
            offsetHz = memoOffsetHz
        } else if (liveTxFreqHz != null && liveTxFreqHz != finalFreq) {
            val (derivedDup, derivedOffset) = RepeaterDuplexMath.duplexFromTxFrequency(finalFreq, liveTxFreqHz)
            if (RepeaterDuplexMath.isValidOffsetHz(derivedOffset)) {
                duplex = derivedDup
                offsetHz = derivedOffset
            } else {
                liveDuplex?.let { duplex = it }
                liveOffsetHz?.let { offsetHz = it }
            }
        } else {
            liveDuplex?.let { duplex = it }
            liveOffsetHz?.let { offsetHz = it }
            if (duplex == DuplexMode.SIMPLEX) {
                offsetHz = 0L
            }
        }

        val finalTxHz = liveTxFreqHz
            ?: RepeaterDuplexMath.txFrequencyFromDuplex(finalFreq, duplex, offsetHz)
        emitLog(
            "[读取诊断] 最终结果: rx=$finalFreq tx=$finalTxHz dup=$duplex offset=$offsetHz tone=$toneMode/$toneTenthsHz replies=$replies"
        )

        _uiState.value = _uiState.value.copy(
            frequencyHz = finalFreq,
            mode = mode,
            filter = filter,
            dataMode = dataMode,
            duplexMode = duplex,
            offsetHz = offsetHz,
            toneMode = toneMode,
            toneTenthsHz = toneTenthsHz,
            dtcsCode = dtcsCode,
            dtcsPolarity = dtcsPolarity
        )
        return RadioChannelSnapshot(
            frequencyHz = finalFreq,
            mode = mode,
            filter = filter,
            dataMode = dataMode,
            duplex = duplex,
            offsetHz = offsetHz,
            toneMode = toneMode,
            toneTenthsHz = toneTenthsHz,
            dtcsCode = dtcsCode,
            dtcsPolarity = dtcsPolarity,
            name = name,
            fromMemoryMode = initial.memoryMode,
            liveRepliesReceived = replies,
            txFrequencyHz = finalTxHz
        )
    }

    fun nextFavoriteChannel() {
        val s = _uiState.value
        if (s.linkState != LinkState.READY) {
            emitLog("[信道库] 未连接电台，无法切换下一信道")
            return
        }
        val groupId = s.activeAppGroupId ?: s.channelLibrary.activeGroupId
        val candidates = s.channelLibrary.channelsInGroup(groupId)
            .let { inGrp -> inGrp.filter { it.scanEnabled }.ifEmpty { inGrp } }
            .ifEmpty { s.favorites.filter { it.scanEnabled }.ifEmpty { s.favorites } }
        if (candidates.isEmpty()) {
            emitLog("[信道库] 信道列表为空")
            onLearnFeedback?.invoke("信道库为空")
            return
        }
        val curId = s.activeAppChannelId
        val curIdx = if (curId != null) {
            candidates.indexOfFirst { it.id == curId }
        } else {
            candidates.indexOfFirst { it.frequencyHz == s.frequencyHz && it.mode == s.mode }
        }
        val next = candidates[(curIdx + 1) % candidates.size]
        tuneToAppChannel(next)
        onLearnFeedback?.invoke("切换信道：${next.name}")
    }

    /**
     * 显式选中 App 信道时的完整有序 CI-V 下发（不改写机内 MEMO）：
     * 必要时切至 VFO (0x07) → 模式 (0x26) → 接收频率 (0x05) → 频差方向与频差值 (0x0F/0x0D) → 亚音模式与频点/极性 (0x16/0x1B)。
     */
    private suspend fun applyAppChannelFullToRadio(
        channel: FavoriteChannel,
        needVfoSwitch: Boolean = _uiState.value.memoryMode
    ) {
        val active = transport ?: return
        if (active.state.value != LinkState.READY) return
        val prev = _uiState.value
        val to = targetCivAddress
        val commands = buildAppChannelFullTuneCommands(channel, to, needVfoSwitch = needVfoSwitch)
        _uiState.value = prev.copy(
            memoryMode = false,
            activeAppChannelId = channel.id,
            activeAppGroupId = channel.groupId,
            frequencyHz = channel.frequencyHz,
            mode = channel.mode,
            dataMode = channel.dataMode,
            filter = channel.filter,
            duplexMode = channel.duplex,
            offsetHz = channel.repeaterOffsetHz ?: 0L,
            toneMode = channel.toneMode,
            toneTenthsHz = channel.toneTenthsHz ?: prev.toneTenthsHz,
            dtcsCode = channel.dtcsCode ?: prev.dtcsCode,
            dtcsPolarity = channel.dtcsPolarity ?: prev.dtcsPolarity
        )
        for ((idx, cmd) in commands.withIndex()) {
            active.send(cmd)
            if (idx == 0 && cmd.command == 0x07) {
                delay(40L)
            } else if (idx < commands.lastIndex) {
                delay(15L)
            }
        }
    }

    /**
     * 扫频停台驻留或手动停在某 App 信道时，补发完整频差与亚音参数，确保可直接按 PTT 通联。
     */
    private suspend fun ensureAppChannelRepeaterApplied(channel: FavoriteChannel) {
        val active = transport ?: return
        if (active.state.value != LinkState.READY) return
        val to = targetCivAddress
        val commands = buildAppChannelRepeaterCommands(channel, to)
        val prev = _uiState.value
        _uiState.value = prev.copy(
            memoryMode = false,
            activeAppChannelId = channel.id,
            activeAppGroupId = channel.groupId,
            duplexMode = channel.duplex,
            offsetHz = channel.repeaterOffsetHz ?: prev.offsetHz,
            toneMode = channel.toneMode,
            toneTenthsHz = channel.toneTenthsHz ?: prev.toneTenthsHz,
            dtcsCode = channel.dtcsCode ?: prev.dtcsCode,
            dtcsPolarity = channel.dtcsPolarity ?: prev.dtcsPolarity
        )
        for ((idx, cmd) in commands.withIndex()) {
            active.send(cmd)
            if (idx < commands.lastIndex) {
                delay(15L)
            }
        }
    }

    /**
     * 退出 App 内置信道模式回到普通 VFO 时的清理指令（保留当前接收频率，绝不写入机内 MEMO）：
     * - 0x0F 0x10：Cancel DUP（直频）
     * - 0x16 0x42 0x00：关闭 TONE
     * - 0x16 0x43 0x00：关闭 TSQL
     * - 0x16 0x4B 0x00：关闭 DTCS
     */
    internal fun buildExitAppChannelCleanupCommands(
        to: Int = targetCivAddress
    ): List<CivFrame> = listOf(
        CivCommands.setDuplexMode(DuplexMode.SIMPLEX, to = to),
        CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to),
        CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to),
        CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to)
    )

    internal fun buildAppChannelFullTuneCommands(
        target: FavoriteChannel,
        to: Int = targetCivAddress,
        needVfoSwitch: Boolean = true
    ): List<CivFrame> {
        val cmds = mutableListOf<CivFrame>()
        // 1. 仅当需要从 MEMO 切回 VFO 时下发 0x07（绝不写入机内 MEMO）
        if (needVfoSwitch) {
            cmds += CivCommands.setVfoModeSelected(to = to)
        }
        // 2. 工作模式（0x26 保留 DATA 标志与滤波挡位）
        cmds += CivCommands.setVfoMode(target.mode, target.dataMode, target.filter, to = to)
        // 3. 接收频率
        cmds += CivCommands.setFrequency(target.frequencyHz, to = to)
        // 4-5. 频差方向、频差值与亚音
        cmds += buildAppChannelRepeaterCommands(target, to)
        return cmds
    }

    internal fun buildAppChannelRepeaterCommands(
        target: FavoriteChannel,
        to: Int = targetCivAddress
    ): List<CivFrame> {
        val cmds = mutableListOf<CivFrame>()
        // 频差方向
        cmds += CivCommands.setDuplexMode(target.duplex, to = to)
        // 频差值（直频时不覆写频段默认偏移）
        val offset = target.repeaterOffsetHz
        if (target.duplex != DuplexMode.SIMPLEX && offset != null && offset > 0L) {
            cmds += CivCommands.setOffsetFrequency(offset, to = to)
        }
        // 亚音模式（互斥先关后开）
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
                target.toneTenthsHz?.let { tenths ->
                    cmds += CivCommands.setToneFrequency(tenths.coerceIn(600, 2600), to = to)
                }
            }
            ToneMode.TSQL -> {
                cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to)
                cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 0, to = to)
                cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 1, to = to)
                target.toneTenthsHz?.let { tenths ->
                    cmds += CivCommands.setTsqlFrequency(tenths.coerceIn(600, 2600), to = to)
                }
            }
            ToneMode.DTCS -> {
                cmds += CivCommands.setFunction(CivCommands.FUNC_TONE, 0, to = to)
                cmds += CivCommands.setFunction(CivCommands.FUNC_TSQL, 0, to = to)
                cmds += CivCommands.setFunction(CivCommands.FUNC_DTCS, 1, to = to)
                target.dtcsCode?.let { code ->
                    val pol = target.dtcsPolarity ?: DtcsPolarity.NORMAL_NORMAL
                    cmds += CivCommands.setDtcsCode(code.coerceIn(1, 777), pol, to = to)
                }
            }
        }
        return cmds
    }

    private suspend fun applyFavoriteChannelToRadio(channel: FavoriteChannel) {
        val active = transport ?: return
        if (active.state.value != LinkState.READY) return
        val prev = _uiState.value
        val to = targetCivAddress
        val commands = buildFavoriteTuneCommands(prev, channel, to)
        _uiState.value = prev.copy(
            memoryMode = false,
            activeAppChannelId = channel.id,
            activeAppGroupId = channel.groupId,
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
                checkWifiLivenessWatchdog()
                syncTxStateToUi()
                delay(TX_TICKER_INTERVAL_MS)
            }
        }
    }

    /**
     * 兜底链路活性看门狗（仅 Wi-Fi READY 态生效）：
     * 若连续超过 4500ms 未收到任何心跳/CI-V 回包，主动踢出僵尸 transport 实例；
     * 开启自动重连则立即进入退避重连，否则落回 DISCONNECTED 并给出明确提示。
     */
    private fun checkWifiLivenessWatchdog() {
        val st = _uiState.value
        if (st.transportKind != TransportKind.WIFI_UDP || st.linkState != LinkState.READY) return
        val lastAt = lastLinkActivityAtMs
        if (lastAt <= 0L) return
        val silenceMs = clock() - lastAt
        if (silenceMs <= WIFI_LIVENESS_WATCHDOG_MS) return

        val zombie = transport
        val lastCfg = lastConnectedConfig
        lastLinkActivityAtMs = 0L
        emitLog("[看门狗] 连续 ${silenceMs}ms 无心跳/CI-V 回包，主动断开僵尸连接")
        scannerEngine.onConnectionLost()
        swrSweepEngine.onConnectionLost()
        deltaFScanEngine.setLinkConnected(false)
        stopSentinelInternal("心跳超时断链")
        scopeSubscribedToRadio = false
        txController.onLinkLost()
        abortTailPlayback()
        forceClearVoiceTxSlot()
        stopRadioPolling()
        audioEngine?.stop()
        collectJob?.cancel()
        collectJob = null
        connectJob?.cancel()
        connectJob = null
        if (zombie != null) {
            if (transport === zombie) transport = null
            scope.launch {
                withTimeoutOrNull(1_500L) {
                    runCatching { zombie.disconnect() }
                }
            }
        }
        if (shouldAutoReconnectOnDrop() && lastCfg != null) {
            scheduleAutoReconnect(lastCfg)
        } else {
            _uiState.value = _uiState.value.copy(
                linkState = LinkState.DISCONNECTED,
                reconnectAttempt = 0,
                reconnectNextDelaySec = 0,
                reconnectStatusText = null
            )
            emitLog("Wi-Fi 链路已断开（心跳超时）")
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
            val initialQueries = mutableListOf(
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
                CivCommands.readFunction(CivCommands.FUNC_COMP, to = addr),
                CivCommands.readAgcMode(to = addr),
                CivCommands.readFunction(CivCommands.FUNC_MONITOR, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_VOX, to = addr),
                CivCommands.readFunction(CivCommands.FUNC_DIAL_LOCK, to = addr)
            )
            if (caps.scope) {
                initialQueries += CivCommands.readScopeMode(to = addr)
            }
            for (cmd in initialQueries) {
                if (!isActive || active.state.value != LinkState.READY) return@launch
                active.send(cmd)
                delay(30)
            }
            syncScopeSubscriptionIfNeeded()

            // 在独立协程中异步补查中继与亚音状态，既不延迟频谱订阅也不阻塞多用表首帧轮询
            scope.launch {
                val repeaterInitialQueries = listOf(
                    CivCommands.readSplitOrDuplex(to = addr),
                    CivCommands.readOffsetFrequency(to = addr),
                    CivCommands.readFunction(CivCommands.FUNC_TONE, to = addr),
                    CivCommands.readFunction(CivCommands.FUNC_TSQL, to = addr),
                    CivCommands.readFunction(CivCommands.FUNC_DTCS, to = addr),
                    CivCommands.readToneFrequency(to = addr),
                    CivCommands.readTsqlFrequency(to = addr),
                    CivCommands.readDtcsCode(to = addr)
                )
                for (cmd in repeaterInitialQueries) {
                    if (!isActive || transport !== active || active.state.value != LinkState.READY) return@launch
                    active.send(cmd)
                    delay(30)
                }
            }

            var lastSlowPollMs = 0L
            while (isActive && active.state.value == LinkState.READY) {
                val now = clock()
                val sentinelActive = _uiState.value.sentinelEnabled && active.capabilities.scope
                if (uiForeground && _uiState.value.showMeters &&
                    scannerEngine.state.value.status != ScannerStatus.SCANNING
                ) {
                    val sub = meterPoller.next(txController.isTransmitting, now)
                    if (sub != null) {
                        active.send(CivCommands.readMeter(sub, to = addr))
                    }
                } else if (sentinelActive && !txController.isTransmitting) {
                    // 息屏/后台哨兵激活时保持 15 01 静噪状态查询
                    active.send(CivScanCommands.readNoiseSquelchStatus(to = addr))
                }
                if (now - lastSlowPollMs >= SLOW_POLL_INTERVAL_MS &&
                    scannerEngine.state.value.status == ScannerStatus.IDLE
                ) {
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
            if (s.capabilities.scope) {
                lastScopeOutOfRange = sweep.outOfRange
                if (!sweep.outOfRange) {
                    lastScopeSweep = sweep
                }
                val now = clock()
                syncScopeMetaFromSweep(sweep, now)
                val needPeakUi = uiForeground && s.showScope && s.scopeEnabled
                if ((needPeakUi || s.sentinelEnabled) && now - lastPeakProcessMs >= PEAK_PROCESS_INTERVAL_MS) {
                    processScopeSweepForPeaks(sweep, now)
                }
                if (needPeakUi) {
                    _sweeps.tryEmit(sweep)
                }
                maybeRecenterPlanAEdge4(s.frequencyHz ?: sweep.centerHz, sweepOutOfRange = sweep.outOfRange)
            }
            return
        }

        CivReplies.frequency(frame)?.let { hz ->
            pendingFreqDeferred?.complete(hz)
            deltaFScanEngine.onTransceiveFrequency(hz)
            val prev = _uiState.value
            if (prev.swrSweepState.status == SwrSweepStatus.IDLE ||
                prev.swrSweepState.status == SwrSweepStatus.COMPLETED ||
                prev.swrSweepState.status == SwrSweepStatus.ABORTED
            ) {
                scannerEngine.onManualFrequencyChanged(hz, fromUserInput = false)
            }
            // 正在高速跳频时忽略迟到的旧目标频点回包对 _uiState.frequencyHz 的覆写，避免差量切频判断错位
            val scanNow = scannerEngine.state.value.status
            if (scanNow == ScannerStatus.SCANNING) {
                return
            }
            val bwHalf = SpectrumPeakDetector.modeBandwidthHalfHz(prev.mode)
            val movedBeyondBand = prev.frequencyHz != null && kotlin.math.abs(hz - prev.frequencyHz) > bwHalf
            if (prev.sentinelEnabled && movedBeyondBand && !sentinelJumpInFlight.get()) {
                manualOverrideUntilMs = clock() + MANUAL_OVERRIDE_YIELD_MS
                sentinelEngine.squelchHolding = false
                _uiState.value = prev.copy(frequencyHz = hz, sentinelSquelchHolding = false)
            } else {
                _uiState.value = prev.copy(frequencyHz = hz)
            }
            maybeRecenterPlanAEdge4(hz, sweepOutOfRange = false)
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
        CivReplies.scopeMode(frame)?.let { mode ->
            _uiState.value = _uiState.value.copy(scopeMode = mode)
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
            val wasHolding = _uiState.value.sentinelSquelchHolding
            sentinelEngine.squelchHolding = open
            if (wasHolding != open) {
                _uiState.value = _uiState.value.copy(sentinelSquelchHolding = open)
            }
            // 静噪从打开变为闭合时，清零冷却并立即复用最新缓存扫频恢复巡航跳频
            if (wasHolding && !open && _uiState.value.sentinelEnabled && _uiState.value.sentinelAutoJumpEnabled) {
                sentinelEngine.clearJumpCooldown()
                lastSentinelJumpDispatchedMs = 0L
                lastScopeSweep?.let { cached ->
                    handleSentinelSweep(cached, clock())
                }
            }
            return
        }
        CivScanCommands.parseSquelchStatus(frame, CivScanCommands.SUB_TONE_SQUELCH)?.let { open ->
            pendingToneSquelchDeferred?.complete(open)
            return
        }
        if (CivReplies.isAck(frame)) {
            if (activeDiagCmd != null) {
                activeDiagAckNg = "FB"
                emitLog("[读取诊断] 收到 FB cmd=0x%02X sub=${activeDiagSub?.let { "0x%02X".format(it) } ?: "-"}".format(activeDiagCmd!!))
            }
            pendingScanAckDeferred?.complete(true)
            return
        }
        if (frame.command == 0xFA) {
            if (activeDiagCmd != null) {
                activeDiagAckNg = "FA"
                emitLog("[读取诊断] 收到 FA(拒绝) cmd=0x%02X sub=${activeDiagSub?.let { "0x%02X".format(it) } ?: "-"}".format(activeDiagCmd!!))
                activeDiagNgDeferred?.complete(Unit)
            }
            pendingScanAckDeferred?.complete(false)
            emitLog("[CI-V NG] 电台拒绝指令 (FA) from=0x%02X".format(frame.from))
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
                CivCommands.FUNC_AGC -> AgcMode.fromWire(value)?.let { _uiState.value.copy(agcMode = it) } ?: _uiState.value
                CivCommands.FUNC_MONITOR -> _uiState.value.copy(monitor = on)
                CivCommands.FUNC_VOX -> _uiState.value.copy(vox = on)
                CivCommands.FUNC_DIAL_LOCK -> _uiState.value.copy(dialLock = on)
                CivCommands.FUNC_TONE -> {
                    if (pendingToneFuncSub == CivCommands.FUNC_TONE) pendingToneFuncDeferred?.complete(on)
                    if (on) _uiState.value.copy(toneMode = ToneMode.TONE)
                    else if (_uiState.value.toneMode == ToneMode.TONE) _uiState.value.copy(toneMode = ToneMode.OFF)
                    else _uiState.value
                }
                CivCommands.FUNC_TSQL -> {
                    if (pendingToneFuncSub == CivCommands.FUNC_TSQL) pendingToneFuncDeferred?.complete(on)
                    if (on) _uiState.value.copy(toneMode = ToneMode.TSQL)
                    else if (_uiState.value.toneMode == ToneMode.TSQL) _uiState.value.copy(toneMode = ToneMode.OFF)
                    else _uiState.value
                }
                CivCommands.FUNC_DTCS -> {
                    if (pendingToneFuncSub == CivCommands.FUNC_DTCS) pendingToneFuncDeferred?.complete(on)
                    if (on) _uiState.value.copy(toneMode = ToneMode.DTCS)
                    else if (_uiState.value.toneMode == ToneMode.DTCS) _uiState.value.copy(toneMode = ToneMode.OFF)
                    else _uiState.value
                }
                else -> _uiState.value
            }
            return
        }
        CivReplies.attenuator(frame)?.let { db ->
            _uiState.value = _uiState.value.copy(attenuatorDb = db)
            return
        }
        if (frame.command == 0x0F && activeDiagCmd == 0x0F) {
            val hex = frame.data.joinToString(" ") { "%02X".format(it) }
            activeDiagRawHex = hex
            val parsed = CivReplies.duplex(frame)
            emitLog("[读取诊断] 0x0F RX len=${frame.data.size} hex=$hex -> $parsed")
        }
        if (frame.command == 0x0C && activeDiagCmd == 0x0C) {
            val hex = frame.data.joinToString(" ") { "%02X".format(it) }
            activeDiagRawHex = hex
            val parsed = CivReplies.offsetFrequency(frame)
            emitLog("[读取诊断] 0x0C RX len=${frame.data.size} hex=$hex -> $parsed")
        }
        if (frame.command == 0x1C && frame.subCommand == 0x03) {
            val hex = frame.data.joinToString(" ") { "%02X".format(it) }
            val txHz = CivReplies.txFrequency(frame)
            if (activeDiagCmd == 0x1C && activeDiagSub == 0x03) {
                activeDiagRawHex = hex
                emitLog("[读取诊断] 1C 03 RX len=${frame.data.size} hex=$hex -> $txHz")
            }
            if (txHz != null) {
                pendingTxFreqDeferred?.complete(txHz)
            }
            return
        }
        CivReplies.duplex(frame)?.let { dup ->
            pendingDuplexDeferred?.complete(dup)
            _uiState.value = _uiState.value.copy(duplexMode = dup)
            return
        }
        CivReplies.offsetFrequency(frame)?.let { offset ->
            pendingOffsetDeferred?.complete(offset)
            _uiState.value = _uiState.value.copy(offsetHz = offset)
            return
        }
        CivReplies.toneFrequency(frame)?.let { tenths ->
            pendingToneFreqDeferred?.complete(tenths)
            _uiState.value = _uiState.value.copy(toneTenthsHz = tenths)
            return
        }
        CivReplies.tsqlFrequency(frame)?.let { tenths ->
            pendingTsqlFreqDeferred?.complete(tenths)
            _uiState.value = _uiState.value.copy(toneTenthsHz = tenths)
            return
        }
        CivReplies.dtcsCode(frame)?.let { (code, pol) ->
            pendingDtcsDeferred?.complete(code to pol)
            _uiState.value = _uiState.value.copy(dtcsCode = code, dtcsPolarity = pol)
            return
        }
        if (frame.command == 0x1A && frame.subCommand == 0x00) {
            val fullHex = frame.data.joinToString(" ") { "%02X".format(it) }
            if (activeDiagCmd == 0x1A && activeDiagSub == 0x00) {
                activeDiagRawHex = fullHex
                emitLog("[读取诊断] 1A 00 RX len=${frame.data.size} hex=$fullHex")
            }
            val hexPreview = frame.data.take(24).joinToString(" ") { "%02X".format(it) }
            val parsed = CivReplies.memoryChannel(frame)
            if (parsed == null) {
                emitLog("[只读信道RX] 1A 00 解析失败 len=${frame.data.size} data=$hexPreview")
                return
            }
            if (!parsed.isEmpty) {
                pendingMemoryChannelDeferred?.complete(parsed)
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
                        dataMode = parsed.dataMode,
                        duplexMode = parsed.duplex,
                        offsetHz = parsed.offsetHz ?: nextState.offsetHz,
                        toneMode = parsed.toneMode,
                        toneTenthsHz = parsed.toneTenthsHz ?: nextState.toneTenthsHz,
                        dtcsCode = parsed.dtcsCode ?: nextState.dtcsCode,
                        dtcsPolarity = parsed.dtcsPolarity ?: nextState.dtcsPolarity
                    )
                }
                _uiState.value = nextState
            } else {
                pendingMemoryChannelDeferred?.complete(parsed)
            }
            return
        }
    }

    // ---------------- 阶段 9：频谱寻峰 / 静默哨兵 / ∂F 周边快扫 ----------------

    fun setPeakDwellSeconds(seconds: Int, persist: Boolean = true) {
        val clamped = seconds.coerceIn(AppSettingsStore.MIN_PEAK_DWELL_SECONDS, AppSettingsStore.MAX_PEAK_DWELL_SECONDS)
        val changed = _uiState.value.peakDwellSeconds != clamped
        _uiState.value = _uiState.value.copy(peakDwellSeconds = clamped)
        if (persist && changed) {
            onPeakDwellSecondsChanged?.invoke(clamped)
            emitLog("[寻峰] 切峰停留时长已设为：${clamped}s")
        }
    }

    fun toggleLockStrongestPeak(): Boolean = setPeakLockStrongest(!_uiState.value.peakLockStrongest)

    fun setPeakLockStrongest(enabled: Boolean): Boolean {
        if (!enabled) {
            if (_uiState.value.peakLockStrongest) {
                val cur = _uiState.value
                _uiState.value = cur.copy(
                    peakLockStrongest = false,
                    lockedPeakFrequencyHz = null,
                    sentinelStatusText = if (cur.sentinelEnabled) {
                        if (cur.sentinelAutoJumpEnabled) "守听中（自动跳频开）" else "仅标峰/提示（自动跳频关）"
                    } else {
                        "已解除最强峰锁定"
                    }
                )
                emitLog("[寻峰] 已解除最强峰锁定")
            }
            return true
        }
        val now = clock()
        val s = _uiState.value
        if (s.linkState != LinkState.READY || !s.capabilities.scope) {
            onLearnFeedback?.invoke("当前链路不支持频谱寻峰")
            return false
        }
        ensureScrollFForPeakOrSentinelIfNeeded()
        val best = _uiState.value.spectrumPeaks.firstOrNull {
            !sentinelEngine.ignoreList.isIgnored(it.frequencyHz, now)
        }
        if (best == null) {
            emitLog("[寻峰] 当前频谱暂无有效信号峰，无法锁定")
            onLearnFeedback?.invoke("暂无可用频谱峰")
            return false
        }
        val targetHz = best.frequencyHz
        clearPeakDwellState()
        setFrequencyInternal(targetHz, isManual = false)
        _uiState.value = _uiState.value.copy(
            peakLockStrongest = true,
            lockedPeakFrequencyHz = targetHz,
            peakDwellRemainingSec = 0,
            peakDwellPausedBySquelch = false,
            sentinelStatusText = String.format(java.util.Locale.US, "已锁定最强峰 %.3f MHz", targetHz / 1_000_000.0)
        )
        emitLog("[寻峰] 已锁定最强峰：%.3f MHz".format(java.util.Locale.US, targetHz / 1_000_000.0))
        return true
    }

    internal fun startPeakDwell(targetHz: Long, nowMs: Long = clock()) {
        val dwellSec = _uiState.value.peakDwellSeconds.coerceIn(
            AppSettingsStore.MIN_PEAK_DWELL_SECONDS,
            AppSettingsStore.MAX_PEAK_DWELL_SECONDS
        )
        if (dwellSec <= 0) {
            clearPeakDwellState()
            if (_uiState.value.peakDwellRemainingSec != 0 || _uiState.value.peakDwellPausedBySquelch) {
                _uiState.value = _uiState.value.copy(
                    peakDwellRemainingSec = 0,
                    peakDwellPausedBySquelch = false
                )
            }
            return
        }
        peakDwellActive = true
        peakDwellRemainingMs = dwellSec * 1_000L
        peakDwellLastTickMs = nowMs
        peakDwellTargetHz = targetHz
        val paused = _uiState.value.sentinelSquelchHolding
        _uiState.value = _uiState.value.copy(
            peakDwellRemainingSec = dwellSec,
            peakDwellPausedBySquelch = paused,
            sentinelStatusText = formatDwellStatus(targetHz, dwellSec, paused)
        )
    }

    internal fun clearPeakDwellState() {
        peakDwellActive = false
        peakDwellRemainingMs = 0L
        peakDwellLastTickMs = 0L
        peakDwellTargetHz = null
    }

    /**
     * 推进「切峰停留时长」倒计时（静噪打开时自动暂停，静噪闭合后继续计时）。
     * 返回 true 表示当前仍处于停留期内，应抑制自动跳频。
     */
    internal fun advancePeakDwell(nowMs: Long = clock()): Boolean {
        if (!peakDwellActive) return false
        val s = _uiState.value
        val dt = (nowMs - peakDwellLastTickMs).coerceAtLeast(0L)
        peakDwellLastTickMs = nowMs
        if (s.sentinelSquelchHolding) {
            val remSec = ((peakDwellRemainingMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
            val tgt = peakDwellTargetHz ?: s.frequencyHz ?: 0L
            if (!s.peakDwellPausedBySquelch || s.peakDwellRemainingSec != remSec) {
                _uiState.value = s.copy(
                    peakDwellRemainingSec = remSec,
                    peakDwellPausedBySquelch = true,
                    sentinelStatusText = formatDwellStatus(tgt, remSec, paused = true)
                )
            }
            return true
        }
        peakDwellRemainingMs = (peakDwellRemainingMs - dt).coerceAtLeast(0L)
        if (peakDwellRemainingMs <= 0L) {
            clearPeakDwellState()
            sentinelEngine.clearJumpCooldown()
            _uiState.value = s.copy(
                peakDwellRemainingSec = 0,
                peakDwellPausedBySquelch = false,
                sentinelStatusText = if (s.sentinelEnabled) {
                    if (s.sentinelAutoJumpEnabled) "守听中（自动跳频开）" else "仅标峰/提示（自动跳频关）"
                } else {
                    s.sentinelStatusText
                }
            )
            return false
        }
        val remSec = ((peakDwellRemainingMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
        val tgt = peakDwellTargetHz ?: s.frequencyHz ?: 0L
        if (s.peakDwellRemainingSec != remSec || s.peakDwellPausedBySquelch) {
            _uiState.value = s.copy(
                peakDwellRemainingSec = remSec,
                peakDwellPausedBySquelch = false,
                sentinelStatusText = formatDwellStatus(tgt, remSec, paused = false)
            )
        }
        return true
    }

    private fun formatDwellStatus(targetHz: Long, remSec: Int, paused: Boolean): String {
        val mhz = String.format(java.util.Locale.US, "%.3f MHz", targetHz / 1_000_000.0)
        return if (paused) "停留 ${remSec}s（静噪中暂停）· $mhz" else "停留 ${remSec}s · $mhz"
    }

    fun jumpToMaxPeak(): Boolean {
        val now = clock()
        if (now - lastManualPeakOpMs < MANUAL_PEAK_DEBOUNCE_MS) return false
        lastManualPeakOpMs = now
        val s = _uiState.value
        if (s.linkState != LinkState.READY || !s.capabilities.scope) {
            onLearnFeedback?.invoke("当前链路不支持频谱寻峰")
            return false
        }
        ensureScrollFForPeakOrSentinelIfNeeded()
        val best = _uiState.value.spectrumPeaks.firstOrNull {
            !sentinelEngine.ignoreList.isIgnored(it.frequencyHz, now)
        }
        if (best == null) {
            emitLog("[寻峰] 当前频谱暂无有效信号峰")
            onLearnFeedback?.invoke("暂无可用频谱峰")
            return false
        }
        val targetHz = best.frequencyHz
        setFrequencyInternal(targetHz, isManual = false)
        startPeakDwell(targetHz, now)
        emitLog("[寻峰] 跳至最强峰：%.3f MHz".format(java.util.Locale.US, targetHz / 1_000_000.0))
        return true
    }

    fun jumpToNextPeak(): Boolean {
        val now = clock()
        if (now - lastManualPeakOpMs < MANUAL_PEAK_DEBOUNCE_MS) return false
        lastManualPeakOpMs = now
        val s = _uiState.value
        if (s.linkState != LinkState.READY || !s.capabilities.scope) {
            onLearnFeedback?.invoke("当前链路不支持频谱寻峰")
            return false
        }
        ensureScrollFForPeakOrSentinelIfNeeded()
        val peaks = _uiState.value.spectrumPeaks.filter {
            !sentinelEngine.ignoreList.isIgnored(it.frequencyHz, now)
        }
        if (peaks.isEmpty()) {
            emitLog("[寻峰] 当前频谱暂无有效信号峰")
            onLearnFeedback?.invoke("暂无可用频谱峰")
            return false
        }
        val profile = SpectrumPeakDetector.modeProfile(s.mode)
        val cur = s.frequencyHz ?: 0L
        val tol = profile.excludeVfoRadiusHz
        val sortedByFreq = peaks.sortedBy { it.frequencyHz }
        val next = sortedByFreq.firstOrNull { it.frequencyHz > cur + tol } ?: sortedByFreq.first()
        val targetHz = next.frequencyHz
        if (s.peakLockStrongest) {
            _uiState.value = _uiState.value.copy(peakLockStrongest = false, lockedPeakFrequencyHz = null)
        }
        setFrequencyInternal(targetHz, isManual = false)
        startPeakDwell(targetHz, now)
        val dwellNote = if (_uiState.value.peakDwellSeconds > 0) "（停留 ${_uiState.value.peakDwellSeconds}s）" else ""
        emitLog("[寻峰] 切换下一峰：%.3f MHz$dwellNote".format(java.util.Locale.US, targetHz / 1_000_000.0))
        return true
    }

    fun ignoreCurrentPeak(): Boolean {
        val now = clock()
        if (now - lastManualPeakOpMs < MANUAL_PEAK_DEBOUNCE_MS) return false
        lastManualPeakOpMs = now
        val s = _uiState.value
        val tol = SpectrumPeakDetector.modeBandwidthHalfHz(s.mode)
        val curFreq = s.frequencyHz?.let { SpectrumPeakDetector.quantizeFreqHz(it) }
        val matchedPeak = if (curFreq != null) {
            s.spectrumPeaks.firstOrNull { kotlin.math.abs(it.frequencyHz - curFreq) <= tol }
        } else {
            null
        } ?: s.spectrumPeaks.firstOrNull { !sentinelEngine.ignoreList.isIgnored(it.frequencyHz, now) }

        if (curFreq == null && matchedPeak == null) {
            onLearnFeedback?.invoke("暂无可忽略的频点")
            return false
        }
        if (curFreq != null) {
            sentinelEngine.ignoreList.ignore(curFreq, now, toleranceHz = tol)
        }
        if (matchedPeak != null) {
            sentinelEngine.ignoreList.ignore(matchedPeak.frequencyHz, now, toleranceHz = tol)
        }
        val count = sentinelEngine.ignoreList.activeCount(now)
        val remSec = sentinelEngine.ignoreList.maxRemainingSec(now)
        _uiState.value = _uiState.value.copy(
            ignoredPeakCount = count,
            ignoredPeakMaxRemainingSec = remSec
        )
        val ignoredHz = matchedPeak?.frequencyHz ?: curFreq!!
        // 忽略后立即尝试跳至下一个未忽略的峰，否则给出明确反馈
        val nextPeak = s.spectrumPeaks.firstOrNull { pk ->
            !sentinelEngine.ignoreList.isIgnored(pk.frequencyHz, now) &&
                (curFreq == null || kotlin.math.abs(pk.frequencyHz - curFreq) > tol)
        }
        if (nextPeak != null && s.linkState == LinkState.READY && s.capabilities.scope) {
            val nextHz = SpectrumPeakDetector.quantizeFreqHz(nextPeak.frequencyHz)
            setFrequency(nextHz)
            val msg = "已忽略 %.3f MHz(60s)，跳至 %.3f MHz".format(
                java.util.Locale.US,
                ignoredHz / 1_000_000.0,
                nextHz / 1_000_000.0
            )
            emitLog("[寻峰] $msg")
            onLearnFeedback?.invoke(msg)
        } else {
            val msg = "已忽略 %.3f MHz(60s)，当前频谱暂无其他可用峰".format(
                java.util.Locale.US,
                ignoredHz / 1_000_000.0
            )
            emitLog("[寻峰] $msg")
            onLearnFeedback?.invoke(msg)
        }
        return true
    }

    fun clearIgnoredPeaks() {
        sentinelEngine.ignoreList.clear()
        _uiState.value = _uiState.value.copy(
            ignoredPeakCount = 0,
            ignoredPeakMaxRemainingSec = 0
        )
        emitLog("[寻峰] 已清除所有忽略频点")
        onLearnFeedback?.invoke("已清除忽略频点")
    }

    fun ignoredPeakSnapshots(): List<com.ic705.protocol.scope.IgnoredPeakSnapshot> =
        sentinelEngine.ignoreList.snapshot(clock())

    fun unignorePeak(frequencyHz: Long): Boolean {
        val now = clock()
        val removed = sentinelEngine.ignoreList.unignore(frequencyHz, now)
        val count = sentinelEngine.ignoreList.activeCount(now)
        val remSec = sentinelEngine.ignoreList.maxRemainingSec(now)
        _uiState.value = _uiState.value.copy(
            ignoredPeakCount = count,
            ignoredPeakMaxRemainingSec = remSec
        )
        if (removed) {
            val label = String.format(java.util.Locale.US, "%.3f MHz", frequencyHz / 1_000_000.0)
            emitLog("[寻峰] 已解除忽略频点：$label")
            onLearnFeedback?.invoke("已解除忽略：$label")
        }
        return removed
    }

    fun setPeakThresholdDelta(delta: Int) {
        val clamped = delta.coerceIn(
            SpectrumPeakDetector.MIN_THRESHOLD_DELTA,
            SpectrumPeakDetector.MAX_THRESHOLD_DELTA
        )
        peakDetector.thresholdDelta = clamped
        if (_uiState.value.peakThresholdDelta != clamped) {
            _uiState.value = _uiState.value.copy(peakThresholdDelta = clamped)
            onPeakThresholdDeltaChanged?.invoke(clamped)
        }
    }

    fun stepPeakThresholdDelta(step: Int) {
        setPeakThresholdDelta(_uiState.value.peakThresholdDelta + step)
    }

    fun setPeakWindowStrategy(strategy: PeakWindowStrategy) {
        if (_uiState.value.peakWindowStrategy == strategy) return
        _uiState.value = _uiState.value.copy(peakWindowStrategy = strategy)
        onPeakWindowStrategyChanged?.invoke(strategy)
        if (_uiState.value.sentinelEnabled || peakWindowSessionActive) {
            activePlanAEdge4Window = null
            lastPlanAEdge4UpdateMs = 0L
            ensureScrollFForPeakOrSentinelIfNeeded(forceReapply = true)
        }
    }

    fun togglePeakWindowStrategy() {
        val next = if (_uiState.value.peakWindowStrategy == PeakWindowStrategy.PLAN_B_SCROLL_F) {
            PeakWindowStrategy.PLAN_A_FIX_EDGE_4
        } else {
            PeakWindowStrategy.PLAN_B_SCROLL_F
        }
        setPeakWindowStrategy(next)
    }

    fun setSentinelAutoJumpEnabled(enabled: Boolean) {
        sentinelEngine.autoJumpEnabled = enabled
        if (_uiState.value.sentinelAutoJumpEnabled != enabled) {
            _uiState.value = _uiState.value.copy(sentinelAutoJumpEnabled = enabled)
            onSentinelAutoJumpChanged?.invoke(enabled)
        }
    }

    fun toggleSentinel(): Boolean = setSentinelEnabled(!_uiState.value.sentinelEnabled)

    fun setSentinelEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            stopSentinelInternal("用户关闭")
            return true
        }
        val s = _uiState.value
        if (s.linkState != LinkState.READY || !s.capabilities.scope) {
            val msg = if (!s.capabilities.scope) "蓝牙 SPP 不支持频谱，无法启动自动寻峰" else "未连接电台，无法启动自动寻峰"
            emitLog("[自动寻峰] $msg")
            onLearnFeedback?.invoke(msg)
            return false
        }
        if (txController.isTransmitting) {
            emitLog("[自动寻峰] 发射中禁止启动自动寻峰")
            return false
        }
        if (s.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        if (s.deltaFScanState.status != DeltaFScanStatus.IDLE) {
            deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
        }
        if (s.swrSweepState.status == SwrSweepStatus.PREPARING || s.swrSweepState.status == SwrSweepStatus.SWEEPING) {
            swrSweepEngine.cancel()
        }
        sentinelEngine.reset()
        sentinelJumpInFlight.set(false)
        lastSentinelJumpDispatchedMs = 0L
        manualOverrideUntilMs = 0L
        sentinelEngine.autoJumpEnabled = s.sentinelAutoJumpEnabled
        sentinelEngine.squelchHolding = s.sentinelSquelchHolding
        sentinelEngine.recorderEnabled = s.sentinelAutoRecordEnabled
        ensureScrollFForPeakOrSentinelIfNeeded()
        _uiState.value = _uiState.value.copy(
            sentinelEnabled = true,
            sentinelStatusText = if (s.sentinelAutoJumpEnabled) "守听中（自动跳频开）" else "仅标峰/提示（自动跳频关）"
        )
        syncScopeSubscriptionIfNeeded()
        emitLog("[自动寻峰] 已启动（自动跳频=${if (s.sentinelAutoJumpEnabled) "开" else "关"}，自动录音=${if (s.sentinelAutoRecordEnabled) "开" else "关"}）")
        return true
    }

    fun setSentinelAutoRecordEnabled(enabled: Boolean, persist: Boolean = true) {
        val changed = _uiState.value.sentinelAutoRecordEnabled != enabled
        _uiState.value = _uiState.value.copy(sentinelAutoRecordEnabled = enabled)
        if (persist && changed) {
            onSentinelAutoRecordChanged?.invoke(enabled)
        }
        val ev = sentinelEngine.setRecorderEnabled(enabled, clock())
        if (ev != null) {
            handleSentinelRecorderEvent(ev)
        }
    }

    private fun stopSentinelInternal(reason: String) {
        if (!_uiState.value.sentinelEnabled && !sentinelAutoRecordingActive) return
        val ev = sentinelEngine.releaseManualPtt(clock())
        if (ev != null) {
            handleSentinelRecorderEvent(ev)
        }
        stopSentinelAutoRecordingIfActive()
        sentinelEngine.reset()
        sentinelJumpInFlight.set(false)
        lastSentinelJumpDispatchedMs = 0L
        manualOverrideUntilMs = 0L
        clearPeakDwellState()
        _uiState.value = _uiState.value.copy(
            sentinelEnabled = false,
            peakLockStrongest = false,
            lockedPeakFrequencyHz = null,
            peakDwellRemainingSec = 0,
            peakDwellPausedBySquelch = false,
            sentinelStatusText = "已停止（$reason）",
            spectrumPeaks = if (_uiState.value.capabilities.scope) _uiState.value.spectrumPeaks else emptyList()
        )
        restoreCachedScopeModeIfNeeded(sendToRadio = true)
        syncScopeSubscriptionIfNeeded()
        emitLog("[自动寻峰] 已停止：$reason")
    }

    internal fun syncScopeMetaFromSweep(sweep: ScopeSweep, now: Long) {
        val s = _uiState.value
        val modeChanged = s.scopeMode != sweep.mode && now - lastScopeModeCommandMs >= 400L
        val liveSpanHz = if (!sweep.outOfRange) snapScopeSpanHz(sweep.lowHz, sweep.highHz) else null
        val spanChanged = liveSpanHz != null && s.scopeSpanHz != liveSpanHz && now - lastScopeSpanCommandMs >= 400L
        if (modeChanged || spanChanged) {
            _uiState.value = s.copy(
                scopeMode = if (modeChanged) sweep.mode else s.scopeMode,
                scopeSpanHz = if (spanChanged) liveSpanHz!! else s.scopeSpanHz
            )
        }
    }

    internal fun processScopeSweepForPeaks(sweep: ScopeSweep, now: Long) {
        val s = _uiState.value
        lastPeakProcessMs = now
        advancePeakDwell(now)
        val profile = SpectrumPeakDetector.modeProfile(s.mode)
        val detectCfg = profile.toDetectConfig()
        sentinelEngine.excludeVfoRadiusHz = profile.excludeVfoRadiusHz
        val peaks = peakDetector.findPeaks(sweep, maxPeaks = 5, config = detectCfg)
        val summaries = ArrayList<SpectrumPeakSummary>(peaks.size)
        for (i in 0 until peaks.size) {
            val p = peaks[i]
            summaries += SpectrumPeakSummary(
                frequencyHz = profile.alignTuneFrequency(p.frequencyHz),
                amplitude = p.amplitude,
                rawAmplitude = p.rawAmplitude
            )
        }
        _uiState.value = _uiState.value.copy(
            spectrumPeaks = summaries,
            currentNoiseFloor = peakDetector.noiseFloor,
            ignoredPeakCount = sentinelEngine.ignoreList.activeCount(now),
            ignoredPeakMaxRemainingSec = sentinelEngine.ignoreList.maxRemainingSec(now)
        )
        if (s.sentinelEnabled) {
            handleSentinelSweep(sweep, now)
        }
    }

    internal fun setSquelchHoldingForTest(open: Boolean) {
        sentinelEngine.squelchHolding = open
        _uiState.value = _uiState.value.copy(sentinelSquelchHolding = open)
    }

    private fun handleSentinelSweep(sweep: ScopeSweep, now: Long) {
        val s = _uiState.value
        val profile = SpectrumPeakDetector.modeProfile(s.mode)
        sentinelEngine.excludeVfoRadiusHz = profile.excludeVfoRadiusHz
        val verdict = sentinelEngine.onSweep(
            sweep = sweep,
            nowMs = now,
            isTransmitting = txController.isTransmitting,
            currentVfoHz = s.frequencyHz,
            config = profile.toDetectConfig()
        )
        if (s.peakLockStrongest) {
            val lockHz = s.lockedPeakFrequencyHz ?: s.frequencyHz ?: 0L
            val lockLabel = String.format(java.util.Locale.US, "已锁定最强峰 %.3f MHz", lockHz / 1_000_000.0)
            if (s.sentinelStatusText != lockLabel) {
                _uiState.value = _uiState.value.copy(sentinelStatusText = lockLabel)
            }
            verdict.recorderEvent?.let { ev ->
                handleSentinelRecorderEvent(ev)
            }
            return
        }
        if (advancePeakDwell(now)) {
            verdict.recorderEvent?.let { ev ->
                handleSentinelRecorderEvent(ev)
            }
            return
        }
        if (now < manualOverrideUntilMs) {
            if (s.sentinelAutoJumpEnabled && s.sentinelStatusText != "手动调谐让行中…") {
                _uiState.value = _uiState.value.copy(sentinelStatusText = "手动调谐让行中…")
            }
            verdict.recorderEvent?.let { ev ->
                handleSentinelRecorderEvent(ev)
            }
            return
        }
        if (verdict.shouldJump &&
            verdict.targetHz != null &&
            s.sentinelAutoJumpEnabled &&
            !s.sentinelSquelchHolding &&
            now - lastSentinelJumpDispatchedMs >= SENTINEL_JUMP_COOLDOWN_MS &&
            sentinelJumpInFlight.compareAndSet(false, true)
        ) {
            val target = profile.alignTuneFrequency(verdict.targetHz!!)
            lastSentinelJumpDispatchedMs = now
            sentinelEngine.onAutoJumped(now)
            val active = transport
            if (active != null && active.state.value == LinkState.READY && target in 30_000L..470_000_000L) {
                val addr = targetCivAddress
                _uiState.value = _uiState.value.copy(
                    frequencyHz = target,
                    sentinelStatusText = "抓台 %.3f MHz".format(java.util.Locale.US, target / 1_000_000.0)
                )
                startPeakDwell(target, now)
                scope.launch {
                    try {
                        withTimeoutOrNull(SENTINEL_SEND_TIMEOUT_MS) {
                            active.send(CivCommands.setFrequency(target, to = addr))
                        }
                    } catch (_: Throwable) {
                        clearPeakDwellState()
                        _uiState.value = _uiState.value.copy(
                            peakDwellRemainingSec = 0,
                            peakDwellPausedBySquelch = false
                        )
                        emitLog("[自动寻峰] 跳台指令发送失败")
                    } finally {
                        sentinelJumpInFlight.set(false)
                    }
                }
            } else {
                sentinelJumpInFlight.set(false)
            }
        } else if (s.sentinelSquelchHolding && s.sentinelAutoJumpEnabled) {
            if (s.sentinelStatusText != "静噪打开·驻留收听中") {
                _uiState.value = _uiState.value.copy(sentinelStatusText = "静噪打开·驻留收听中")
            }
        } else if (s.sentinelAutoJumpEnabled && s.sentinelStatusText == "手动调谐让行中…") {
            _uiState.value = _uiState.value.copy(sentinelStatusText = "守听中（自动跳频开）")
        }
        verdict.recorderEvent?.let { ev ->
            handleSentinelRecorderEvent(ev)
        }
    }

    private fun handleSentinelRecorderEvent(ev: SpectrumSentinelEngine.RecorderEvent) {
        val engine = audioEngine ?: return
        val s = _uiState.value
        when (ev) {
            SpectrumSentinelEngine.RecorderEvent.START -> {
                if (!s.capabilities.audio || s.linkState != LinkState.READY) return
                // 严禁打断正在进行的手动录音或回放
                if (s.isQsoRecording || s.replayState != ReplayState.IDLE) {
                    emitLog("[自动寻峰录音] 当前正在手动录音或回放，跳过自动起录")
                    return
                }
                val dir = qsoRecordingsDir ?: return
                dir.mkdirs()
                val freq = s.frequencyHz ?: 0L
                val fileName = "AUTO_" + QsoWavRecorder.buildFileName(clock(), freq, s.mode.label)
                val target = File(dir, fileName)
                if (engine.startQsoRecording(target)) {
                    sentinelAutoRecordingActive = true
                    emitLog("[自动寻峰录音] 自动起录：$fileName")
                }
            }
            SpectrumSentinelEngine.RecorderEvent.STOP_SILENT,
            SpectrumSentinelEngine.RecorderEvent.STOP_MAX_SEGMENT,
            SpectrumSentinelEngine.RecorderEvent.STOP_MANUAL -> {
                stopSentinelAutoRecordingIfActive(reasonLabel = ev.name)
            }
        }
    }

    private fun stopSentinelAutoRecordingIfActive(reasonLabel: String = "STOP") {
        if (!sentinelAutoRecordingActive) return
        sentinelAutoRecordingActive = false
        val saved = audioEngine?.stopQsoRecording()
        refreshQsoRecordings()
        if (saved != null) {
            emitLog("[自动寻峰录音] 自动停录($reasonLabel)：${saved.name}")
        }
    }

    fun toggleDeltaFScan(): Boolean {
        val cur = _uiState.value.deltaFScanState
        return if (cur.status != DeltaFScanStatus.IDLE) {
            stopDeltaFScan()
            true
        } else {
            startDeltaFScan(cur.span, cur.fineStep, cur.scanResume)
        }
    }

    fun startDeltaFScan(
        span: DeltaFSpan = _uiState.value.deltaFScanState.span,
        fineStep: Boolean = _uiState.value.deltaFScanState.fineStep,
        scanResume: Boolean = _uiState.value.deltaFScanState.scanResume
    ): Boolean {
        val s = _uiState.value
        if (s.linkState != LinkState.READY) {
            emitLog("[∂F快扫] 未连接电台，无法启动")
            onLearnFeedback?.invoke("未连接电台，无法启动 ∂F 快扫")
            return false
        }
        if (txController.isTransmitting) {
            emitLog("[∂F快扫] 发射中禁止启动")
            onLearnFeedback?.invoke("发射中禁止启动 ∂F 快扫")
            return false
        }
        if (s.swrSweepState.status == SwrSweepStatus.PREPARING || s.swrSweepState.status == SwrSweepStatus.SWEEPING) {
            swrSweepEngine.cancel()
        }
        if (s.scannerState.status != ScannerStatus.IDLE) {
            scannerEngine.stop()
        }
        if (s.sentinelEnabled) {
            stopSentinelInternal("启动 ∂F 快扫")
        }
        emitLog("[∂F快扫] 启动：跨度 ${span.label}, Fine=$fineStep, Resume=$scanResume")
        return deltaFScanEngine.start(
            DeltaFScanConfig(
                span = span,
                fineStep = fineStep,
                scanResume = scanResume,
                dedupToleranceHz = SpectrumPeakDetector.modeBandwidthHalfHz(s.mode)
            )
        )
    }

    fun stopDeltaFScan() {
        deltaFScanEngine.stop(DeltaFStopReason.USER_STOP)
    }

    fun clearDeltaFHits() {
        deltaFScanEngine.clearHits()
    }

    fun saveFrequencyAsFavorite(frequencyHz: Long, rawName: String = ""): FavoriteChannel? {
        if (frequencyHz !in 30_000L..470_000_000L) return null
        val s = _uiState.value
        val trimmedName = rawName.trim().ifEmpty {
            String.format(java.util.Locale.US, "%.3f %s", frequencyHz / 1_000_000.0, s.mode.label)
        }
        val item = FavoriteChannel(
            id = java.util.UUID.randomUUID().toString(),
            name = trimmedName,
            frequencyHz = frequencyHz,
            mode = s.mode,
            filter = s.filter,
            dataMode = s.dataMode,
            duplex = s.duplexMode,
            repeaterOffsetHz = if (s.offsetHz > 0L) s.offsetHz else null,
            toneMode = s.toneMode,
            toneTenthsHz = if (s.toneMode == ToneMode.TONE || s.toneMode == ToneMode.TSQL) s.toneTenthsHz else null,
            dtcsCode = if (s.toneMode == ToneMode.DTCS) s.dtcsCode else null,
            dtcsPolarity = if (s.toneMode == ToneMode.DTCS) s.dtcsPolarity else null,
            scanEnabled = true,
            groupId = s.channelLibrary.activeGroupId
        )
        val updatedLib = s.channelLibrary.upsertChannel(item)
        persistChannelLibrary(updatedLib, clearActiveIfRemoved = false)
        emitLog("[信道库] 已存入命中频点：${item.name} (${item.frequencyHz} Hz)")
        return item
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
        if (!txController.isTransmitting && txTailPlaying) {
            abortTailPlayback()
        }
        // 边界保护 1：以 TxController 为单一真相源，仅明确判定 Idle/Aborted 且非发起过渡瞬间才自愈清槽
        if (!voiceTxStarting &&
            (state is TxState.Idle || state is TxState.Aborted) &&
            (_uiState.value.activeVoiceTxSlot != null || savedVoiceTxRestoreMode != null)
        ) {
            forceClearVoiceTxSlot()
        }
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
        private const val WIFI_LIVENESS_WATCHDOG_MS = 4_500L
        private const val RECONNECT_WIFI_CONNECT_TIMEOUT_MS = 8_000L
        private const val RECONNECT_BT_CONNECT_TIMEOUT_MS = 10_000L
        private const val TX_TAIL_HARD_TIMEOUT_MS = 2_500L
        private const val TX_TAIL_MAX_HARD_TIMEOUT_MS = 5_000L
        private const val MAX_RECENT_MDC_PACKETS = 5
        private const val POLL_TICK_MS = 120L
        private const val SLOW_POLL_INTERVAL_MS = 1_000L
        private const val BEFORE_DISCONNECT_TIMEOUT_MS = 800L
        private const val OLD_DISCONNECT_TIMEOUT_MS = 1_500L
        const val MEMORY_CHANNEL_MIN = 0
        const val MEMORY_CHANNEL_MAX = 99
        private const val PEAK_PROCESS_INTERVAL_MS = 100L
        private const val SENTINEL_JUMP_COOLDOWN_MS = 450L
        private const val MANUAL_PEAK_DEBOUNCE_MS = 200L
        private const val MANUAL_OVERRIDE_YIELD_MS = 2_000L
        private const val SENTINEL_SEND_TIMEOUT_MS = 1_500L
        private const val PLAN_A_RECENTER_THROTTLE_MS = 1_500L
        const val AUDIO_STATS_THROTTLE_MS = 350L
        const val QSO_SOFT_QUOTA_BYTES = 200L * 1024L * 1024L
        const val QSO_MIN_FREE_BYTES = 50L * 1024L * 1024L

        fun buildQsoStorageWarning(totalBytes: Long, usableFreeBytes: Long): String? = when {
            usableFreeBytes in 1L until QSO_MIN_FREE_BYTES ->
                "剩余空间仅 ${usableFreeBytes / (1024L * 1024L)} MB，请及时导出清理"
            totalBytes >= QSO_SOFT_QUOTA_BYTES ->
                "录音已占 ${String.format(java.util.Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0))}，建议导出清理"
            else -> null
        }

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

        /** 将 0x27 00 实时频谱帧边沿换算的半跨度映射到最接近的标准 SPAN 档位。 */
        fun snapScopeSpanHz(lowHz: Long, highHz: Long): Long? {
            if (highHz <= lowHz) return null
            val halfSpanHz = (highHz - lowHz) / 2L
            if (halfSpanHz <= 0L) return null
            return SCOPE_SPANS_HZ.minByOrNull { kotlin.math.abs(it - halfSpanHz) }
        }
        val CYCLE_MODES = listOf(
            Mode.LSB, Mode.USB, Mode.FM, Mode.AM, Mode.CW, Mode.RTTY, Mode.DV
        )
        val TUNING_STEPS_HZ = longArrayOf(10L, 100L, 1_000L, 5_000L, 12_500L, 25_000L)
    }
}
