package com.ic705.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.databinding.ActivityMainBinding
import com.ic705.app.edition.formatTouchPttIdleText
import com.ic705.app.edition.formatTouchPttTransmittingText
import com.ic705.app.ui.quick.QuickPeakUiState
import com.ic705.app.ui.quick.QuickReplayUiState
import com.ic705.app.ui.quick.QuickScanUiState
import com.ic705.app.ui.quick.QuickVoiceSlotItem
import com.ic705.app.ui.quick.QuickVoiceSlotsUiState
import com.ic705.audio.AndroidAudioRecordSource
import com.ic705.audio.ReplayState
import com.ic705.hardware.BatteryOptimizationHelper
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.scanner.DeltaFScanStatus
import com.ic705.protocol.scanner.ScannerStatus
import com.ic705.protocol.scope.ScopeMode
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkRttGrade
import com.ic705.protocol.transport.LinkRttSmoother
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportKind
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 阶段 6B 精简原生 XML 主界面：
 * - 顶部常驻栏：模式与连接状态、一键连接/断开、精简/完整切换、设置入口；
 * - 核心常驻区：主频率、模式/滤波/步进与底部大号 PTT；
 * - 3 个可选显隐模块（多用表 / 实时频谱与瀑布图 / 功能与电平），蓝牙模式下强制隐藏频谱与语音条目；
 * - 通过 [RadioSessionHost] 与 [SettingsActivity] 共享同一会话与日志缓存。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val editionProfile
        get() = RadioSessionHost.editionProfile
    private val coordinator: RadioSessionCoordinator
        get() = RadioSessionHost.coordinator

    private var compactMode = false
    private var draggingSeekSub: Int? = null
    private var scopeVisibleLastFrame = false
    private var isLightTheme = false
    private var isActivityVisible = false
    private var perfMonitorDesired = false
    private var lastStickyFreqBar: Boolean? = null
    private var lastAppliedModuleOrder: List<MainPanelModule>? = null
    private var lastFreqNameMode: Boolean? = null
    private var lastFreqSearchRowLayoutKey: Int = -1
    private var lastAudioVoiceRowLayoutKey: Int = -1
    private var expPerfMonitor: ExpPerfMonitor? = null
    private lateinit var channelBackupController: ChannelLibraryBackupController

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = ThemeHelper.applyActivityTheme(this)
        super.onCreate(savedInstanceState)
        channelBackupController = ChannelLibraryBackupController(this) { coordinator }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeHelper.applyViewTree(binding.root, isLightTheme)
        binding.rxMeterView.setLightTheme(isLightTheme)
        binding.txMeterView.setLightTheme(isLightTheme)
        binding.txMeterView.setTxLayoutPolicy(
            maxTxMeters = editionProfile.layoutPolicy.txMeterMaxCount,
            twoColumnGridFor3Plus = editionProfile.layoutPolicy.useTwoColumnTxMeterGrid
        )
        applyScopeControlsWeight()
        editionProfile.layoutPolicy.applyWindowInsets(this, binding.root)

        RadioSessionHost.ensureInitialized(this)
        ensurePermissions()
        coordinator.setRecordAudioPermission(hasRecordAudioPermission())

        if (ExpPerfParser.isExpPackageName(packageName)) {
            expPerfMonitor = ExpPerfMonitor(applicationContext) { line ->
                ThemeHelper.applyTextIfChanged(binding.expPerfText, line)
            }
        }

        setupListeners()
        observeCoordinator()
        scheduleFirstLaunchBatteryWhitelistPrompt()
    }

    private fun scheduleFirstLaunchBatteryWhitelistPrompt() {
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            val store = AppSettingsStore.fromContext(this)
            val alreadyIgnored = try {
                BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
            } catch (_: Throwable) {
                false
            }
            if (!store.consumeFirstLaunchBatteryWhitelistPrompt(alreadyIgnored)) return@post
            try {
                startActivity(BatteryOptimizationHelper.buildRequestIntent(this))
            } catch (_: Throwable) {
                // 无对应系统设置页或精简 ROM 拦截时静默降级，避免影响首次启动
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityVisible = true
        coordinator.setUiForeground(true)
        syncExpPerfMonitor()
    }

    override fun onResume() {
        super.onResume()
        if (ThemeHelper.isLightTheme(this) != isLightTheme) {
            recreate()
            return
        }
        RadioSessionHost.refreshEnvironment(this)
        coordinator.setRecordAudioPermission(hasRecordAudioPermission())
    }

    override fun onStop() {
        isActivityVisible = false
        syncExpPerfMonitor()
        coordinator.setUiForeground(false)
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            val mapped = PttKeyEvent(
                keyCode = event.keyCode,
                keyName = KeyEvent.keyCodeToString(event.keyCode),
                isDown = event.action == KeyEvent.ACTION_DOWN,
                repeatCount = event.repeatCount,
                path = PttKeyPath.FOREGROUND_KEY
            )
            if (coordinator.onHardwareKeyEvent(mapped)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        expPerfMonitor?.release()
        expPerfMonitor = null
        if (isFinishing && !isChangingConfigurations) {
            coordinator.release()
        }
        super.onDestroy()
    }

    private fun syncExpPerfMonitor() {
        val monitor = expPerfMonitor ?: return
        if (isActivityVisible && perfMonitorDesired) {
            monitor.start()
        } else {
            monitor.stop()
        }
    }

    // ---------------- 权限 ----------------

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        return permissions.toTypedArray()
    }

    private fun ensurePermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        coordinator.setRecordAudioPermission(hasRecordAudioPermission())
        if (coordinator.uiState.value.linkState == LinkState.READY && hasRecordAudioPermission()) {
            RadioSessionHost.startKeepAliveService(this)
        }
        if (requestCode == REQUEST_PERMISSIONS && grantResults.any { it != PackageManager.PERMISSION_GRANTED }) {
            toast(getString(R.string.permission_needed))
        }
    }

    // ---------------- 事件绑定 ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        binding.quickConnectButton.setOnClickListener {
            val linkState = coordinator.uiState.value.linkState
            if (linkState == LinkState.DISCONNECTED || linkState == LinkState.FAILED) {
                val granted = hasRecordAudioPermission()
                coordinator.setRecordAudioPermission(granted)
                if (!granted) ensurePermissions()
                binding.spectrumView.clear()
                if (!RadioSessionHost.quickToggleConnection(this)) {
                    toast("请先在设置中完成连接配置")
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
            } else {
                RadioSessionHost.quickToggleConnection(this)
            }
        }

        binding.toggleCompactButton.setOnClickListener {
            compactMode = !compactMode
            binding.compactPanel.visibility = if (compactMode) View.VISIBLE else View.GONE
            binding.coreFreqCard.visibility = if (compactMode) View.GONE else View.VISIBLE
            binding.fullPanel.visibility = if (compactMode) View.GONE else View.VISIBLE
            binding.toggleCompactButton.text =
                getString(if (compactMode) R.string.btn_full_mode else R.string.btn_compact_mode)
        }

        binding.quickScanCard.onToggleDfScan = {
            if (coordinator.uiState.value.deltaFScanState.status != DeltaFScanStatus.IDLE) {
                coordinator.stopDeltaFScan()
            } else {
                coordinator.toggleDeltaFScan()
            }
        }
        binding.quickScanCard.onToggleFavScan = { coordinator.toggleFavoriteScan() }
        binding.quickScanCard.onOpenSettings = {
            DeltaFScanDialog.show(
                this,
                coordinator,
                isLightTheme,
                DeltaFScanDialog.DialogMode.PEAK_SENTINEL_ONLY,
                DeltaFScanDialog.ScanHubTab.CHANNEL_SCAN
            )
        }

        binding.quickPeakCard.onToggleSentinel = { coordinator.toggleSentinel() }
        binding.quickPeakCard.onToggleAutoJump = {
            coordinator.setSentinelAutoJumpEnabled(!coordinator.uiState.value.sentinelAutoJumpEnabled)
        }
        binding.quickPeakCard.onToggleLockStrongest = { coordinator.toggleLockStrongestPeak() }
        binding.quickPeakCard.onJumpMax = { coordinator.jumpToMaxPeak() }
        binding.quickPeakCard.onJumpNext = { coordinator.jumpToNextPeak() }
        binding.quickPeakCard.onIgnorePeak = { coordinator.ignoreCurrentPeak() }

        binding.quickReplayCard.onToggleReplay = {
            if (coordinator.uiState.value.replayState != ReplayState.IDLE) {
                coordinator.stopAudioReplay()
            } else {
                coordinator.replayRecentSeconds(30)
            }
        }
        binding.quickReplayCard.onToggleRecord = { coordinator.toggleQsoRecording() }
        binding.quickReplayCard.onOpenReplayPage = {
            VoiceReplayDialog.show(this, coordinator, isLightTheme)
        }

        binding.quickVoiceSlotsCard.onSlotClick = { slotIndex ->
            coordinator.triggerVoiceTxSlot(slotIndex)
        }

        binding.featureSettingsButton.setOnClickListener {
            startActivity(Intent(this, FeatureSettingsActivity::class.java))
        }

        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.frequencyText.setOnClickListener { showFrequencyDialog() }
        binding.freqInputButton.setOnClickListener { showFrequencyDialog() }

        binding.stepDownButton.setOnClickListener {
            coordinator.stepFrequency(-coordinator.uiState.value.tuningStepHz)
        }
        binding.stepUpButton.setOnClickListener {
            coordinator.stepFrequency(coordinator.uiState.value.tuningStepHz)
        }
        binding.stepDownBigButton.setOnClickListener {
            coordinator.stepFrequency(-coordinator.uiState.value.tuningStepHz * 10L)
        }
        binding.stepUpBigButton.setOnClickListener {
            coordinator.stepFrequency(coordinator.uiState.value.tuningStepHz * 10L)
        }
        binding.stepSelectButton.setOnClickListener { showStepDialog() }
        binding.memoPrevChannelButton.setOnClickListener {
            if (coordinator.uiState.value.isAppChannelMode) {
                coordinator.stepAppChannel(-1)
            } else {
                coordinator.stepMemoryChannel(-1)
            }
        }
        binding.memoNextChannelButton.setOnClickListener {
            if (coordinator.uiState.value.isAppChannelMode) {
                coordinator.stepAppChannel(1)
            } else {
                coordinator.stepMemoryChannel(1)
            }
        }
        binding.appChannelQuickButton.setOnClickListener {
            coordinator.toggleAppChannelMode()
        }
        binding.appChannelQuickButton.setOnLongClickListener {
            ChannelLibraryDialog.show(
                this,
                coordinator,
                isLightTheme,
                onBackupClick = { channelBackupController.showBackupDialog() }
            )
            true
        }
        binding.appChannelBannerText.setOnClickListener {
            if (coordinator.uiState.value.isAppChannelMode) {
                coordinator.toggleAppChannelPrimaryDisplay()
            }
        }

        binding.modeCycleButton.setOnClickListener { showModeDialog() }
        binding.filterCycleButton.setOnClickListener {
            val s = coordinator.uiState.value
            val next = when (s.filter) {
                FilterSlot.FIL1 -> FilterSlot.FIL2
                FilterSlot.FIL2 -> FilterSlot.FIL3
                FilterSlot.FIL3 -> FilterSlot.FIL1
            }
            coordinator.setMode(s.mode, data = s.dataMode, filter = next)
        }
        binding.vfoButton.setOnClickListener {
            if (coordinator.uiState.value.memoryMode) return@setOnClickListener
            coordinator.selectVfo(!coordinator.uiState.value.vfoA)
        }
        binding.splitButton.setOnClickListener {
            if (coordinator.uiState.value.memoryMode) return@setOnClickListener
            coordinator.toggleSplit()
        }

        binding.scopeToggleButton.setOnClickListener { coordinator.toggleScopeEnabled() }
        binding.scopeModeButton.setOnClickListener { coordinator.toggleScopeMode() }
        binding.scopeSpanButton.setOnClickListener { coordinator.cycleScopeSpan() }
        binding.spectrumView.onTuneFrequency = { hz -> coordinator.setFrequency(hz) }

        binding.preampButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_PREAMP) }
        binding.nbButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_NB) }
        binding.nrButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_NR) }
        binding.anfButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_ANF) }
        binding.compButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_COMP) }
        binding.attButton.setOnClickListener { coordinator.cycleAttenuator() }
        binding.agcButton.setOnClickListener { coordinator.cycleAgcMode() }
        binding.voxButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_VOX) }
        binding.moniButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_MONITOR) }
        binding.lockButton.setOnClickListener { coordinator.toggleFunction(CivCommands.FUNC_DIAL_LOCK) }
        binding.vfoMemoryToggleButton.setOnClickListener {
            coordinator.setMemoryMode(!coordinator.uiState.value.memoryMode)
        }

        bindSeekBar(binding.afSeekBar, CivCommands.LEVEL_AF)
        bindSeekBar(binding.rfSeekBar, CivCommands.LEVEL_RF)
        bindSeekBar(binding.sqlSeekBar, CivCommands.LEVEL_SQL)
        bindSeekBar(binding.pwrSeekBar, CivCommands.LEVEL_RF_POWER)

        binding.offAlarmAckButton.setOnClickListener { coordinator.acknowledgeOffAlarm() }
        binding.pttButton.setOnTouchListener { _, event ->
            val s = coordinator.uiState.value
            val touchToggle = editionProfile.pttKeyPolicy.supportsTouchPttToggleMode && s.touchPttToggleMode
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (touchToggle && s.txState !is TxState.Idle) {
                        coordinator.onPttReleased()
                        return@setOnTouchListener true
                    }
                    if (s.capabilities.audio &&
                        s.txAudioSourceMode != com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE &&
                        !hasRecordAudioPermission()
                    ) {
                        coordinator.setRecordAudioPermission(false)
                        toast("缺少麦克风权限，无法发送语音")
                        ensurePermissions()
                        return@setOnTouchListener true
                    }
                    coordinator.onPttPressed()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!touchToggle) {
                        coordinator.onPttReleased()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun bindSeekBar(seekBar: SeekBar, levelSub: Int) {
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    updateLevelLabel(levelSub, progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                draggingSeekSub = levelSub
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val value = sb?.progress ?: return
                draggingSeekSub = null
                coordinator.setLevel(levelSub, value)
            }
        })
    }

    // ---------------- 状态观测与渲染 ----------------

    private fun observeCoordinator() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coordinator.uiState.collect { renderState(it) }
                }
                launch {
                    coordinator.sweeps.collect { sweep ->
                        val s = coordinator.uiState.value
                        if (s.capabilities.scope && s.showScope && s.scopeEnabled) {
                            val hz = s.frequencyHz ?: sweep.centerHz
                            binding.spectrumView.updateSweep(sweep, hz)
                        }
                    }
                }
                launch {
                    LinkKeepAliveService.startupError.collect { err ->
                        if (err != null) {
                            binding.keepAliveWarningText.text = err
                            binding.keepAliveWarningText.visibility = View.VISIBLE
                        } else {
                            binding.keepAliveWarningText.visibility = View.GONE
                        }
                    }
                }
                launch {
                    RadioSessionHost.toastEvents.collect { msg ->
                        toast(msg)
                    }
                }
                launch {
                    coordinator.openFavoritesEvents.collect {
                        ChannelLibraryDialog.show(
                            this@MainActivity,
                            coordinator,
                            isLightTheme,
                            onBackupClick = { channelBackupController.showBackupDialog() }
                        )
                    }
                }
            }
        }
    }

    private fun renderState(s: RadioUiState) {
        binding.spectrumView.setPerformanceConfig(s.lowPerformanceMode, s.scopeFps)
        binding.rxMeterView.setLowPerformanceMode(s.lowPerformanceMode)
        binding.txMeterView.setLowPerformanceMode(s.lowPerformanceMode)

        val statusLabel = if (s.linkState == LinkState.RECONNECTING && !s.reconnectStatusText.isNullOrBlank()) {
            s.reconnectStatusText
        } else {
            describe(s.linkState)
        }
        ThemeHelper.applyTextIfChanged(binding.statusText, statusLabel)
        val statusColorRes = when (s.linkState) {
            LinkState.READY -> if (isLightTheme) R.color.ic705_light_connected_green else R.color.ic705_connected_green
            LinkState.FAILED -> R.color.ic705_danger
            LinkState.DISCOVERING,
            LinkState.AUTHENTICATING,
            LinkState.RECONNECTING -> R.color.ic705_warn
            LinkState.DISCONNECTED -> if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        }
        ThemeHelper.applyTextColorIfChanged(binding.statusText, statusColorRes)
        val rttMs = s.linkRttMs
        if (s.linkState == LinkState.READY && s.transportKind == TransportKind.WIFI_UDP && rttMs != null) {
            ThemeHelper.applyTextIfChanged(binding.linkRttText, "${rttMs}ms")
            val rttColorRes = when (LinkRttSmoother.gradeOf(rttMs)) {
                LinkRttGrade.GOOD -> if (isLightTheme) R.color.ic705_light_connected_green else R.color.ic705_connected_green
                LinkRttGrade.WARN -> if (isLightTheme) R.color.ic705_light_rtt_warn else R.color.ic705_rtt_warn
                LinkRttGrade.BAD -> R.color.ic705_danger
            }
            ThemeHelper.applyTextColorIfChanged(binding.linkRttText, rttColorRes)
            ThemeHelper.applyVisibilityIfChanged(binding.linkRttText, View.VISIBLE)
        } else {
            ThemeHelper.applyVisibilityIfChanged(binding.linkRttText, View.GONE)
        }
        val activeKind = s.transportKind ?: s.lastTransportKind
        val addrTag = "CI-V 0x%02X".format(s.radioCivAddress)
        val linkCapLabel = when (s.transportKind) {
            TransportKind.WIFI_UDP -> "Wi-Fi UDP（控制 / 仪表 / 频谱 | $addrTag）"
            TransportKind.BLUETOOTH_SPP -> if (editionProfile.supportsBluetoothVoice) {
                "蓝牙 SPP+HFP（控制 / 仪表 / HFP语音 | $addrTag）"
            } else {
                "蓝牙 SPP（仅控制与仪表 | $addrTag）"
            }
            null -> when (s.lastTransportKind) {
                TransportKind.WIFI_UDP -> "未连接（上次: Wi-Fi | $addrTag）"
                TransportKind.BLUETOOTH_SPP -> if (editionProfile.supportsBluetoothVoice) {
                    "未连接（上次: 蓝牙 SPP+HFP | $addrTag）"
                } else {
                    "未连接（上次: 蓝牙仅控制 | $addrTag）"
                }
            }
        }
        ThemeHelper.applyTextIfChanged(binding.linkCapText, linkCapLabel)

        val mdcPkt = s.lastMdc1200Packet
        if (mdcPkt != null) {
            binding.mdc1200StatusText.visibility = View.VISIBLE
            val badge = mdcPkt.formatBadge()
            val extra = if (s.recentMdc1200Packets.size > 1) {
                "  |  最近: " + s.recentMdc1200Packets.drop(1).take(3).joinToString(", ") { it.unitIdHex }
            } else {
                ""
            }
            ThemeHelper.applyTextIfChanged(binding.mdc1200StatusText, badge + extra)
        } else {
            binding.mdc1200StatusText.visibility = View.GONE
        }

        val disconnected = s.linkState == LinkState.DISCONNECTED || s.linkState == LinkState.FAILED
        ThemeHelper.applyTextIfChanged(
            binding.quickConnectButton,
            if (disconnected) {
                if (activeKind == TransportKind.BLUETOOTH_SPP) "连蓝牙" else "连Wi-Fi"
            } else {
                "断开"
            }
        )
        styleToggle(binding.quickConnectButton, false)

        val freqText = s.frequencyHz?.let { formatFrequency(it) } ?: getString(R.string.frequency_placeholder)
        val appChForFreq = s.activeAppChannel
        val isChannelNamePrimary = appChForFreq != null &&
            s.appChannelPrimaryDisplay == AppChannelPrimaryDisplay.CHANNEL_NAME
        val primaryDisplayText = if (appChForFreq != null) {
            val grpName = s.activeAppGroup?.name ?: com.ic705.protocol.favorites.ChannelGroup.DEFAULT_GROUP_NAME
            val extraTag = buildString {
                if (appChForFreq.duplex != com.ic705.protocol.civ.DuplexMode.SIMPLEX) {
                    append(" · ").append(appChForFreq.duplex.label)
                }
                if (appChForFreq.toneMode != com.ic705.protocol.civ.ToneMode.OFF) {
                    append(" ").append(appChForFreq.toneMode.label)
                }
            }
            AppChannelPrimaryDisplay.formatDisplay(
                groupName = grpName,
                channelName = appChForFreq.name,
                formattedFreq = freqText,
                extraTag = extraTag,
                mode = s.appChannelPrimaryDisplay
            ).first
        } else {
            freqText
        }
        if (lastFreqNameMode != isChannelNamePrimary) {
            lastFreqNameMode = isChannelNamePrimary
            binding.frequencyText.typeface = if (isChannelNamePrimary) {
                android.graphics.Typeface.DEFAULT_BOLD
            } else {
                android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            }
        }
        ThemeHelper.applyTextIfChanged(binding.frequencyText, primaryDisplayText)
        if (compactMode) {
            ThemeHelper.applyTextIfChanged(binding.compactFreqText, primaryDisplayText)
        }
        if (s.frequencyHz != null && s.capabilities.scope && s.showScope) {
            binding.spectrumView.updateTunedFrequency(s.frequencyHz)
            binding.spectrumView.updatePeaks(s.spectrumPeaks)
            binding.spectrumView.updateThresholdLine(
                noiseFloor = s.currentNoiseFloor,
                delta = s.peakThresholdDelta,
                visible = s.scopeEnabled
            )
        }

        val stepText = formatStep(s.tuningStepHz)
        ThemeHelper.applyTextIfChanged(binding.stepSelectButton, "步进 $stepText")
        ThemeHelper.applyTextIfChanged(binding.stepDownButton, "-$stepText")
        ThemeHelper.applyTextIfChanged(binding.stepUpButton, "+$stepText")
        val bigStepText = formatStep(s.tuningStepHz * 10L)
        ThemeHelper.applyTextIfChanged(binding.stepDownBigButton, "-$bigStepText")
        ThemeHelper.applyTextIfChanged(binding.stepUpBigButton, "+$bigStepText")

        ThemeHelper.applyTextIfChanged(binding.modeCycleButton, s.mode.label)
        styleToggle(binding.modeCycleButton, true)
        ThemeHelper.applyTextIfChanged(binding.filterCycleButton, s.filter.name)
        styleToggle(binding.filterCycleButton, false)
        ThemeHelper.applyTextIfChanged(binding.vfoButton, if (s.vfoA) "VFO A" else "VFO B")
        styleToggle(binding.vfoButton, false)
        binding.vfoButton.isEnabled = !s.memoryMode
        binding.vfoButton.alpha = if (s.memoryMode) 0.38f else 1.0f
        styleToggle(binding.splitButton, !s.memoryMode && s.split)
        binding.splitButton.isEnabled = !s.memoryMode
        binding.splitButton.alpha = if (s.memoryMode) 0.38f else 1.0f

        val transmitting = s.txState is TxState.Transmitting
        ThemeHelper.applyBackgroundResourceIfChanged(
            binding.txStatusBadge,
            when {
                transmitting && isLightTheme -> R.drawable.bg_light_tx_badge
                transmitting -> R.drawable.bg_tx_badge
                isLightTheme -> R.drawable.bg_light_btn_normal
                else -> R.drawable.bg_tx_badge_idle
            }
        )
        ThemeHelper.applyTextColorIfChanged(
            binding.txStatusBadge,
            when {
                transmitting -> R.color.ic705_danger
                isLightTheme -> R.color.ic705_light_text_muted
                else -> R.color.ic705_badge_inactive_text
            }
        )
        ThemeHelper.applyBackgroundResourceIfChanged(
            binding.rxStatusBadge,
            when {
                !transmitting && isLightTheme -> R.drawable.bg_light_rx_badge
                !transmitting -> R.drawable.bg_rx_badge
                isLightTheme -> R.drawable.bg_light_btn_normal
                else -> R.drawable.bg_rx_badge_idle
            }
        )
        ThemeHelper.applyTextColorIfChanged(
            binding.rxStatusBadge,
            when {
                !transmitting && isLightTheme -> R.color.ic705_light_cyan_dark
                !transmitting -> R.color.ic705_cyan_glow
                isLightTheme -> R.color.ic705_light_text_muted
                else -> R.color.ic705_badge_inactive_text
            }
        )

        if (compactMode) {
            ThemeHelper.applyTextIfChanged(
                binding.compactModeText,
                buildString {
                    append(if (transmitting) "TX" else "RX").append("  ")
                    append(s.mode.label)
                    if (s.dataMode) append("-D")
                    append("  ").append(s.filter.name)
                    append("  ").append(if (s.vfoA) "VFO-A" else "VFO-B")
                    if (s.split) append("  SPLIT")
                }
            )
        }

        // 3 个可选模块显隐 + 蓝牙硬约束（蓝牙强制隐藏频谱与语音）
        ThemeHelper.applyVisibilityIfChanged(binding.meterCard, if (s.showMeters) View.VISIBLE else View.GONE)
        val showScopeNow = s.capabilities.scope && s.showScope
        ThemeHelper.applyVisibilityIfChanged(binding.scopeCard, if (showScopeNow) View.VISIBLE else View.GONE)
        if (scopeVisibleLastFrame && !showScopeNow) {
            binding.spectrumView.clear()
        }
        scopeVisibleLastFrame = showScopeNow
        ThemeHelper.applyVisibilityIfChanged(binding.controlsCard, if (s.showFunctionsAndLevels) View.VISIBLE else View.GONE)

        if (s.showMainStatusBar && s.capabilities.audio && s.linkState == LinkState.READY) {
            val st = s.audioStats
            ThemeHelper.applyTextIfChanged(
                binding.modInputHintText,
                "MOD=WLAN(${AndroidAudioRecordSource.selectedProfile.name}) | 收=${st.rxFrames} 发=${st.txFrames}(错=${st.txFailedFrames}) 麦=${st.micPeak} 丢=${st.droppedOldFrames} 欠载=${st.underrunCount}"
            )
            ThemeHelper.applyVisibilityIfChanged(binding.audioBar, View.VISIBLE)
        } else {
            ThemeHelper.applyVisibilityIfChanged(binding.audioBar, View.GONE)
        }

        val audioWarn = when {
            s.audioError != null -> s.audioError
            s.capabilities.audio &&
                s.txAudioSourceMode != com.ic705.audio.TxAudioSourceKind.LOCAL_AUDIO_FILE &&
                !s.hasRecordAudioPermission -> "缺少麦克风权限，无法发送语音"
            else -> null
        }
        if (audioWarn != null) {
            ThemeHelper.applyTextIfChanged(binding.audioWarningText, audioWarn)
            ThemeHelper.applyVisibilityIfChanged(binding.audioWarningText, View.VISIBLE)
        } else {
            ThemeHelper.applyVisibilityIfChanged(binding.audioWarningText, View.GONE)
        }

        if (lastStickyFreqBar != s.stickyFreqBar) {
            lastStickyFreqBar = s.stickyFreqBar
            val card = binding.coreFreqCard
            val curParent = card.parent as? android.view.ViewGroup
            val targetParent = if (s.stickyFreqBar) binding.mainRootContainer else binding.fullPanelContent
            if (curParent !== targetParent) {
                curParent?.removeView(card)
                val insertIndex = if (s.stickyFreqBar) {
                    binding.mainRootContainer.indexOfChild(binding.fullPanel).coerceAtLeast(0)
                } else {
                    0
                }
                targetParent.addView(card, insertIndex)
            }
        }
        applyMainModuleOrder(s.mainModuleOrder)

        val expPerfVisible = ExpPerfParser.isExpPackageName(packageName) && s.showExpPerfMonitor
        if (perfMonitorDesired != expPerfVisible) {
            perfMonitorDesired = expPerfVisible
            syncExpPerfMonitor()
        }
        if (s.showMainStatusBar) {
            ThemeHelper.applyTextIfChanged(
                binding.hardwareStatusText,
                editionProfile.pttKeyPolicy.formatMainHardwareStatus(
                    activePathLabel = s.activePttPathLabel,
                    rxMuted = s.rxMuted,
                    wakeLockHeld = s.wakeLockHeld,
                    primaryPtt = s.primaryPtt
                )
            )
            ThemeHelper.applyVisibilityIfChanged(binding.hardwareStatusText, View.VISIBLE)
        } else {
            ThemeHelper.applyVisibilityIfChanged(binding.hardwareStatusText, View.GONE)
        }
        ThemeHelper.applyVisibilityIfChanged(binding.expPerfText, if (expPerfVisible) View.VISIBLE else View.GONE)
        ThemeHelper.applyVisibilityIfChanged(
            binding.hardwareBar,
            if (s.showMainStatusBar || expPerfVisible) View.VISIBLE else View.GONE
        )

        lastFreqSearchRowLayoutKey = syncPairedQuickRow(
            container = binding.quickFreqSearchRow,
            leftCard = binding.quickScanCard,
            rightCard = binding.quickPeakCard,
            showLeft = s.showQuickScan,
            showRight = s.showQuickPeak,
            lastKey = lastFreqSearchRowLayoutKey
        )
        lastAudioVoiceRowLayoutKey = syncPairedQuickRow(
            container = binding.quickAudioVoiceRow,
            leftCard = binding.quickReplayCard,
            rightCard = binding.quickVoiceSlotsCard,
            showLeft = s.showQuickReplay,
            showRight = s.showQuickVoiceSlots,
            lastKey = lastAudioVoiceRowLayoutKey
        )
        ThemeHelper.applyVisibilityIfChanged(binding.quickScanCard, if (s.showQuickScan) View.VISIBLE else View.GONE)
        if (s.showQuickScan) {
            val df = s.deltaFScanState
            val dfRunning = df.status != DeltaFScanStatus.IDLE
            val favRunning = s.scannerState.status != ScannerStatus.IDLE
            val favStopReason = s.scannerState.stopReason
            val scanSummary = when {
                dfRunning -> "SCAN · ∂F"
                favRunning -> "SCAN · FAV"
                favStopReason == com.ic705.protocol.scanner.ScannerStopReason.MANUAL_FREQ_CHANGE -> "SCAN · 已停(改频)"
                favStopReason == com.ic705.protocol.scanner.ScannerStopReason.PTT_PRESSED -> "SCAN · 已停(PTT)"
                favStopReason == com.ic705.protocol.scanner.ScannerStopReason.LINK_LOST -> "SCAN · 已停(断链)"
                favStopReason == com.ic705.protocol.scanner.ScannerStopReason.TUNE_FAILED -> "SCAN · 已停(失败)"
                df.hits.isNotEmpty() -> "SCAN · 命中 ${df.hits.size}"
                else -> "SCAN"
            }
            binding.quickScanCard.render(
                QuickScanUiState(
                    dfRunning = dfRunning,
                    favScanRunning = favRunning,
                    statusSummary = scanSummary,
                    favoriteCount = s.favorites.size
                ),
                isLightTheme
            )
        }

        ThemeHelper.applyVisibilityIfChanged(binding.quickPeakCard, if (s.showQuickPeak) View.VISIBLE else View.GONE)
        if (s.showQuickPeak) {
            val topPeak = s.spectrumPeaks.firstOrNull()
            val peakSummary = when {
                s.peakLockStrongest && s.lockedPeakFrequencyHz != null ->
                    "锁峰 · %.3f MHz".format(java.util.Locale.US, s.lockedPeakFrequencyHz / 1_000_000.0)
                s.peakDwellRemainingSec > 0 ->
                    "驻留 %ds%s".format(
                        java.util.Locale.US,
                        s.peakDwellRemainingSec,
                        if (s.peakDwellPausedBySquelch) "(暂)" else ""
                    )
                topPeak != null ->
                    "PEAK · %.3f MHz".format(java.util.Locale.US, topPeak.frequencyHz / 1_000_000.0)
                else -> "PEAK"
            }
            binding.quickPeakCard.render(
                QuickPeakUiState(
                    scopeSupported = s.capabilities.scope,
                    sentinelEnabled = s.sentinelEnabled,
                    autoJumpEnabled = s.sentinelAutoJumpEnabled,
                    lockStrongest = s.peakLockStrongest,
                    topPeakSummary = peakSummary,
                    ignoredCount = s.ignoredPeakCount,
                    thresholdDelta = s.peakThresholdDelta
                ),
                isLightTheme
            )
        }

        ThemeHelper.applyVisibilityIfChanged(binding.quickReplayCard, if (s.showQuickReplay) View.VISIBLE else View.GONE)
        if (s.showQuickReplay) {
            val recSec = (s.qsoRecordingDurationMs / 1000L).toInt().coerceAtLeast(0)
            val replaySummary = when {
                !s.capabilities.audio -> "仅 Wi-Fi 语音可用"
                s.isQsoRecording -> "REC · %02d:%02d".format(java.util.Locale.US, recSec / 60, recSec % 60)
                s.replayState != ReplayState.IDLE -> "PLAY · 30s"
                else -> "REC"
            }
            val replayProgress = when {
                !s.capabilities.audio -> 0
                s.isQsoRecording -> ((recSec % 30) * 100 / 30).coerceIn(10, 100)
                s.replayState != ReplayState.IDLE -> 100
                else -> 0
            }
            binding.quickReplayCard.render(
                QuickReplayUiState(
                    audioSupported = s.capabilities.audio,
                    isReplaying = s.replayState != ReplayState.IDLE,
                    isRecording = s.isQsoRecording,
                    statusSummary = replaySummary,
                    savedCount = s.qsoRecordings.size,
                    bufferProgressPercent = replayProgress
                ),
                isLightTheme
            )
        }

        ThemeHelper.applyVisibilityIfChanged(
            binding.quickVoiceSlotsCard,
            if (s.showQuickVoiceSlots) View.VISIBLE else View.GONE
        )
        val effectiveVoiceSlot = if (transmitting) s.activeVoiceTxSlot else null
        if (s.showQuickVoiceSlots) {
            val isBtBlocked = s.transportKind == TransportKind.BLUETOOTH_SPP &&
                !editionProfile.supportsBluetoothLocalFileTx
            val slotItems = s.txAudioSlots.map { slot ->
                QuickVoiceSlotItem(
                    slotIndex = slot.slotIndex,
                    label = slot.shortLabel(),
                    isBound = slot.isBound(),
                    isTransmitting = effectiveVoiceSlot == slot.slotIndex
                )
            }
            val voiceHint = when {
                isBtBlocked -> ""
                effectiveVoiceSlot != null -> "TX T$effectiveVoiceSlot"
                else -> ""
            }
            binding.quickVoiceSlotsCard.render(
                QuickVoiceSlotsUiState(
                    slots = slotItems,
                    btLocalFileBlocked = isBtBlocked,
                    statusHint = voiceHint
                ),
                isLightTheme
            )
        }

        ThemeHelper.applyTextIfChanged(binding.vfoMemoryToggleButton, if (s.memoryMode) "MEMO" else "VFO")
        styleToggle(binding.vfoMemoryToggleButton, s.memoryMode)
        styleToggle(binding.appChannelQuickButton, s.isAppChannelMode)
        val appCh = s.activeAppChannel
        val bannerText = if (appCh != null && editionProfile.showAppChannelSubline) {
            val grpName = s.activeAppGroup?.name ?: com.ic705.protocol.favorites.ChannelGroup.DEFAULT_GROUP_NAME
            val extraTag = buildString {
                if (appCh.duplex != com.ic705.protocol.civ.DuplexMode.SIMPLEX) {
                    append(" · ").append(appCh.duplex.label)
                }
                if (appCh.toneMode != com.ic705.protocol.civ.ToneMode.OFF) {
                    append(" ").append(appCh.toneMode.label)
                }
            }
            AppChannelPrimaryDisplay.formatMainDisplay(
                groupName = grpName,
                channelName = appCh.name,
                formattedFreq = freqText,
                extraTag = extraTag,
                mode = s.appChannelPrimaryDisplay,
                showSubline = editionProfile.showAppChannelSubline
            ).second
        } else {
            null
        }
        if (bannerText != null) {
            ThemeHelper.applyTextIfChanged(binding.appChannelBannerText, bannerText)
            ThemeHelper.applyTextColorIfChanged(
                binding.appChannelBannerText,
                if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_cyan_glow
            )
            ThemeHelper.applyVisibilityIfChanged(binding.appChannelBannerText, View.VISIBLE)
        } else {
            ThemeHelper.applyVisibilityIfChanged(binding.appChannelBannerText, View.GONE)
        }
        val showChannelRow = s.memoryMode || s.isAppChannelMode
        ThemeHelper.applyVisibilityIfChanged(binding.vfoStepRow, if (showChannelRow) View.GONE else View.VISIBLE)
        ThemeHelper.applyVisibilityIfChanged(binding.memoChannelRow, if (showChannelRow) View.VISIBLE else View.GONE)

        if (showScopeNow) {
            ThemeHelper.styleScopeToggleButton(binding.scopeToggleButton, s.scopeEnabled, isLightTheme)
            ThemeHelper.applyTextIfChanged(binding.scopeModeButton, s.scopeMode.shortLabel)
            ThemeHelper.applyTextIfChanged(binding.scopeSpanButton, "±${formatStep(s.scopeSpanHz)}")
        }

        if (s.showMeters) {
            binding.txMeterView.setTxMeterSelection(s.txMeterIds)
            val rxWasVisible = binding.rxMeterContainer.visibility == View.VISIBLE
            val txWasVisible = binding.txMeterContainer.visibility == View.VISIBLE
            ThemeHelper.applyVisibilityIfChanged(
                binding.rxMeterContainer,
                if (transmitting) View.INVISIBLE else View.VISIBLE
            )
            ThemeHelper.applyVisibilityIfChanged(
                binding.txMeterContainer,
                if (transmitting) View.VISIBLE else View.INVISIBLE
            )
            binding.rxMeterView.update(false, s.meters)
            binding.txMeterView.update(true, s.meters)
            if (transmitting && !txWasVisible) binding.txMeterView.invalidate()
            if (!transmitting && !rxWasVisible) binding.rxMeterView.invalidate()
            fun valOf(id: MeterId): String =
                s.meters[id]?.let { MeterCalibration.formatValue(id, it.raw) } ?: "--"
            val labelOf: (MeterId) -> String = { id ->
                when (id) {
                    MeterId.POWER -> "Po"
                    MeterId.SWR -> "SWR"
                    MeterId.ALC -> "ALC"
                    MeterId.ID -> "Id"
                    MeterId.VD -> "Vd"
                    MeterId.COMP -> "CMP"
                    MeterId.S_METER -> "S"
                }
            }
            ThemeHelper.applyTextIfChanged(
                binding.txMeterRawSummary,
                "TX  " + s.txMeterIds.joinToString("  ") { id -> "${labelOf(id)}=${valOf(id)}" }
            )
        }

        if (compactMode) {
            val sReading = s.meters[MeterId.S_METER]
            val compactMeter = if (transmitting) {
                fun valOf(id: MeterId): String =
                    s.meters[id]?.let { MeterCalibration.formatValue(id, it.raw) } ?: "--"
                "TX TOT=${s.totRemainingSec}s\n" +
                    "Po=${valOf(MeterId.POWER)} SWR=${valOf(MeterId.SWR)} ALC=${valOf(MeterId.ALC)}\n" +
                    "CMP=${valOf(MeterId.COMP)} Vd=${valOf(MeterId.VD)} Id=${valOf(MeterId.ID)}"
            } else {
                sReading?.let { MeterCalibration.formatValue(MeterId.S_METER, it.raw) } ?: "S0"
            }
            ThemeHelper.applyTextIfChanged(binding.compactMeterText, compactMeter)
        }

        if (s.showFunctionsAndLevels) {
            val cv = s.controlsVisibility
            ThemeHelper.applyVisibilityIfChanged(binding.preampButton, if (cv.showPre) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.nbButton, if (cv.showNb) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.nrButton, if (cv.showNr) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(
                binding.funcButtonsRow1,
                if (cv.showPre || cv.showNb || cv.showNr) View.VISIBLE else View.GONE
            )

            ThemeHelper.applyVisibilityIfChanged(binding.anfButton, if (cv.showAnf) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.compButton, if (cv.showComp) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.attButton, if (cv.showAtt) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(
                binding.funcButtonsRow2,
                if (cv.showAnf || cv.showComp || cv.showAtt) View.VISIBLE else View.GONE
            )

            ThemeHelper.applyVisibilityIfChanged(binding.agcButton, if (cv.showAgc) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.voxButton, if (cv.showVox) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.moniButton, if (cv.showMoni) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.lockButton, if (cv.showLock) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(
                binding.funcButtonsRow3,
                if (cv.showAgc || cv.showVox || cv.showMoni || cv.showLock) View.VISIBLE else View.GONE
            )

            if (cv.showPre) styleTile(binding.preampButton, "PRE", if (s.preamp) "ON" else "OFF", s.preamp)
            if (cv.showNb) styleTile(binding.nbButton, "NB", if (s.nb) "ON" else "OFF", s.nb)
            if (cv.showNr) styleTile(binding.nrButton, "NR", if (s.nr) "ON" else "OFF", s.nr)
            if (cv.showAnf) styleTile(binding.anfButton, "ANF", if (s.anf) "ON" else "OFF", s.anf)
            if (cv.showComp) styleTile(binding.compButton, "COMP", if (s.comp) "ON" else "OFF", s.comp)
            if (cv.showAtt) {
                styleTile(
                    binding.attButton,
                    "ATT",
                    if (s.attenuatorDb > 0) "${s.attenuatorDb}dB" else "OFF",
                    s.attenuatorDb > 0
                )
            }
            if (cv.showAgc) styleTile(binding.agcButton, "AGC", s.agcMode.label, true)
            if (cv.showVox) styleTile(binding.voxButton, "VOX", if (s.vox) "ON" else "OFF", s.vox)
            if (cv.showMoni) styleTile(binding.moniButton, "MONI", if (s.monitor) "ON" else "OFF", s.monitor)
            if (cv.showLock) styleTile(binding.lockButton, "LOCK", if (s.dialLock) "ON" else "OFF", s.dialLock)

            val showAf = cv.showAf
            val showRf = cv.showRf
            val showSql = cv.showSql
            val showPwr = cv.showPwr

            ThemeHelper.applyVisibilityIfChanged(binding.afLevelRow, if (showAf) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.rfLevelRow, if (showRf) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.sqlLevelRow, if (showSql) View.VISIBLE else View.GONE)
            ThemeHelper.applyVisibilityIfChanged(binding.pwrLevelRow, if (showPwr) View.VISIBLE else View.GONE)

            if (showAf && draggingSeekSub != CivCommands.LEVEL_AF) {
                if (binding.afSeekBar.progress != s.afLevel) binding.afSeekBar.progress = s.afLevel
                updateLevelLabel(CivCommands.LEVEL_AF, s.afLevel)
            }
            if (showRf && draggingSeekSub != CivCommands.LEVEL_RF) {
                if (binding.rfSeekBar.progress != s.rfLevel) binding.rfSeekBar.progress = s.rfLevel
                updateLevelLabel(CivCommands.LEVEL_RF, s.rfLevel)
            }
            if (showSql && draggingSeekSub != CivCommands.LEVEL_SQL) {
                if (binding.sqlSeekBar.progress != s.sqlLevel) binding.sqlSeekBar.progress = s.sqlLevel
                updateLevelLabel(CivCommands.LEVEL_SQL, s.sqlLevel)
            }
            if (showPwr && draggingSeekSub != CivCommands.LEVEL_RF_POWER) {
                if (binding.pwrSeekBar.progress != s.rfPowerLevel) binding.pwrSeekBar.progress = s.rfPowerLevel
                updateLevelLabel(CivCommands.LEVEL_RF_POWER, s.rfPowerLevel)
            }
        }

        ThemeHelper.applyVisibilityIfChanged(binding.offAlarmBar, if (s.offUnconfirmedAlarm) View.VISIBLE else View.GONE)
        ThemeHelper.applyVisibilityIfChanged(binding.pttButtonContainer, if (s.showTouchPtt) View.VISIBLE else View.GONE)
        ThemeHelper.applyVisibilityIfChanged(
            binding.pttBottomBar,
            if (s.showTouchPtt || s.offUnconfirmedAlarm) View.VISIBLE else View.GONE
        )
        if (!s.showTouchPtt) return
        val touchToggle = editionProfile.pttKeyPolicy.supportsTouchPttToggleMode && s.touchPttToggleMode
        val sourceSuffix = when {
            effectiveVoiceSlot != null -> "（发射:T$effectiveVoiceSlot）"
            s.txAudioSourceMode != com.ic705.audio.TxAudioSourceKind.MIC -> "（${s.txAudioSourceMode.shortBadge}）"
            else -> ""
        }
        when (val tx = s.txState) {
            is TxState.Transmitting -> {
                ThemeHelper.applyTextIfChanged(
                    binding.pttButton,
                    editionProfile.pttKeyPolicy.formatTouchPttTransmittingText(touchToggle, s.totRemainingSec) + sourceSuffix
                )
                ThemeHelper.applyBackgroundResourceIfChanged(binding.pttButton, R.drawable.bg_ptt_tx)
                ThemeHelper.applyTextColorIfChanged(binding.pttButton, R.color.ic705_text_primary)
            }
            is TxState.Aborted -> {
                val abortedText = if (touchToggle) {
                    "已中止(${tx.reason}) 点按复位"
                } else {
                    "已中止(${tx.reason}) 请松开"
                }
                ThemeHelper.applyTextIfChanged(binding.pttButton, abortedText)
                ThemeHelper.applyBackgroundResourceIfChanged(binding.pttButton, R.drawable.bg_ptt_aborted)
                ThemeHelper.applyTextColorIfChanged(binding.pttButton, R.color.ic705_text_primary)
            }
            TxState.Idle -> {
                ThemeHelper.applyTextIfChanged(
                    binding.pttButton,
                    editionProfile.pttKeyPolicy.formatTouchPttIdleText(touchToggle) + sourceSuffix
                )
                val idleBg = when {
                    isLightTheme && s.linkState == LinkState.READY -> R.drawable.bg_light_ptt_idle
                    isLightTheme -> R.drawable.bg_light_btn_normal
                    s.linkState == LinkState.READY -> R.drawable.bg_ptt_idle
                    else -> R.drawable.bg_btn_icom_dark
                }
                ThemeHelper.applyBackgroundResourceIfChanged(binding.pttButton, idleBg)
                ThemeHelper.applyTextColorIfChanged(
                    binding.pttButton,
                    if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
                )
            }
        }
    }

    /**
     * 同步单行成对快捷模块容器：
     * - bodycam（twoRowSideBySideQuickModules = false）：保持 VERTICAL 纵向堆叠；
     * - generic（twoRowSideBySideQuickModules = true）：HORIZONTAL 左右 38%:62%（1.0 : 1.65）并列，
     *   中间留 6dp 缝隙使两行中缝上下笔直对齐；任一模块隐藏时同行另一模块自动铺满整行。
     */
    private fun syncPairedQuickRow(
        container: LinearLayout,
        leftCard: View,
        rightCard: View,
        showLeft: Boolean,
        showRight: Boolean,
        lastKey: Int
    ): Int {
        val anyVisible = showLeft || showRight
        ThemeHelper.applyVisibilityIfChanged(container, if (anyVisible) View.VISIBLE else View.GONE)
        ThemeHelper.applyBackgroundResourceIfChanged(
            container,
            if (isLightTheme) R.color.ic705_light_display_bg else R.color.ic705_display_black
        )
        if (!anyVisible) return lastKey

        val sideBySide = editionProfile.layoutPolicy.twoRowSideBySideQuickModules
        val layoutKey = (if (sideBySide) 4 else 0) or (if (showLeft) 2 else 0) or (if (showRight) 1 else 0)
        if (lastKey == layoutKey) return lastKey

        val hPad = resources.getDimensionPixelSize(R.dimen.ic705_main_card_padding)
        val vPad = resources.getDimensionPixelSize(R.dimen.ic705_row_gap)
        if (!sideBySide) {
            container.orientation = LinearLayout.VERTICAL
            leftCard.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            leftCard.setPadding(hPad, vPad, hPad, vPad)
            rightCard.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            rightCard.setPadding(hPad, vPad, hPad, vPad)
            return layoutKey
        }

        container.orientation = LinearLayout.HORIZONTAL
        val bothVisible = showLeft && showRight
        val midGapPx = (6f * resources.displayMetrics.density).roundToInt()

        leftCard.layoutParams = LinearLayout.LayoutParams(
            0,
            if (bothVisible) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
            if (bothVisible) QUICK_ROW_LEFT_WEIGHT else 1f
        ).apply {
            marginEnd = if (bothVisible) midGapPx else 0
        }
        leftCard.setPadding(
            hPad,
            vPad,
            if (bothVisible) 0 else hPad,
            vPad
        )

        rightCard.layoutParams = LinearLayout.LayoutParams(
            0,
            if (bothVisible) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
            if (bothVisible) QUICK_ROW_RIGHT_WEIGHT else 1f
        ).apply {
            marginEnd = 0
        }
        rightCard.setPadding(
            if (bothVisible) 0 else hPad,
            vPad,
            hPad,
            vPad
        )
        return layoutKey
    }

    private fun applyMainModuleOrder(order: List<MainPanelModule>) {
        if (lastAppliedModuleOrder == order) return
        lastAppliedModuleOrder = order
        val parent = binding.fullPanelContent
        val viewForModule: (MainPanelModule) -> View = { mod ->
            when (mod) {
                MainPanelModule.METERS -> binding.meterCard
                MainPanelModule.SCOPE -> binding.scopeCard
                MainPanelModule.CONTROLS -> binding.controlsCard
                MainPanelModule.QUICK_SCAN_PEAK -> binding.quickFreqSearchRow
                MainPanelModule.QUICK_AUDIO_VOICE -> binding.quickAudioVoiceRow
            }
        }
        val orderedViews = order.map(viewForModule)
        val freqOffset = if (binding.coreFreqCard.parent === parent) 1 else 0
        val alreadyOrdered = orderedViews.withIndex().all { (idx, v) ->
            parent.getChildAt(freqOffset + idx) === v
        }
        if (alreadyOrdered) return
        for (v in orderedViews) {
            if (v.parent === parent) {
                parent.removeView(v)
            }
        }
        orderedViews.forEachIndexed { idx, v ->
            val insertAt = (freqOffset + idx).coerceAtMost(parent.childCount)
            parent.addView(v, insertAt)
        }
    }

    private fun applyScopeControlsWeight() {
        val lp = binding.scopeControlsColumn.layoutParams as? LinearLayout.LayoutParams ?: return
        val out = android.util.TypedValue()
        val weight = runCatching {
            resources.getValue(R.dimen.ic705_scope_controls_weight, out, true)
            out.float
        }.getOrDefault(2.0f).coerceIn(0.8f, 3.0f)
        if (lp.weight != weight) {
            lp.weight = weight
            binding.scopeControlsColumn.layoutParams = lp
        }
    }

    private fun styleToggle(button: Button, active: Boolean) {
        ThemeHelper.styleToggleButton(button, active, isLightTheme)
    }

    private fun styleTile(button: Button, title: String, sub: String, active: Boolean) {
        ThemeHelper.styleTileButton(button, active, isLightTheme, title, sub)
    }

    private fun updateLevelLabel(sub: Int, raw: Int) {
        val pct = "${(raw * 100f / 255f).roundToInt()}%"
        when (sub) {
            CivCommands.LEVEL_AF -> ThemeHelper.applyTextIfChanged(binding.afValueText, pct)
            CivCommands.LEVEL_RF -> ThemeHelper.applyTextIfChanged(binding.rfValueText, pct)
            CivCommands.LEVEL_SQL -> ThemeHelper.applyTextIfChanged(binding.sqlValueText, pct)
            CivCommands.LEVEL_RF_POWER -> ThemeHelper.applyTextIfChanged(binding.pwrValueText, pct)
        }
    }

    // ---------------- 弹窗选择 ----------------

    private fun showFrequencyDialog() {
        val bands = listOf(
            "7.050" to 7_050_000L,
            "14.074" to 14_074_000L,
            "21.074" to 21_074_000L,
            "29.600" to 29_600_000L,
            "50.313" to 50_313_000L,
            "144.174" to 144_174_000L,
            "438.500" to 438_500_000L
        )
        val density = resources.displayMetrics.density
        val pad = (12 * density).roundToInt()

        val input = EditText(this).apply {
            hint = "输入 MHz（例如 438.500 或 14.074）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            coordinator.uiState.value.frequencyHz?.let {
                setText(String.format("%.6f", it / 1_000_000.0).trimEnd('0').trimEnd('.'))
            }
        }
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        var dialog: AlertDialog? = null
        for ((label, hz) in bands) {
            val btn = Button(this).apply {
                text = label
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimension(R.dimen.ic705_dialog_btn_text_size)
                )
                minWidth = 0
                setPadding((8 * density).roundToInt(), 0, (8 * density).roundToInt(), 0)
                setOnClickListener {
                    coordinator.setFrequency(hz)
                    dialog?.dismiss()
                }
            }
            row.addView(btn)
        }
        val hScroll = android.widget.HorizontalScrollView(this).apply {
            addView(row)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
            addView(hScroll)
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("设置频率 (MHz) / 波段快选")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val mhz = input.text.toString().trim().toDoubleOrNull()
                if (mhz != null && mhz > 0.03) {
                    coordinator.setFrequency((mhz * 1_000_000.0).toLong())
                } else {
                    toast("频率格式无效")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showStepDialog() {
        val steps = longArrayOf(10L, 100L, 1_000L, 5_000L, 12_500L, 25_000L)
        val labels = steps.map { formatStep(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择调谐步进")
            .setItems(labels) { _, which ->
                coordinator.setTuningStep(steps[which])
            }
            .show()
    }

    private fun showModeDialog() {
        val modes = listOf(Mode.LSB, Mode.USB, Mode.FM, Mode.AM, Mode.CW, Mode.RTTY, Mode.DV)
        AlertDialog.Builder(this)
            .setTitle("选择工作模式")
            .setItems(modes.map { it.label }.toTypedArray()) { _, which ->
                coordinator.setMode(modes[which])
            }
            .show()
    }

    // ---------------- 辅助 ----------------

    private fun formatFrequency(hz: Long): String {
        val digits = hz.toString().padStart(9, '0')
        val mhz = digits.substring(0, digits.length - 6)
        val khz = digits.substring(digits.length - 6, digits.length - 3)
        val tail = digits.substring(digits.length - 3)
        return "$mhz.$khz.$tail MHz"
    }

    private fun formatStep(hz: Long): String = when {
        hz >= 1_000L && hz % 1_000L == 0L -> "${hz / 1_000L}k"
        hz >= 1_000L -> String.format("%.1fk", hz / 1_000.0)
        else -> "${hz}Hz"
    }

    private fun describe(state: LinkState): String = when (state) {
        LinkState.DISCONNECTED -> "未连接"
        LinkState.DISCOVERING -> "搜索电台中…"
        LinkState.AUTHENTICATING -> "认证中…"
        LinkState.READY -> "已连接"
        LinkState.RECONNECTING -> "链路断开，重连中…"
        LinkState.FAILED -> "连接失败（可重试）"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1001
        const val QUICK_ROW_LEFT_WEIGHT = 1.0f
        const val QUICK_ROW_RIGHT_WEIGHT = 1.65f
    }
}
