package com.ic705.app

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.databinding.ActivityFeatureSettingsBinding
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportKind
import kotlinx.coroutines.launch

/**
 * 「功能设置」独立页面：
 * 1. 主界面模块显示（多用表、实时频谱与瀑布图 + 刷新帧率、功能与电平、主界面 PTT 触摸发射、极速 PTT）；
 * 2. 中继设置（差频、频差、亚音模式与码表）；
 * 3. 风味扩展独立模块（通用版挂载触屏 PTT / 外接 PTT 一键绑定 / 音频路由；执法仪版隐藏）；
 * 4. 全局物理按键与 Fn 组合键（主实体 PTT 绑定/锁定 + 4 通道侧键 + bodycam 专属底层接管与 Fn 组合键）。
 */
class FeatureSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFeatureSettingsBinding
    private val editionProfile
        get() = RadioSessionHost.editionProfile
    private val coordinator: RadioSessionCoordinator
        get() = RadioSessionHost.coordinator

    private var suppressVisibilityEvents = false
    private var suppressScopeFpsEvents = false
    private var txMeterExpanded = false
    private var controlLevelExpanded = false
    private var repeaterExpanded = false
    private var physicalKeysExpanded = false
    private var isLightTheme = false

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = ThemeHelper.applyActivityTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityFeatureSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        editionProfile.layoutPolicy.applyWindowInsets(this, binding.root)

        RadioSessionHost.ensureInitialized(this)
        editionProfile.quickActionPolicy.bindFeatureQuickActions(
            activity = this,
            container = binding.featureQuickActionsContainer,
            globalKeysContainer = binding.bodycamGlobalKeysContainer,
            coordinator = coordinator
        )
        binding.physicalKeysToggleTitleText.text =
            if (binding.bodycamGlobalKeysContainer.visibility == View.VISIBLE) {
                "全局物理按键与 Fn 组合键"
            } else {
                "物理按键设置"
            }
        ThemeHelper.applyViewTree(binding.root, isLightTheme)
        restoreInputs()
        setupListeners()
        observeHost()
    }

    override fun onResume() {
        super.onResume()
        if (ThemeHelper.isLightTheme(this) != isLightTheme) {
            recreate()
            return
        }
        RadioSessionHost.refreshEnvironment(this)
    }

    override fun finish() {
        coordinator.cancelAnyKeyLearning()
        super.finish()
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

    private fun restoreInputs() {
        val store = AppSettingsStore.fromContext(this)
        val vis = store.loadModuleVisibility(
            defaults = editionProfile.layoutPolicy.defaultModuleVisibility
        )
        suppressVisibilityEvents = true
        binding.checkShowMeters.isChecked = vis.showMeters
        binding.checkShowScope.isChecked = vis.showScope
        binding.checkShowControls.isChecked = vis.showFunctionsAndLevels
        binding.checkShowTouchPtt.isChecked = vis.showTouchPtt
        binding.checkMicPrewarm.isChecked = store.loadMicPrewarmEnabled()
        suppressVisibilityEvents = false

        val defaultScopeFps = editionProfile.layoutPolicy.defaultScopeFps
        val savedFps = store.loadScopeFps(defaultScopeFps)
        suppressScopeFpsEvents = true
        binding.scopeFpsSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ScopeFpsOption.entries.map { it.label }
        )
        val fpsIdx = ScopeFpsOption.entries.indexOf(savedFps).coerceAtLeast(0)
        binding.scopeFpsSpinner.setSelection(fpsIdx, false)
        suppressScopeFpsEvents = false
    }

    private fun setupListeners() {
        binding.backButton.setOnClickListener { finish() }
        binding.btnOpenFavorites.setOnClickListener {
            FavoriteChannelsDialog.show(this, coordinator, isLightTheme)
        }
        binding.btnOpenVoiceReplay.setOnClickListener {
            VoiceReplayDialog.show(this, coordinator, isLightTheme)
        }
        binding.btnOpenSwrSweep.setOnClickListener {
            SwrSweepDialog.show(this, coordinator, isLightTheme)
        }

        binding.themeDarkButton.setOnClickListener { switchTheme(AppThemeMode.DARK) }
        binding.themeLightButton.setOnClickListener { switchTheme(AppThemeMode.LIGHT) }
        styleToggle(binding.themeDarkButton, !isLightTheme)
        styleToggle(binding.themeLightButton, isLightTheme)

        val onVisibilityChanged = { _: View, _: Boolean ->
            if (!suppressVisibilityEvents) {
                RadioSessionHost.updateModuleVisibility(
                    this,
                    MainModuleVisibility(
                        showMeters = binding.checkShowMeters.isChecked,
                        showScope = binding.checkShowScope.isChecked,
                        showFunctionsAndLevels = binding.checkShowControls.isChecked,
                        showTouchPtt = binding.checkShowTouchPtt.isChecked
                    )
                )
            }
        }
        binding.checkShowMeters.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowScope.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowControls.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowTouchPtt.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkMicPrewarm.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressVisibilityEvents) {
                coordinator.setMicPrewarmEnabled(isChecked)
            }
        }

        binding.scopeFpsSpinnerBox.setOnClickListener { binding.scopeFpsSpinner.performClick() }
        binding.scopeFpsSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressScopeFpsEvents) return
                val option = ScopeFpsOption.entries.getOrNull(position) ?: return
                coordinator.setScopeFps(option.fps)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.txMeterHeaderRow.setOnClickListener {
            txMeterExpanded = !txMeterExpanded
            binding.txMeterConfigContainer.visibility =
                if (txMeterExpanded) View.VISIBLE else View.GONE
            binding.txMeterToggleTitleText.text =
                if (txMeterExpanded) "多用表发射指标配置（点击收起）" else "多用表发射指标配置（点击展开）"
            binding.txMeterToggleArrowText.text = if (txMeterExpanded) "▲" else "▼"
        }

        binding.controlLevelHeaderRow.setOnClickListener {
            controlLevelExpanded = !controlLevelExpanded
            binding.controlLevelConfigContainer.visibility =
                if (controlLevelExpanded) View.VISIBLE else View.GONE
            binding.controlLevelToggleTitleText.text =
                if (controlLevelExpanded) "功能与电平参数配置（点击收起）" else "功能与电平参数配置（点击展开）"
            binding.controlLevelToggleArrowText.text = if (controlLevelExpanded) "▲" else "▼"
        }

        binding.repeaterHeaderRow.setOnClickListener {
            repeaterExpanded = !repeaterExpanded
            binding.repeaterContentContainer.visibility =
                if (repeaterExpanded) View.VISIBLE else View.GONE
            binding.repeaterToggleArrowText.text = if (repeaterExpanded) "▲" else "▼"
        }

        binding.physicalKeysHeaderRow.setOnClickListener {
            physicalKeysExpanded = !physicalKeysExpanded
            binding.physicalKeysContentContainer.visibility =
                if (physicalKeysExpanded) View.VISIBLE else View.GONE
            binding.physicalKeysToggleArrowText.text = if (physicalKeysExpanded) "▲" else "▼"
        }

        binding.primaryPttLearnButton.setOnClickListener {
            coordinator.toggleLearnPrimaryPtt()
        }
        binding.primaryPttClearButton.setOnClickListener {
            if (coordinator.clearPrimaryPtt()) {
                toast("已清除主实体 PTT 绑定")
            }
        }
        binding.primaryPttLockButton.setOnClickListener {
            val nextLocked = !coordinator.uiState.value.primaryPtt.locked
            coordinator.setPrimaryPttLocked(nextLocked)
            toast(if (nextLocked) "主 PTT 已锁定（防误操作）" else "主 PTT 已解锁（可检测绑定/清除）")
        }

        setupCustomSlotButtons(1, binding.slot1ActionButton, binding.slot1LearnButton, binding.slot1ClearButton)
        setupCustomSlotButtons(2, binding.slot2ActionButton, binding.slot2LearnButton, binding.slot2ClearButton)
        setupCustomSlotButtons(3, binding.slot3ActionButton, binding.slot3LearnButton, binding.slot3ClearButton)
        setupCustomSlotButtons(4, binding.slot4ActionButton, binding.slot4LearnButton, binding.slot4ClearButton)

        setupTxMeterControls()
        setupControlLevelControls()
        RepeaterModuleBinder.bind(this, binding, coordinator)
    }

    private fun setupCustomSlotButtons(
        slotIndex: Int,
        actionButton: Button,
        learnButton: Button,
        clearButton: Button
    ) {
        actionButton.setOnClickListener { showCustomActionDialog(slotIndex) }
        learnButton.setOnClickListener { coordinator.toggleLearnCustomSlot(slotIndex) }
        clearButton.setOnClickListener {
            coordinator.clearCustomSlot(slotIndex)
            toast("已清空通道 $slotIndex")
        }
    }

    private fun formatCustomActionLabel(
        action: CustomKeyAction,
        txSlots: List<TxAudioSlotConfig>
    ): String = CustomKeyActionPickerDialog.formatActionLabel(action, txSlots)

    private fun showCustomActionDialog(slotIndex: Int) {
        val s = coordinator.uiState.value
        val currentAction = s.customSlots.firstOrNull { it.slotIndex == slotIndex }?.action
            ?: CustomKeyAction.NONE
        CustomKeyActionPickerDialog.show(
            context = this,
            title = "选择通道 $slotIndex 功能",
            currentAction = currentAction,
            txAudioSlots = s.txAudioSlots,
            isLightTheme = isLightTheme,
            onSelected = { action ->
                coordinator.setCustomSlotAction(slotIndex, action)
            }
        )
    }

    private fun setupControlLevelControls() {
        val countButtons = listOf(
            binding.controlLevelCount1Button to 1,
            binding.controlLevelCount2Button to 2,
            binding.controlLevelCount3Button to 3,
            binding.controlLevelCount4Button to 4
        )
        for ((button, count) in countButtons) {
            button.setOnClickListener {
                val s = coordinator.uiState.value
                coordinator.setControlLevelConfig(count, s.controlLevelItems)
            }
        }
        val itemButtons = listOf(
            binding.controlLevelAfButton to ControlLevelItem.AF,
            binding.controlLevelRfButton to ControlLevelItem.RF,
            binding.controlLevelSqlButton to ControlLevelItem.SQL,
            binding.controlLevelPwrButton to ControlLevelItem.PWR
        )
        for ((button, item) in itemButtons) {
            button.setOnClickListener {
                val s = coordinator.uiState.value
                val current = s.controlLevelItems.toMutableList()
                if (item in current) {
                    if (current.size <= 1) {
                        toast("至少保留 1 项电平参数")
                        return@setOnClickListener
                    }
                    current.remove(item)
                    coordinator.setControlLevelConfig(s.controlLevelCount, current)
                } else {
                    if (current.size >= s.controlLevelCount) {
                        current.removeAt(current.lastIndex)
                    }
                    current.add(item)
                    coordinator.setControlLevelConfig(s.controlLevelCount, current)
                }
            }
        }
    }

    private fun setupTxMeterControls() {
        binding.txMeterCount2Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(2, s.txMeterIds)
        }
        binding.txMeterCount3Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(3, s.txMeterIds)
        }
        val meterButtons = listOf(
            binding.txMeterPoButton to MeterId.POWER,
            binding.txMeterSwrButton to MeterId.SWR,
            binding.txMeterAlcButton to MeterId.ALC,
            binding.txMeterIdButton to MeterId.ID,
            binding.txMeterVdButton to MeterId.VD,
            binding.txMeterCmpButton to MeterId.COMP
        )
        for ((button, meterId) in meterButtons) {
            button.setOnClickListener {
                val s = coordinator.uiState.value
                val current = s.txMeterIds.toMutableList()
                if (meterId in current) {
                    if (current.size <= 1) {
                        toast("至少保留 1 项发射指标")
                        return@setOnClickListener
                    }
                    current.remove(meterId)
                    coordinator.setTxMeterConfig(s.txMeterCount, current)
                } else {
                    if (current.size >= s.txMeterCount) {
                        current.removeAt(current.lastIndex)
                    }
                    current.add(meterId)
                    coordinator.setTxMeterConfig(s.txMeterCount, current)
                }
            }
        }
    }

    private fun observeHost() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coordinator.uiState.collect { renderState(it) }
                }
                launch {
                    RadioSessionHost.toastEvents.collect { msg ->
                        toast(msg)
                    }
                }
                launch {
                    coordinator.openFavoritesEvents.collect {
                        FavoriteChannelsDialog.show(this@FeatureSettingsActivity, coordinator, isLightTheme)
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
            TransportKind.BLUETOOTH_SPP -> "蓝牙 SPP 仅控制 ($addrTag)"
            null -> "链路未选择"
        }
        binding.featureLinkSummaryText.text = "$linkLabel | $kindLabel"

        if (!suppressVisibilityEvents) {
            suppressVisibilityEvents = true
            if (binding.checkShowMeters.isChecked != s.showMeters) binding.checkShowMeters.isChecked = s.showMeters
            if (binding.checkShowScope.isChecked != s.showScope) binding.checkShowScope.isChecked = s.showScope
            if (binding.checkShowControls.isChecked != s.showFunctionsAndLevels) {
                binding.checkShowControls.isChecked = s.showFunctionsAndLevels
            }
            if (binding.checkShowTouchPtt.isChecked != s.showTouchPtt) {
                binding.checkShowTouchPtt.isChecked = s.showTouchPtt
            }
            if (binding.checkMicPrewarm.isChecked != s.micPrewarmEnabled) {
                binding.checkMicPrewarm.isChecked = s.micPrewarmEnabled
            }
            suppressVisibilityEvents = false
        }

        val expectedFpsIdx = ScopeFpsOption.entries.indexOfFirst { it.fps == s.scopeFps }
        if (!suppressScopeFpsEvents && expectedFpsIdx >= 0 && binding.scopeFpsSpinner.selectedItemPosition != expectedFpsIdx) {
            suppressScopeFpsEvents = true
            binding.scopeFpsSpinner.setSelection(expectedFpsIdx, false)
            suppressScopeFpsEvents = false
        }

        styleToggle(binding.txMeterCount2Button, s.txMeterCount == 2)
        styleToggle(binding.txMeterCount3Button, s.txMeterCount == 3)
        styleToggle(binding.txMeterPoButton, MeterId.POWER in s.txMeterIds)
        styleToggle(binding.txMeterSwrButton, MeterId.SWR in s.txMeterIds)
        styleToggle(binding.txMeterAlcButton, MeterId.ALC in s.txMeterIds)
        styleToggle(binding.txMeterIdButton, MeterId.ID in s.txMeterIds)
        styleToggle(binding.txMeterVdButton, MeterId.VD in s.txMeterIds)
        styleToggle(binding.txMeterCmpButton, MeterId.COMP in s.txMeterIds)

        styleToggle(binding.controlLevelCount1Button, s.controlLevelCount == 1)
        styleToggle(binding.controlLevelCount2Button, s.controlLevelCount == 2)
        styleToggle(binding.controlLevelCount3Button, s.controlLevelCount == 3)
        styleToggle(binding.controlLevelCount4Button, s.controlLevelCount == 4)
        styleToggle(binding.controlLevelAfButton, ControlLevelItem.AF in s.controlLevelItems)
        styleToggle(binding.controlLevelRfButton, ControlLevelItem.RF in s.controlLevelItems)
        styleToggle(binding.controlLevelSqlButton, ControlLevelItem.SQL in s.controlLevelItems)
        styleToggle(binding.controlLevelPwrButton, ControlLevelItem.PWR in s.controlLevelItems)

        val ptt = s.primaryPtt
        binding.primaryPttLockText.text = editionProfile.pttKeyPolicy.formatSettingsPrimaryPttSummary(ptt)
        binding.primaryPttLearnButton.text = if (s.learningPrimaryPtt) "取消检测" else "检测绑定"
        binding.primaryPttLearnButton.isEnabled = !ptt.locked
        binding.primaryPttLearnButton.alpha = if (ptt.locked) 0.42f else 1.0f
        styleToggle(binding.primaryPttLearnButton, s.learningPrimaryPtt)

        binding.primaryPttClearButton.isEnabled = !ptt.locked
        binding.primaryPttClearButton.alpha = if (ptt.locked) 0.42f else 1.0f

        binding.primaryPttLockButton.text = if (ptt.locked) "已锁定" else "已解锁"
        styleToggle(binding.primaryPttLockButton, ptt.locked)

        val slotViews = listOf(
            Triple(binding.slot1KeyText, binding.slot1ActionButton, binding.slot1LearnButton),
            Triple(binding.slot2KeyText, binding.slot2ActionButton, binding.slot2LearnButton),
            Triple(binding.slot3KeyText, binding.slot3ActionButton, binding.slot3LearnButton),
            Triple(binding.slot4KeyText, binding.slot4ActionButton, binding.slot4LearnButton)
        )
        s.customSlots.forEachIndexed { idx, slot ->
            val views = slotViews.getOrNull(idx) ?: return@forEachIndexed
            val isLearning = s.learningSlot == slot.slotIndex
            views.first.text = "通道 ${slot.slotIndex}：${slot.keyDisplayLabel()}"
            views.second.text = formatCustomActionLabel(slot.action, s.txAudioSlots)
            styleToggle(views.second, slot.action != CustomKeyAction.NONE)
            views.third.text = if (isLearning) "取消" else "录键"
            styleToggle(views.third, isLearning)
        }

        RepeaterModuleBinder.render(binding, coordinator)
    }

    private fun switchTheme(mode: AppThemeMode) {
        val store = AppSettingsStore.fromContext(this)
        if (store.loadThemeMode() == mode) return
        store.saveThemeMode(mode)
        recreate()
    }

    private fun styleToggle(button: Button, active: Boolean) {
        ThemeHelper.styleToggleButton(button, active, isLightTheme)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
