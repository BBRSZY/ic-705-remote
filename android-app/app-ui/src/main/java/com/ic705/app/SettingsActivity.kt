package com.ic705.app

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.databinding.ActivitySettingsBinding
import com.ic705.audio.AndroidAudioRecordSource
import com.ic705.audio.TxAudioSourceKind
import com.ic705.audio.TxPcmProcessor
import com.ic705.hardware.BatteryOptimizationHelper
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 独立「连接设置」页面：
 * 1. Wi-Fi / 蓝牙连接配置与 bodycam HFP 语音联动；
 * 2. 显示_反馈_省电（状态栏、低性能占用、bodycam 灯效/震动/CPU 限频、省电白名单、试麦通道检测）；
 * 3. 发射音源与音频桥接（麦克风 / T1–T6 本地音频直注 / API 29+ 应用媒体内录桥接）；
 * 4. 连接日志。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val editionProfile
        get() = RadioSessionHost.editionProfile
    private val coordinator: RadioSessionCoordinator
        get() = RadioSessionHost.coordinator

    private enum class ActiveView {
        MAIN,
        WIFI,
        BLUETOOTH,
        DISPLAY_FEEDBACK,
        TX_AUDIO,
        LOGS
    }

    private val bondedDevices = mutableListOf<Pair<String, String>>()
    private var activeView: ActiveView = ActiveView.MAIN
    private var hasDisplayFeedbackInjection = false
    private var suppressStatusBarToggle = false
    private var suppressPerfControls = false
    private var suppressAudioSourceEvents = false
    private var pendingAudioPickerAfterPermission = false
    private var pickingAudioSlotIndex = 1
    private var isLightTheme = false
    private val slotRowHolders = mutableListOf<TxSlotRowHolder>()

    private data class TxSlotRowHolder(
        val slotIndex: Int,
        val selectButton: Button,
        val pickButton: Button,
        val clearButton: Button
    )

    private val openAudioDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        handleSelectedAudioUri(uri, persistable = true)
    }

    private val getAudioContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        handleSelectedAudioUri(uri, persistable = false)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            result.resultCode == RESULT_OK &&
            data != null
        ) {
            MediaProjectionBridgeService.startWithConsent(this, result.resultCode, data)
            coordinator.setTxAudioSourceMode(TxAudioSourceKind.APP_PLAYBACK_BRIDGE)
            toast("媒体内录已授权")
        } else {
            coordinator.onMediaProjectionRevoked("已取消媒体内录授权，已自动回退麦克风")
            toast("未授权媒体内录，已回退至麦克风")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = ThemeHelper.applyActivityTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        editionProfile.layoutPolicy.applyWindowInsets(this, binding.root)

        RadioSessionHost.ensureInitialized(this)
        editionProfile.quickActionPolicy.bindSettingsQuickActions(
            activity = this,
            hfpContainer = binding.settingsHfpContainer,
            feedbackPowerContainer = binding.bodycamFeedbackPowerContainer,
            coordinator = coordinator
        )
        binding.settingsBtTitleText.setText(
            if (editionProfile.supportsBluetoothVoice) {
                R.string.icom_set_row_bt_hfp
            } else {
                R.string.icom_set_row_bt_spp
            }
        )
        // 第 3 条入口始终可见；仅按 AppEditionProfile 注入结果控制子容器显隐并动态切换标题（零 FLAVOR 分支）
        hasDisplayFeedbackInjection = binding.bodycamFeedbackPowerContainer.childCount > 0
        binding.settingsRowDisplayFeedback.visibility = View.VISIBLE
        binding.bodycamFeedbackPowerContainer.visibility =
            if (hasDisplayFeedbackInjection) View.VISIBLE else View.GONE
        binding.settingsDisplayFeedbackTitleText.setText(
            if (hasDisplayFeedbackInjection) {
                R.string.icom_set_row_display_feedback
            } else {
                R.string.icom_set_row_display_general
            }
        )

        ThemeHelper.applyViewTree(binding.root, isLightTheme)
        if (isLightTheme) {
            binding.settingsBackIcon.setColorFilter(
                ContextCompat.getColor(this, R.color.ic705_light_text_primary)
            )
        }
        restoreInputs()
        populateBondedDevices()
        setupListeners()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleNavigateBack()
            }
        })
        switchToView(ActiveView.MAIN)
        observeHost()
    }

    override fun onResume() {
        super.onResume()
        if (ThemeHelper.isLightTheme(this) != isLightTheme) {
            recreate()
            return
        }
        RadioSessionHost.refreshEnvironment(this)
        populateBondedDevices()
    }

    override fun onPause() {
        if (activeView == ActiveView.WIFI) {
            persistWifiDraftSilently()
        }
        super.onPause()
    }

    private fun restoreInputs() {
        val store = AppSettingsStore.fromContext(this)
        val wifi = store.loadWifiPrefs()
        binding.hostInput.setText(wifi.host)
        binding.portInput.setText(wifi.port.toString())
        binding.userInput.setText(wifi.user)
        binding.passwordInput.setText(wifi.password)
        binding.civAddressInput.setText(wifi.civAddressHex)
        suppressStatusBarToggle = true
        binding.checkShowMainStatusBar.isChecked = store.loadShowMainStatusBar()
        binding.checkStickyFreqBar.isChecked = store.loadStickyFreqBar()
        binding.checkAutoReconnect.isChecked = store.loadAutoReconnectEnabled()
        val expEligible = ExpPerfParser.isExpPackageName(packageName)
        binding.checkShowExpPerfMonitor.visibility = if (expEligible) View.VISIBLE else View.GONE
        binding.checkShowExpPerfMonitor.isChecked = expEligible && store.loadShowExpPerfMonitor()
        suppressStatusBarToggle = false

        val defaultLowPerf = editionProfile.layoutPolicy.defaultLowPerformanceMode
        val savedLowPerf = store.loadLowPerformanceMode(defaultLowPerf)
        suppressPerfControls = true
        binding.checkLowPerformanceMode.isChecked = savedLowPerf
        suppressPerfControls = false

        suppressAudioSourceEvents = true
        binding.checkLocalAudioLoop.isChecked = store.loadLocalAudioLoopEnabled()
        val gainDb = store.loadTxBridgeGainDb()
        binding.txBridgeGainSeekBar.progress = (gainDb - TxPcmProcessor.MIN_GAIN_DB).coerceIn(0, 32)
        binding.txBridgeGainValueText.text = formatGainDb(gainDb)
        suppressAudioSourceEvents = false
        updateWifiParamsSummary()
    }

    private fun populateBondedDevices() {
        bondedDevices.clear()
        try {
            val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = manager?.adapter
            adapter?.bondedDevices?.forEach { device ->
                bondedDevices += (device.name ?: device.address) to device.address
            }
        } catch (e: SecurityException) {
            RadioSessionHost.appendLog("读取已配对设备被拒绝：${e.message}")
        }

        val labels = if (bondedDevices.isEmpty()) {
            listOf(getString(R.string.no_bonded_bt))
        } else {
            bondedDevices.map { it.first }
        }
        binding.bluetoothSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
        val savedAddr = AppSettingsStore.fromContext(this).loadLastConnection().btAddress
        if (savedAddr.isNotBlank()) {
            val idx = bondedDevices.indexOfFirst { it.second == savedAddr }
            if (idx >= 0) {
                binding.bluetoothSpinner.setSelection(idx)
            }
        }
        binding.connectBluetoothButton.isEnabled = bondedDevices.isNotEmpty()
        updateBtParamsSummary()
    }

    private fun switchToView(target: ActiveView) {
        activeView = target
        binding.settingsMainLayer.visibility = if (target == ActiveView.MAIN) View.VISIBLE else View.GONE
        binding.subpageWifi.visibility = if (target == ActiveView.WIFI) View.VISIBLE else View.GONE
        binding.subpageBluetooth.visibility = if (target == ActiveView.BLUETOOTH) View.VISIBLE else View.GONE
        binding.subpageDisplayFeedback.visibility =
            if (target == ActiveView.DISPLAY_FEEDBACK) View.VISIBLE else View.GONE
        binding.subpageTxAudio.visibility = if (target == ActiveView.TX_AUDIO) View.VISIBLE else View.GONE
        binding.subpageLogs.visibility = if (target == ActiveView.LOGS) View.VISIBLE else View.GONE

        when (target) {
            ActiveView.MAIN -> {
                binding.settingsHeaderTitleText.setText(R.string.icom_set_title)
                updateWifiParamsSummary()
                updateBtParamsSummary()
            }
            ActiveView.WIFI -> {
                binding.settingsHeaderTitleText.setText(R.string.icom_set_subpage_wifi_title)
                binding.subpageWifi.scrollTo(0, 0)
            }
            ActiveView.BLUETOOTH -> {
                binding.settingsHeaderTitleText.setText(
                    if (editionProfile.supportsBluetoothVoice) {
                        R.string.icom_set_subpage_bt_title
                    } else {
                        R.string.icom_set_subpage_bt_spp_title
                    }
                )
                binding.subpageBluetooth.scrollTo(0, 0)
            }
            ActiveView.DISPLAY_FEEDBACK -> {
                binding.settingsHeaderTitleText.setText(
                    if (hasDisplayFeedbackInjection) {
                        R.string.icom_set_subpage_display_feedback_title
                    } else {
                        R.string.icom_set_subpage_display_general_title
                    }
                )
                binding.subpageDisplayFeedback.scrollTo(0, 0)
            }
            ActiveView.TX_AUDIO -> {
                binding.settingsHeaderTitleText.setText(R.string.icom_set_subpage_tx_audio_title)
                binding.subpageTxAudio.scrollTo(0, 0)
            }
            ActiveView.LOGS -> {
                binding.settingsHeaderTitleText.setText(R.string.icom_set_subpage_logs_title)
                binding.subpageLogs.scrollTo(0, 0)
            }
        }
    }

    private fun handleNavigateBack() {
        if (activeView == ActiveView.WIFI) {
            persistWifiDraftSilently()
        }
        if (activeView != ActiveView.MAIN) {
            switchToView(ActiveView.MAIN)
        } else {
            finish()
        }
    }

    private fun updateWifiParamsSummary() {
        val host = binding.hostInput.text?.toString()?.trim().orEmpty()
        val port = binding.portInput.text?.toString()?.trim().orEmpty()
        val summary = if (host.isEmpty()) {
            "未填写 IP"
        } else if (port.isNotEmpty()) {
            "$host:$port"
        } else {
            host
        }
        binding.settingsWifiSummaryText.text = summary
    }

    private fun updateBtParamsSummary() {
        val idx = binding.bluetoothSpinner.selectedItemPosition
        val label = bondedDevices.getOrNull(idx)?.first ?: "未配对"
        binding.settingsBtSummaryText.text = label
    }

    private fun setupListeners() {
        binding.backButton.setOnClickListener { handleNavigateBack() }

        binding.settingsRowWifi.setOnClickListener { switchToView(ActiveView.WIFI) }
        binding.settingsRowBt.setOnClickListener { switchToView(ActiveView.BLUETOOTH) }
        binding.settingsRowDisplayFeedback.setOnClickListener { switchToView(ActiveView.DISPLAY_FEEDBACK) }
        binding.settingsRowTxAudio.setOnClickListener { switchToView(ActiveView.TX_AUDIO) }
        binding.settingsRowLogs.setOnClickListener { switchToView(ActiveView.LOGS) }
        binding.bluetoothSpinnerBox.setOnClickListener { binding.bluetoothSpinner.performClick() }

        val wifiSummaryWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateWifiParamsSummary()
            }
        }
        binding.hostInput.addTextChangedListener(wifiSummaryWatcher)
        binding.portInput.addTextChangedListener(wifiSummaryWatcher)
        binding.bluetoothSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateBtParamsSummary()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.presetApButton.setOnClickListener { applyWifiPreset(WifiConnectionPreset.IC705_AP) }
        binding.presetLanButton.setOnClickListener { applyWifiPreset(WifiConnectionPreset.LAN_DEFAULT) }
        binding.saveWifiPrefsButton.setOnClickListener { saveWifiPrefsFromSubpage(connectAfterSave = false) }
        binding.saveAndConnectWifiButton.setOnClickListener { saveWifiPrefsFromSubpage(connectAfterSave = true) }
        binding.connectWifiButton.setOnClickListener { connectWifi() }
        binding.connectBluetoothButton.setOnClickListener { connectBluetooth() }
        binding.disconnectButton.setOnClickListener { coordinator.disconnect() }

        binding.checkShowMainStatusBar.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressStatusBarToggle) {
                coordinator.setShowMainStatusBar(isChecked)
            }
        }
        binding.checkStickyFreqBar.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressStatusBarToggle) {
                coordinator.setStickyFreqBar(isChecked)
            }
        }
        binding.checkAutoReconnect.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressStatusBarToggle) {
                coordinator.setAutoReconnectEnabled(isChecked)
            }
        }
        binding.checkShowExpPerfMonitor.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressStatusBarToggle) {
                coordinator.setShowExpPerfMonitor(isChecked)
            }
        }
        binding.checkLowPerformanceMode.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressPerfControls) {
                coordinator.setLowPerformanceMode(isChecked)
            }
        }

        binding.batteryWhitelistButton.setOnClickListener { openBatteryWhitelistPrompt() }
        binding.probeMicButton.setOnClickListener { runMicProbe() }
        binding.copyLogButton.setOnClickListener { copyLogsToClipboard() }
        binding.clearLogButton.setOnClickListener { RadioSessionHost.clearLogs() }

        setupTxAudioSourceControls()
    }

    private fun copyLogsToClipboard() {
        val text = binding.logText.text?.toString().orEmpty()
        if (text.isBlank()) {
            toast("当前暂无日志可复制")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("IC705_Logs", text))
        toast("已复制连接日志")
    }

    private fun setupTxAudioSourceControls() {
        buildTxAudioSlotRows()
        binding.txSourceMicButton.setOnClickListener {
            coordinator.setTxAudioSourceMode(TxAudioSourceKind.MIC)
        }
        binding.txSourceFileButton.setOnClickListener {
            coordinator.setTxAudioSourceMode(TxAudioSourceKind.LOCAL_AUDIO_FILE)
        }
        binding.txSourceBridgeButton.setOnClickListener {
            val s = coordinator.uiState.value
            if (!s.supportsPlaybackBridge) {
                toast("应用音频桥接需 Android 10+（当前 API ${Build.VERSION.SDK_INT} 不支持）")
                return@setOnClickListener
            }
            if (!s.mediaProjectionReady) {
                requestMediaProjectionConsent()
            } else {
                coordinator.setTxAudioSourceMode(TxAudioSourceKind.APP_PLAYBACK_BRIDGE)
            }
        }
        binding.checkLocalAudioLoop.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressAudioSourceEvents) {
                coordinator.setLocalAudioLoopEnabled(isChecked)
            }
        }
        binding.authorizePlaybackBridgeButton.setOnClickListener {
            requestMediaProjectionConsent()
        }
        binding.txBridgeGainSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val db = (progress + TxPcmProcessor.MIN_GAIN_DB)
                    .coerceIn(TxPcmProcessor.MIN_GAIN_DB, TxPcmProcessor.MAX_GAIN_DB)
                binding.txBridgeGainValueText.text = formatGainDb(db)
                if (fromUser && !suppressAudioSourceEvents) {
                    coordinator.setTxBridgeGainDb(db)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun handleSelectedAudioUri(uri: Uri?, persistable: Boolean) {
        if (uri == null) return
        if (persistable) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {
                // 部分文档提供方或精简 ROM 不支持持久化授权，仍保留当前会话读权限
            }
        }
        val canRead = try {
            contentResolver.openInputStream(uri)?.use { true } ?: false
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
        if (!canRead) {
            if (!hasLegacyReadStoragePermission()) {
                toast("请先授予存储读取权限后重新选择音频文件")
                requestLegacyReadStoragePermission(openPickerOnGrant = true)
            } else {
                toast("无法读取所选音频文件，请换一个文件或放到音乐目录")
            }
            return
        }
        val displayName = resolveDisplayName(uri)
        val slotIdx = pickingAudioSlotIndex.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
        coordinator.setTxAudioSlot(slotIdx, uri.toString(), displayName)
        toast("已设置 T$slotIdx：${AppSettingsStore.stripFileExtension(displayName)}")
    }

    private fun requestMediaProjectionConsent() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("当前设备不支持媒体内录")
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            toast("系统不支持 MediaProjection")
            return
        }
        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Throwable) {}
        return uri.lastPathSegment ?: "已选音频文件"
    }

    private fun formatGainDb(gainDb: Int): String =
        if (gainDb > 0) "+$gainDb dB" else "$gainDb dB"

    private fun hasLegacyReadStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.M..Build.VERSION_CODES.S_V2) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestLegacyReadStoragePermission(openPickerOnGrant: Boolean) {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.M..Build.VERSION_CODES.S_V2) return
        pendingAudioPickerAfterPermission = openPickerOnGrant
        requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_READ_STORAGE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_READ_STORAGE) {
            val shouldOpen = pendingAudioPickerAfterPermission
            pendingAudioPickerAfterPermission = false
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
                if (shouldOpen) launchLocalAudioPicker()
            } else {
                toast("未授予存储权限，部分系统目录音频可能无法读取")
            }
        }
    }

    private fun launchLocalAudioPicker() {
        if (!hasLegacyReadStoragePermission()) {
            requestLegacyReadStoragePermission(openPickerOnGrant = true)
            return
        }

        val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        if (docIntent.resolveActivity(packageManager) != null) {
            try {
                openAudioDocLauncher.launch(arrayOf("audio/*"))
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Throwable) {
            }
        }

        val getIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        if (getIntent.resolveActivity(packageManager) != null) {
            try {
                getAudioContentLauncher.launch("audio/*")
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Throwable) {
            }
        }

        // 精简 ROM（如记录仪无 DocumentsUI）兜底：内置扫描本地音频文件
        showLocalAudioFallbackDialog()
    }

    @Suppress("DEPRECATION")
    private fun showLocalAudioFallbackDialog() {
        val candidates = linkedMapOf<String, java.io.File>()
        val scanDirs = mutableListOf<java.io.File?>()
        scanDirs += getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        scanDirs += getExternalFilesDir(null)
        try {
            val extRoot = Environment.getExternalStorageDirectory()
            scanDirs += java.io.File(extRoot, "Music")
            scanDirs += java.io.File(extRoot, "Download")
            scanDirs += java.io.File(extRoot, "Recordings")
            scanDirs += java.io.File(extRoot, "Movies")
            scanDirs += extRoot
        } catch (_: Throwable) {}

        val supportedExts = setOf("wav", "mp3", "m4a", "aac", "ogg", "flac")
        for (dir in scanDirs) {
            if (dir == null || !dir.exists() || !dir.isDirectory) continue
            val files = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: continue
            for (f in files) {
                if (f.isFile && f.canRead()) {
                    val ext = f.extension.lowercase()
                    if (ext in supportedExts) {
                        candidates.putIfAbsent(f.absolutePath, f)
                    }
                }
            }
        }

        val list = candidates.values.toList()
        if (list.isEmpty()) {
            val appMusicDir = getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.absolutePath
                ?: "/sdcard/Music"
            AlertDialog.Builder(this)
                .setTitle("未找到可用音频文件")
                .setMessage(
                    "当前系统无内置文件选择器（精简 ROM），且常见目录未发现 wav/mp3/m4a 文件。\n\n" +
                        "请将音频放入：$appMusicDir 或 /sdcard/Music/ 后重试。"
                )
                .setPositiveButton("确定", null)
                .show()
            return
        }

        val labels = list.map { "${it.name} (${it.parentFile?.name ?: ""})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择本地音频文件")
            .setItems(labels) { _, which ->
                val chosen = list.getOrNull(which) ?: return@setItems
                val uri = Uri.fromFile(chosen)
                val slotIdx = pickingAudioSlotIndex.coerceIn(1, AppSettingsStore.TX_AUDIO_SLOT_COUNT)
                coordinator.setTxAudioSlot(slotIdx, uri.toString(), chosen.name)
                toast("已设置 T$slotIdx：${AppSettingsStore.stripFileExtension(chosen.name)}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildTxAudioSlotRows() {
        val container = binding.txAudioSlotListContainer
        container.removeAllViews()
        slotRowHolders.clear()
        val density = resources.displayMetrics.density
        val gapPx = (4 * density).toInt()
        val btnTextPx = resources.getDimension(R.dimen.ic705_btn_text_size)
        val minBtnHeight = resources.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)

        for (slotIdx in 1..AppSettingsStore.TX_AUDIO_SLOT_COUNT) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = gapPx }
            }

            val selectBtn = Button(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginEnd = gapPx }
                minHeight = minBtnHeight
                minimumHeight = minBtnHeight
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
                setOnClickListener { coordinator.selectTxAudioSlot(slotIdx) }
            }

            val pickBtn = Button(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = gapPx }
                minHeight = minBtnHeight
                minimumHeight = minBtnHeight
                minWidth = 0
                minimumWidth = 0
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
                text = "选文件"
                styleToggle(this, false)
                setOnClickListener {
                    pickingAudioSlotIndex = slotIdx
                    launchLocalAudioPicker()
                }
            }

            val clearBtn = Button(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                minHeight = minBtnHeight
                minimumHeight = minBtnHeight
                minWidth = 0
                minimumWidth = 0
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
                text = "清空"
                styleToggle(this, false)
                setOnClickListener {
                    coordinator.clearTxAudioSlot(slotIdx)
                    toast("已清空 T$slotIdx")
                }
            }

            row.addView(selectBtn)
            row.addView(pickBtn)
            row.addView(clearBtn)
            container.addView(row)
            slotRowHolders += TxSlotRowHolder(slotIdx, selectBtn, pickBtn, clearBtn)
        }
    }

    private fun renderTxAudioSourceState(s: RadioUiState) {
        styleToggle(binding.txSourceMicButton, s.txAudioSourceMode == TxAudioSourceKind.MIC)
        styleToggle(binding.txSourceFileButton, s.txAudioSourceMode == TxAudioSourceKind.LOCAL_AUDIO_FILE)
        styleToggle(binding.txSourceBridgeButton, s.txAudioSourceMode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE)

        binding.txSourceBridgeButton.isEnabled = s.supportsPlaybackBridge
        binding.txSourceBridgeButton.alpha = if (s.supportsPlaybackBridge) 1.0f else 0.42f
        if (!s.supportsPlaybackBridge) {
            binding.txSourceUnsupportedHintText.text =
                "应用音频桥接需 Android 10+（当前 API ${Build.VERSION.SDK_INT} 不支持）"
            binding.txSourceUnsupportedHintText.visibility = View.VISIBLE
        } else {
            binding.txSourceUnsupportedHintText.visibility = View.GONE
        }

        val isBtMode = s.transportKind == TransportKind.BLUETOOTH_SPP ||
            (s.transportKind == null && s.lastTransportKind == TransportKind.BLUETOOTH_SPP)
        binding.txSourceBtHintText.visibility = if (isBtMode) View.VISIBLE else View.GONE
        if (isBtMode) {
            binding.txSourceBtHintText.text = if (editionProfile.supportsBluetoothVoice) {
                "蓝牙 HFP 麦克风语音已解禁；本地文件槽注入 HFP 需先完成混音器探测"
            } else {
                "蓝牙 SPP 仅控制模式不支持语音发射"
            }
        }

        binding.localAudioConfigContainer.visibility = View.VISIBLE
        binding.playbackBridgeConfigContainer.visibility =
            if (s.supportsPlaybackBridge && s.txAudioSourceMode == TxAudioSourceKind.APP_PLAYBACK_BRIDGE) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.txBridgeGainContainer.visibility = View.VISIBLE

        for (holder in slotRowHolders) {
            val slot = s.txAudioSlots.firstOrNull { it.slotIndex == holder.slotIndex }
            val isDefault = s.selectedTxAudioSlot == holder.slotIndex
            holder.selectButton.text = "T${holder.slotIndex}: ${slot?.shortLabel() ?: "未设置"}"
            styleToggle(holder.selectButton, isDefault)
            holder.pickButton.text = if (slot?.isBound() == true) "更换" else "选文件"
            holder.clearButton.isEnabled = slot?.isBound() == true
            holder.clearButton.alpha = if (slot?.isBound() == true) 1.0f else 0.42f
        }

        binding.playbackBridgeStatusText.text =
            if (s.mediaProjectionReady) "状态：已授权（仅发射期间内录）" else "状态：未授权"

        if (!suppressAudioSourceEvents) {
            suppressAudioSourceEvents = true
            if (binding.checkLocalAudioLoop.isChecked != s.localAudioLoopEnabled) {
                binding.checkLocalAudioLoop.isChecked = s.localAudioLoopEnabled
            }
            val expectedProgress = (s.txBridgeGainDb - TxPcmProcessor.MIN_GAIN_DB).coerceIn(0, 32)
            if (binding.txBridgeGainSeekBar.progress != expectedProgress) {
                binding.txBridgeGainSeekBar.progress = expectedProgress
            }
            binding.txBridgeGainValueText.text = formatGainDb(s.txBridgeGainDb)
            suppressAudioSourceEvents = false
        }
    }

    private fun observeHost() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coordinator.uiState.collect { renderState(it) }
                }
                launch {
                    RadioSessionHost.logText.collect { text ->
                        binding.logText.text = text
                    }
                }
                launch {
                    RadioSessionHost.toastEvents.collect { msg ->
                        toast(msg)
                    }
                }
            }
        }
    }

    private fun renderState(s: RadioUiState) {
        val linkLabel = when (s.linkState) {
            LinkState.DISCONNECTED -> "未连接"
            LinkState.DISCOVERING -> "搜索电台中…"
            LinkState.AUTHENTICATING -> "认证中…"
            LinkState.READY -> "已连接"
            LinkState.RECONNECTING -> "重连中…"
            LinkState.FAILED -> "连接失败"
        }
        val addrTag = "CI-V 0x%02X".format(s.radioCivAddress)
        val kindLabel = when (s.transportKind) {
            TransportKind.WIFI_UDP -> "Wi-Fi UDP ($addrTag)"
            TransportKind.BLUETOOTH_SPP -> if (editionProfile.supportsBluetoothVoice) {
                "蓝牙 SPP+HFP ($addrTag)"
            } else {
                "蓝牙 SPP 仅控制 ($addrTag)"
            }
            null -> "链路未选择"
        }
        binding.settingsLinkSummaryText.text = "$linkLabel | $kindLabel"

        if (!suppressStatusBarToggle && binding.checkShowMainStatusBar.isChecked != s.showMainStatusBar) {
            suppressStatusBarToggle = true
            binding.checkShowMainStatusBar.isChecked = s.showMainStatusBar
            suppressStatusBarToggle = false
        }
        if (!suppressStatusBarToggle && binding.checkStickyFreqBar.isChecked != s.stickyFreqBar) {
            suppressStatusBarToggle = true
            binding.checkStickyFreqBar.isChecked = s.stickyFreqBar
            suppressStatusBarToggle = false
        }
        if (!suppressStatusBarToggle && binding.checkAutoReconnect.isChecked != s.autoReconnectEnabled) {
            suppressStatusBarToggle = true
            binding.checkAutoReconnect.isChecked = s.autoReconnectEnabled
            suppressStatusBarToggle = false
        }
        if (!suppressStatusBarToggle && ExpPerfParser.isExpPackageName(packageName) &&
            binding.checkShowExpPerfMonitor.isChecked != s.showExpPerfMonitor
        ) {
            suppressStatusBarToggle = true
            binding.checkShowExpPerfMonitor.isChecked = s.showExpPerfMonitor
            suppressStatusBarToggle = false
        }
        if (!suppressPerfControls && binding.checkLowPerformanceMode.isChecked != s.lowPerformanceMode) {
            suppressPerfControls = true
            binding.checkLowPerformanceMode.isChecked = s.lowPerformanceMode
            suppressPerfControls = false
        }

        binding.batteryWhitelistButton.text = if (s.batteryOptimizationIgnored) "白名单：已豁免" else "申请省电白名单"
        styleToggle(binding.batteryWhitelistButton, s.batteryOptimizationIgnored)

        // 蓝牙边界：切到蓝牙 SPP 时隐藏试麦与设备麦提示；设备麦提示仅由当前版本策略决定
        val isBtOnly = s.transportKind == TransportKind.BLUETOOTH_SPP
        binding.probeMicButton.visibility = if (isBtOnly) View.GONE else View.VISIBLE
        val hintResId = editionProfile.quickActionPolicy.deviceMicHintResId
        if (!isBtOnly && editionProfile.quickActionPolicy.showDeviceMicHint && hintResId != null) {
            binding.fm2018HintText.setText(hintResId)
            binding.fm2018HintText.visibility = View.VISIBLE
        } else {
            binding.fm2018HintText.visibility = View.GONE
        }

        renderTxAudioSourceState(s)
    }

    private fun applyWifiPreset(preset: WifiConnectionPreset) {
        binding.hostInput.setText(preset.host)
        binding.portInput.setText(preset.port.toString())
        val msg = if (preset.host.isBlank()) {
            "已切换为 ${preset.label}（端口 ${preset.port}），请输入电台 IP"
        } else {
            "已填入 ${preset.label} (${preset.host}:${preset.port})"
        }
        toast(msg)
    }

    private fun readTrimmedWifiDraft(): WifiConnectionPrefs {
        val port = binding.portInput.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 50001
        val civHex = binding.civAddressInput.text?.toString()?.trim().orEmpty().ifEmpty { "A4" }.uppercase()
        return WifiConnectionPrefs(
            host = binding.hostInput.text?.toString()?.trim().orEmpty(),
            port = port,
            user = binding.userInput.text?.toString()?.trim().orEmpty(),
            password = binding.passwordInput.text?.toString().orEmpty(),
            civAddressHex = civHex
        )
    }

    private fun persistWifiDraftSilently() {
        val store = AppSettingsStore.fromContext(this)
        val draft = readTrimmedWifiDraft()
        store.saveWifiPrefs(draft)
        val parsedCiv = draft.parsedCivAddressOrNull()
        coordinator.setPreferredCivAddress(parsedCiv?.takeIf { it != CivFrame.ADDRESS_IC705 })
    }

    private fun saveWifiPrefsFromSubpage(connectAfterSave: Boolean) {
        if (connectAfterSave) {
            connectWifi()
            return
        }
        val store = AppSettingsStore.fromContext(this)
        val previous = store.loadWifiPrefs()
        val result = WifiSettingsValidator.validate(
            hostRaw = binding.hostInput.text?.toString().orEmpty(),
            portRaw = binding.portInput.text?.toString().orEmpty(),
            userRaw = binding.userInput.text?.toString().orEmpty(),
            passwordRaw = binding.passwordInput.text?.toString().orEmpty(),
            civAddressRaw = binding.civAddressInput.text?.toString().orEmpty()
        )
        when (result) {
            is WifiSettingsValidationResult.Invalid -> {
                // 草稿仍按 trim 落盘，防止用户返回丢失编辑，但明确拦截空用户名重连
                persistWifiDraftSilently()
                toast("已保存草稿（${result.message}）")
            }
            is WifiSettingsValidationResult.Valid -> {
                val prefs = result.prefs
                store.saveWifiPrefs(prefs)
                binding.hostInput.setText(prefs.host)
                binding.userInput.setText(prefs.user)
                binding.civAddressInput.setText(prefs.civAddressHex)
                val parsedCiv = prefs.parsedCivAddressOrNull()
                coordinator.setPreferredCivAddress(parsedCiv?.takeIf { it != CivFrame.ADDRESS_IC705 })
                val curState = coordinator.uiState.value
                val credsChanged = prefs != previous
                if (credsChanged && curState.transportKind == TransportKind.WIFI_UDP &&
                    curState.linkState == LinkState.RECONNECTING
                ) {
                    RadioSessionHost.connectWifi(this, prefs)
                    toast("已保存新参数，正在断开旧重连并用新凭据连接…")
                } else {
                    toast("已保存 Wi-Fi 参数")
                }
            }
        }
    }

    private fun connectWifi() {
        val result = WifiSettingsValidator.validate(
            hostRaw = binding.hostInput.text?.toString().orEmpty(),
            portRaw = binding.portInput.text?.toString().orEmpty(),
            userRaw = binding.userInput.text?.toString().orEmpty(),
            passwordRaw = binding.passwordInput.text?.toString().orEmpty(),
            civAddressRaw = binding.civAddressInput.text?.toString().orEmpty()
        )
        if (result is WifiSettingsValidationResult.Invalid) {
            toast(result.message)
            return
        }
        val prefs = (result as WifiSettingsValidationResult.Valid).prefs
        binding.hostInput.setText(prefs.host)
        binding.userInput.setText(prefs.user)
        binding.civAddressInput.setText(prefs.civAddressHex)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        coordinator.setRecordAudioPermission(hasMic)
        RadioSessionHost.connectWifi(this, prefs)
        toast("正在连接 Wi-Fi (${prefs.host}:${prefs.port})…")
    }

    private fun connectBluetooth() {
        val index = binding.bluetoothSpinner.selectedItemPosition
        if (index !in bondedDevices.indices) {
            toast("请先配对蓝牙设备")
            return
        }
        val (name, address) = bondedDevices[index]
        RadioSessionHost.connectBluetooth(this, name, address)
        toast("正在连接蓝牙 ($name)…")
    }

    private fun openBatteryWhitelistPrompt() {
        if (BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)) {
            toast("已在省电白名单中")
            return
        }
        try {
            startActivity(BatteryOptimizationHelper.buildRequestIntent(this))
        } catch (t: Throwable) {
            toast("无法打开电池优化设置：${t.message}")
        }
    }

    private fun runMicProbe() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            toast("缺少麦克风权限，无法试麦")
            return
        }
        if (coordinator.uiState.value.txState is TxState.Transmitting) {
            toast("请先松开 PTT 再试麦")
            return
        }
        binding.probeMicButton.isEnabled = false
        binding.probeMicButton.text = "试麦中…"
        RadioSessionHost.appendLog("[试麦] 开始检测各硬件录音通道，请对着设备说话…")
        lifecycleScope.launch {
            try {
                val (best, report) = withContext(Dispatchers.IO) {
                    AndroidAudioRecordSource.probeBestProfile()
                }
                RadioSessionHost.appendLog("[试麦] 结果: $report")
                if (best != null) {
                    RadioSessionHost.appendLog("[试麦] 已自动切换到最佳通道: ${best.name}")
                    toast("最佳麦通道: ${best.name}")
                } else {
                    RadioSessionHost.appendLog(editionProfile.quickActionPolicy.micProbeFailureDetail)
                    toast("未检测到有效语音（详见日志）")
                }
            } finally {
                binding.probeMicButton.isEnabled = true
                binding.probeMicButton.text = "试麦通道检测"
            }
        }
    }

    private fun styleToggle(button: Button, active: Boolean) {
        ThemeHelper.styleToggleButton(button, active, isLightTheme)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_READ_STORAGE = 2001
    }
}
