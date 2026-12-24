package com.ic705.app

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.databinding.ActivityFeatureSettingsBinding
import com.ic705.audio.ClassicTailTone
import com.ic705.audio.TxTailMode
import com.ic705.audio.TxTailTiming
import com.ic705.audio.TxTailToneSynthesizer
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath
import com.ic705.protocol.mdc1200.DtmfAniEncoder
import com.ic705.protocol.mdc1200.FiveToneZvei1Encoder
import com.ic705.protocol.mdc1200.Mdc1200Encoder
import com.ic705.protocol.mdc1200.MdcTimingParams
import com.ic705.protocol.mdc1200.SignalingStandard
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.state.TxState
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「功能设置」独立页面：重构为 IC-705 原厂 MENU 图标磁贴菜单。
 * - bodycam：2 列 × 3 行（每页 6 格，共 2 页），一屏展示无需滚动；
 * - generic：3 列 × 3 行（每页 9 格，共 1 页），经 [AppEditionProfile.menuGridColumns] 注入。
 * 4 个配置子页（发射尾音 / 中继设置 / 实体按键 / 主屏模块）默认全部展开，通过 VIEW_GONE/VISIBLE 无动画切换。
 */
class FeatureSettingsActivity : AppCompatActivity() {

    private enum class ActiveView {
        MENU,
        TX_TAIL,
        REPEATER,
        PHYSICAL_KEYS,
        MAIN_MODULES
    }

    private lateinit var binding: ActivityFeatureSettingsBinding
    private val editionProfile
        get() = RadioSessionHost.editionProfile
    private val coordinator: RadioSessionCoordinator
        get() = RadioSessionHost.coordinator

    private var suppressVisibilityEvents = false
    private var suppressScopeFpsEvents = false
    private var txMeterExpanded = true
    private var controlLevelExpanded = true
    private var suppressTxTailEvents = false
    private var pendingTxTailAudioPickerAfterPerm = false
    private var isLightTheme = false
    private var activeView = ActiveView.MENU
    private var currentPage = 0
    private var lastBluetoothModeFlag: Boolean? = null
    private var physicalKeysSubpageTitle: String = "实体按键与 Fn 组合键"
    private val tileBadgeViews = mutableMapOf<IcomMenuTarget, TextView>()
    private var channelLibraryPanelBinder: ChannelLibraryPanelBinder? = null
    private var lastRenderedModuleOrder: List<MainPanelModule>? = null
    private lateinit var channelBackupController: ChannelLibraryBackupController

    private val pickTxTailAudioDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        handleSelectedTxTailAudioUri(uri, persistable = true)
    }

    private val pickTxTailAudioGetLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        handleSelectedTxTailAudioUri(uri, persistable = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = ThemeHelper.applyActivityTheme(this)
        super.onCreate(savedInstanceState)
        channelBackupController = ChannelLibraryBackupController(this) { coordinator }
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
        physicalKeysSubpageTitle =
            if (binding.bodycamGlobalKeysContainer.visibility == View.VISIBLE) {
                getString(R.string.icom_menu_subpage_physical_keys_title)
            } else {
                getString(R.string.icom_menu_subpage_physical_keys_generic_title)
            }

        if (savedInstanceState != null) {
            currentPage = savedInstanceState.getInt(STATE_CURRENT_PAGE, 0)
            val savedView = savedInstanceState.getString(STATE_ACTIVE_VIEW)
            activeView = ActiveView.entries.firstOrNull { it.name == savedView } ?: ActiveView.MENU
        }

        ThemeHelper.applyViewTree(binding.root, isLightTheme)
        if (isLightTheme) {
            binding.menuBackIcon.setColorFilter(
                ContextCompat.getColor(this, R.color.ic705_light_text_primary)
            )
            binding.menuPageBadgeText.setTextColor(
                ContextCompat.getColor(this, R.color.ic705_light_cyan_dark)
            )
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })
        restoreInputs()
        setupListeners()
        channelLibraryPanelBinder = ChannelLibraryPanelBinder(
            activity = this,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            container = binding.channelLibraryRepeaterContainer,
            onBackupClick = { channelBackupController.showBackupDialog() }
        )
        channelLibraryPanelBinder?.render(coordinator.uiState.value)
        renderMenuGrid()
        applyActiveView(activeView)
        observeHost()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_PAGE, currentPage)
        outState.putString(STATE_ACTIVE_VIEW, activeView.name)
    }

    private fun handleBackNavigation() {
        if (activeView != ActiveView.MENU) {
            coordinator.cancelAnyKeyLearning()
            applyActiveView(ActiveView.MENU)
        } else {
            finish()
        }
    }

    private fun applyActiveView(target: ActiveView) {
        activeView = target
        binding.menuGridLayer.visibility = if (target == ActiveView.MENU) View.VISIBLE else View.GONE
        binding.subpageTxTail.visibility = if (target == ActiveView.TX_TAIL) View.VISIBLE else View.GONE
        binding.subpageRepeater.visibility = if (target == ActiveView.REPEATER) View.VISIBLE else View.GONE
        binding.subpagePhysicalKeys.visibility = if (target == ActiveView.PHYSICAL_KEYS) View.VISIBLE else View.GONE
        binding.subpageMainModules.visibility = if (target == ActiveView.MAIN_MODULES) View.VISIBLE else View.GONE

        when (target) {
            ActiveView.MENU -> {
                binding.menuHeaderTitleText.text = getString(R.string.icom_menu_title)
                val cols = editionProfile.menuGridColumns
                val rows = editionProfile.menuGridRows
                val totalPages = IcomMenuCatalog.pageCount(
                    IcomMenuCatalog.defaultItems.size,
                    IcomMenuCatalog.pageSize(cols, rows)
                )
                val showPaging = IcomMenuCatalog.shouldShowPageIndicators(totalPages)
                binding.menuPageBadgeText.visibility = if (showPaging) View.VISIBLE else View.INVISIBLE
                binding.menuPageDotsContainer.visibility = if (showPaging) View.VISIBLE else View.GONE
                binding.menuSubpageFooterHintText.visibility = View.GONE
                binding.menuPageBadgeText.text = "${IcomMenuCatalog.clampPageIndex(currentPage, totalPages) + 1}/$totalPages"
            }
            ActiveView.TX_TAIL -> {
                binding.menuHeaderTitleText.text = getString(R.string.icom_menu_subpage_tx_tail_title)
                binding.menuPageBadgeText.visibility = View.INVISIBLE
                binding.menuPageDotsContainer.visibility = View.GONE
                binding.menuSubpageFooterHintText.visibility = View.VISIBLE
                binding.menuSubpageFooterHintText.text = "MDC · 尾音信令"
                binding.subpageTxTail.scrollTo(0, 0)
            }
            ActiveView.REPEATER -> {
                binding.menuHeaderTitleText.text = getString(R.string.icom_menu_subpage_repeater_title)
                binding.menuPageBadgeText.visibility = View.INVISIBLE
                binding.menuPageDotsContainer.visibility = View.GONE
                binding.menuSubpageFooterHintText.visibility = View.VISIBLE
                binding.menuSubpageFooterHintText.text = "DUP · 中继设置"
                binding.subpageRepeater.scrollTo(0, 0)
            }
            ActiveView.PHYSICAL_KEYS -> {
                binding.menuHeaderTitleText.text = physicalKeysSubpageTitle
                binding.menuPageBadgeText.visibility = View.INVISIBLE
                binding.menuPageDotsContainer.visibility = View.GONE
                binding.menuSubpageFooterHintText.visibility = View.VISIBLE
                binding.menuSubpageFooterHintText.text = "KEY · 实体按键"
                binding.subpagePhysicalKeys.scrollTo(0, 0)
            }
            ActiveView.MAIN_MODULES -> {
                binding.menuHeaderTitleText.text = getString(R.string.icom_menu_subpage_main_modules_title)
                binding.menuPageBadgeText.visibility = View.INVISIBLE
                binding.menuPageDotsContainer.visibility = View.GONE
                binding.menuSubpageFooterHintText.visibility = View.VISIBLE
                binding.menuSubpageFooterHintText.text = "VIEW · 主屏模块"
                binding.subpageMainModules.scrollTo(0, 0)
            }
        }
    }

    private fun renderMenuGrid() {
        val cols = editionProfile.menuGridColumns.coerceAtLeast(1)
        val rows = editionProfile.menuGridRows.coerceAtLeast(1)
        val page = IcomMenuCatalog.buildPage(page = currentPage, columns = cols, rows = rows)
        currentPage = page.pageIndex

        val container = binding.menuGridContainer
        container.removeAllViews()
        tileBadgeViews.clear()

        val gapPx = resources.getDimensionPixelSize(R.dimen.ic705_menu_grid_gap)
        val gridPadPx = resources.getDimensionPixelSize(R.dimen.ic705_menu_grid_padding)
        val compactCentered = editionProfile.layoutPolicy.compactCenteredMenuGrid
        val compactRowHeightPx = if (compactCentered) {
            binding.menuGridLayer.gravity = Gravity.CENTER_VERTICAL
            container.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            val availW = (binding.menuGridLayer.width - binding.menuGridLayer.paddingLeft - binding.menuGridLayer.paddingRight)
                .takeIf { it > 0 }
                ?: (resources.displayMetrics.widthPixels - gridPadPx * 2)
            val availH = (binding.menuGridLayer.height - binding.menuGridLayer.paddingTop - binding.menuGridLayer.paddingBottom)
                .coerceAtLeast(0)
            IcomMenuCatalog.computeCompactRowHeightPx(
                availableWidthPx = availW,
                availableHeightPx = availH,
                columns = cols,
                rows = rows,
                gapPx = gapPx
            )
        } else {
            binding.menuGridLayer.gravity = Gravity.NO_GRAVITY
            container.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            0
        }
        val inflater = LayoutInflater.from(this)
        val isBtMode = coordinator.uiState.value.transportKind == TransportKind.BLUETOOTH_SPP
        lastBluetoothModeFlag = isBtMode

        for (r in 0 until rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = if (compactCentered) {
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        compactRowHeightPx
                    )
                } else {
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                }.apply {
                    if (r < rows - 1) bottomMargin = gapPx
                }
            }
            for (c in 0 until cols) {
                val index = r * cols + c
                val item = page.items.getOrNull(index)
                if (item != null) {
                    val tile = inflater.inflate(R.layout.item_icom_menu_tile, rowLayout, false)
                    val lp = (tile.layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0
                        height = LinearLayout.LayoutParams.MATCH_PARENT
                        weight = 1f
                        if (c < cols - 1) marginEnd = gapPx
                    }
                    tile.layoutParams = lp

                    val iconView = tile.findViewById<ImageView>(R.id.menuTileIcon)
                    val titleView = tile.findViewById<TextView>(R.id.menuTileTitleZh)
                    val codeView = tile.findViewById<TextView>(R.id.menuTileCodeEn)
                    val badgeView = tile.findViewById<TextView>(R.id.menuTileBadge)

                    iconView.setImageResource(resolveMenuIconRes(item.target))
                    titleView.text = item.titleZh
                    codeView.text = item.codeEn

                    if (isLightTheme) {
                        tile.setBackgroundResource(R.drawable.bg_light_icom_menu_tile)
                        titleView.setTextColor(ContextCompat.getColor(this, R.color.ic705_light_text_primary))
                        codeView.setTextColor(ContextCompat.getColor(this, R.color.ic705_light_cyan_dark))
                    }

                    if (item.requiresWifiHint) {
                        badgeView.text = getString(R.string.icom_menu_wifi_only_badge)
                        badgeView.visibility = if (isBtMode) View.VISIBLE else View.GONE
                        tileBadgeViews[item.target] = badgeView
                    } else {
                        badgeView.visibility = View.GONE
                    }

                    tile.setOnClickListener { onMenuItemClicked(item) }
                    rowLayout.addView(tile)
                } else {
                    val placeholder = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply {
                            if (c < cols - 1) marginEnd = gapPx
                        }
                        setBackgroundResource(
                            if (isLightTheme) R.color.ic705_light_bar_sub else R.drawable.bg_icom_menu_tile_empty
                        )
                        isClickable = false
                        isFocusable = false
                    }
                    rowLayout.addView(placeholder)
                }
            }
            container.addView(rowLayout)
        }

        renderPageDots(page.pageIndex, page.totalPages)
        if (activeView == ActiveView.MENU) {
            val showPaging = IcomMenuCatalog.shouldShowPageIndicators(page.totalPages)
            binding.menuPageBadgeText.visibility = if (showPaging) View.VISIBLE else View.INVISIBLE
            binding.menuPageDotsContainer.visibility = if (showPaging) View.VISIBLE else View.GONE
            binding.menuPageBadgeText.text = "${page.pageIndex + 1}/${page.totalPages}"
        }
    }

    private fun renderPageDots(activeIndex: Int, totalPages: Int) {
        val dotsContainer = binding.menuPageDotsContainer
        dotsContainer.removeAllViews()
        if (!IcomMenuCatalog.shouldShowPageIndicators(totalPages)) {
            dotsContainer.visibility = View.GONE
            return
        }
        val dotSize = resources.getDimensionPixelSize(R.dimen.ic705_menu_page_dot_size)
        val dotGap = resources.getDimensionPixelSize(R.dimen.ic705_menu_page_dot_gap)
        val dotTextSizePx = resources.getDimension(R.dimen.ic705_menu_page_dot_text_size)

        for (i in 0 until totalPages) {
            val isActive = i == activeIndex
            val dot = TextView(this).apply {
                text = (i + 1).toString()
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dotTextSizePx)
                setBackgroundResource(
                    if (isLightTheme) R.drawable.bg_light_icom_page_dot else R.drawable.bg_icom_page_dot
                )
                isSelected = isActive
                val textColorRes = when {
                    isActive && isLightTheme -> R.color.ic705_menu_light_page_dot_active_text
                    isActive -> R.color.ic705_menu_page_dot_active_text
                    isLightTheme -> R.color.ic705_menu_light_page_dot_inactive_text
                    else -> R.color.ic705_menu_page_dot_inactive_text
                }
                setTextColor(ContextCompat.getColor(this@FeatureSettingsActivity, textColorRes))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    if (i < totalPages - 1) marginEnd = dotGap
                }
                setOnClickListener {
                    if (currentPage != i) {
                        currentPage = i
                        renderMenuGrid()
                    }
                }
            }
            dotsContainer.addView(dot)
        }
    }

    private fun resolveMenuIconRes(target: IcomMenuTarget): Int = when (target) {
        IcomMenuTarget.PEAK_SENTINEL -> R.drawable.ic_icom_menu_peak
        IcomMenuTarget.CHANNEL_LIBRARY -> R.drawable.ic_icom_menu_channels
        IcomMenuTarget.SWR_SWEEP -> R.drawable.ic_icom_menu_swr
        IcomMenuTarget.VOICE_REPLAY -> R.drawable.ic_icom_menu_record
        IcomMenuTarget.SUBPAGE_TX_TAIL -> R.drawable.ic_icom_menu_mdc
        IcomMenuTarget.SUBPAGE_REPEATER -> R.drawable.ic_icom_menu_repeater
        IcomMenuTarget.SUBPAGE_PHYSICAL_KEYS -> R.drawable.ic_icom_menu_key
        IcomMenuTarget.SUBPAGE_MAIN_MODULES -> R.drawable.ic_icom_menu_view
        IcomMenuTarget.SETTINGS_ACTIVITY -> R.drawable.ic_icom_menu_set
    }

    private fun onMenuItemClicked(item: IcomMenuItem) {
        when (item.target) {
            IcomMenuTarget.PEAK_SENTINEL -> {
                DeltaFScanDialog.show(
                    this,
                    coordinator,
                    isLightTheme,
                    DeltaFScanDialog.DialogMode.PEAK_SENTINEL_ONLY,
                    initialTab = null
                )
            }
            IcomMenuTarget.CHANNEL_LIBRARY -> {
                ChannelLibraryDialog.show(this, coordinator, isLightTheme)
            }
            IcomMenuTarget.SWR_SWEEP -> {
                SwrSweepDialog.show(this, coordinator, isLightTheme)
            }
            IcomMenuTarget.VOICE_REPLAY -> {
                VoiceReplayDialog.show(this, coordinator, isLightTheme)
            }
            IcomMenuTarget.SUBPAGE_TX_TAIL -> {
                applyActiveView(ActiveView.TX_TAIL)
            }
            IcomMenuTarget.SUBPAGE_REPEATER -> {
                applyActiveView(ActiveView.REPEATER)
            }
            IcomMenuTarget.SUBPAGE_PHYSICAL_KEYS -> {
                applyActiveView(ActiveView.PHYSICAL_KEYS)
            }
            IcomMenuTarget.SUBPAGE_MAIN_MODULES -> {
                applyActiveView(ActiveView.MAIN_MODULES)
            }
            IcomMenuTarget.SETTINGS_ACTIVITY -> {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        }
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
        binding.checkShowQuickScan.isChecked = vis.showQuickScan
        binding.checkShowQuickPeak.isChecked = vis.showQuickPeak
        binding.checkShowQuickReplay.isChecked = vis.showQuickReplay
        binding.checkShowQuickVoiceSlots.isChecked = vis.showQuickVoiceSlots
        binding.checkMicPrewarm.isChecked = store.loadMicPrewarmEnabled()
        val ctrlVis = store.loadControlsItemVisibility()
        binding.checkCtrlPre.isChecked = ctrlVis.showPre
        binding.checkCtrlNb.isChecked = ctrlVis.showNb
        binding.checkCtrlNr.isChecked = ctrlVis.showNr
        binding.checkCtrlAnf.isChecked = ctrlVis.showAnf
        binding.checkCtrlComp.isChecked = ctrlVis.showComp
        binding.checkCtrlAtt.isChecked = ctrlVis.showAtt
        binding.checkCtrlAgc.isChecked = ctrlVis.showAgc
        binding.checkCtrlVox.isChecked = ctrlVis.showVox
        binding.checkCtrlMoni.isChecked = ctrlVis.showMoni
        binding.checkCtrlLock.isChecked = ctrlVis.showLock
        binding.checkCtrlAf.isChecked = ctrlVis.showAf
        binding.checkCtrlRf.isChecked = ctrlVis.showRf
        binding.checkCtrlSql.isChecked = ctrlVis.showSql
        binding.checkCtrlPwr.isChecked = ctrlVis.showPwr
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
        binding.backButton.setOnClickListener { handleBackNavigation() }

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
                        showTouchPtt = binding.checkShowTouchPtt.isChecked,
                        showQuickScan = binding.checkShowQuickScan.isChecked,
                        showQuickPeak = binding.checkShowQuickPeak.isChecked,
                        showQuickReplay = binding.checkShowQuickReplay.isChecked,
                        showQuickVoiceSlots = binding.checkShowQuickVoiceSlots.isChecked
                    )
                )
            }
        }
        binding.checkShowMeters.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowScope.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowControls.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowTouchPtt.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowQuickScan.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowQuickPeak.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowQuickReplay.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkShowQuickVoiceSlots.setOnCheckedChangeListener(onVisibilityChanged)
        binding.checkMicPrewarm.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressVisibilityEvents) {
                coordinator.setMicPrewarmEnabled(isChecked)
            }
        }
        binding.resetModuleOrderButton.setOnClickListener {
            coordinator.resetMainModuleOrder()
            toast("已恢复默认模块顺序")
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

        val onCtrlVisChanged = { _: View, _: Boolean ->
            if (!suppressVisibilityEvents) {
                coordinator.setControlsItemVisibility(
                    ControlsItemVisibility(
                        showPre = binding.checkCtrlPre.isChecked,
                        showNb = binding.checkCtrlNb.isChecked,
                        showNr = binding.checkCtrlNr.isChecked,
                        showAnf = binding.checkCtrlAnf.isChecked,
                        showComp = binding.checkCtrlComp.isChecked,
                        showAtt = binding.checkCtrlAtt.isChecked,
                        showAgc = binding.checkCtrlAgc.isChecked,
                        showVox = binding.checkCtrlVox.isChecked,
                        showMoni = binding.checkCtrlMoni.isChecked,
                        showLock = binding.checkCtrlLock.isChecked,
                        showAf = binding.checkCtrlAf.isChecked,
                        showRf = binding.checkCtrlRf.isChecked,
                        showSql = binding.checkCtrlSql.isChecked,
                        showPwr = binding.checkCtrlPwr.isChecked
                    )
                )
            }
        }
        listOf(
            binding.checkCtrlPre, binding.checkCtrlNb, binding.checkCtrlNr,
            binding.checkCtrlAnf, binding.checkCtrlComp, binding.checkCtrlAtt,
            binding.checkCtrlAgc, binding.checkCtrlVox, binding.checkCtrlMoni, binding.checkCtrlLock,
            binding.checkCtrlAf, binding.checkCtrlRf, binding.checkCtrlSql, binding.checkCtrlPwr
        ).forEach { it.setOnCheckedChangeListener(onCtrlVisChanged) }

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
        setupTxTailControls()
        RepeaterModuleBinder.bind(this, binding, coordinator)
    }

    private fun setupTxTailControls() {
        binding.checkTxTailEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressTxTailEvents) return@setOnCheckedChangeListener
            val cur = coordinator.uiState.value.txTailPrefs
            coordinator.setTxTailPrefs(cur.copy(enabled = isChecked))
        }
        binding.checkTxTailRxDecode.setOnCheckedChangeListener { _, isChecked ->
            if (suppressTxTailEvents) return@setOnCheckedChangeListener
            val cur = coordinator.uiState.value.txTailPrefs
            coordinator.setTxTailPrefs(cur.copy(rxDecodeEnabled = isChecked))
        }

        binding.txTailModeMdcBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(modeId = TxTailMode.MDC1200.id))
        }
        binding.txTailModeClassicBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(modeId = TxTailMode.CLASSIC_TONE.id))
        }
        binding.txTailModeLocalBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(modeId = TxTailMode.LOCAL_FILE.id))
        }

        binding.txTailTimingPostBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(timingId = TxTailTiming.POST_ID.id))
        }
        binding.txTailTimingPreBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(timingId = TxTailTiming.PRE_ID.id))
        }
        binding.txTailTimingBothBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(timingId = TxTailTiming.BOTH.id))
        }

        binding.txTailStdMdc1200Btn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(signalingStandardId = SignalingStandard.MDC1200.id))
        }
        binding.txTailStdMdc600Btn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(signalingStandardId = SignalingStandard.MDC600.id))
        }
        binding.txTailStdFleetSyncBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(signalingStandardId = SignalingStandard.FLEETSYNC_1200.id))
        }
        binding.txTailStdDtmfBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(signalingStandardId = SignalingStandard.DTMF_ANI.id))
        }
        binding.txTailStdFiveToneBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(signalingStandardId = SignalingStandard.FIVE_TONE_ZVEI1.id))
        }

        binding.txTailPktSingleBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(packetCount = 1))
        }
        binding.txTailPktDoubleBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(packetCount = 2))
        }

        binding.txTailToneQuindarBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.QUINDAR.id))
        }
        binding.txTailToneRogerBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.ROGER_BEEP.id))
        }
        binding.txTailToneTripleRogerBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.TRIPLE_ROGER.id))
        }
        binding.txTailToneTalkPermitBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.TALK_PERMIT.id))
        }
        binding.txTailToneCwKBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.CW_K.id))
        }
        binding.txTailToneCwBtn.setOnClickListener {
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(classicToneId = ClassicTailTone.CW_CALLSIGN.id))
        }

        binding.txTailApplyTextBtn.setOnClickListener {
            val cur = coordinator.uiState.value.txTailPrefs
            val std = SignalingStandard.fromId(cur.signalingStandardId)
            val raw = binding.txTailMdcIdInput.text?.toString().orEmpty()
            when (std) {
                SignalingStandard.MDC1200,
                SignalingStandard.MDC600,
                SignalingStandard.FLEETSYNC_1200 -> {
                    val normalized = runCatching { Mdc1200Encoder.normalizeUnitId(raw) }.getOrNull()
                    if (normalized == null) {
                        toast("请输入 4 位十六进制 ID（0-9 / A-F）")
                        return@setOnClickListener
                    }
                    binding.txTailMdcIdInput.setText(normalized)
                    coordinator.setTxTailPrefs(cur.copy(mdcUnitIdHex = normalized))
                    toast("已保存 ${std.label} ID：$normalized")
                }
                SignalingStandard.DTMF_ANI -> {
                    val normalized = runCatching { DtmfAniEncoder.normalizeCode(raw) }.getOrNull()
                    if (normalized == null) {
                        toast("请输入 4–8 位 DTMF 码（0-9 / A-D / * / #）")
                        return@setOnClickListener
                    }
                    binding.txTailMdcIdInput.setText(normalized)
                    coordinator.setTxTailPrefs(cur.copy(dtmfCode = normalized))
                    toast("已保存 DTMF 码：$normalized")
                }
                SignalingStandard.FIVE_TONE_ZVEI1 -> {
                    val normalized = runCatching { FiveToneZvei1Encoder.normalizeCode(raw) }.getOrNull()
                    if (normalized == null) {
                        toast("请输入 5 位数字（0-9）")
                        return@setOnClickListener
                    }
                    binding.txTailMdcIdInput.setText(normalized)
                    coordinator.setTxTailPrefs(cur.copy(fiveToneCode = normalized))
                    toast("已保存 5-Tone 码：$normalized")
                }
            }
        }

        binding.txTailApplyCallsignBtn.setOnClickListener {
            val call = binding.txTailCallsignInput.text?.toString().orEmpty().trim().uppercase().ifEmpty { "73" }
            binding.txTailCallsignInput.setText(call)
            coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(callsign = call))
            toast("已保存 CW 呼号：$call")
        }

        binding.txTailPickLocalBtn.setOnClickListener {
            launchTxTailLocalAudioPicker()
        }

        binding.txTailPretimeSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = (progress * MdcTimingParams.STEP_PRETIME_MS)
                    .coerceIn(MdcTimingParams.MIN_PRETIME_MS, MdcTimingParams.MAX_PRETIME_MS)
                binding.txTailPretimeText.text = "前导延时 Pretime：$ms ms"
                if (fromUser && !suppressTxTailEvents) {
                    coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(pretimeMs = ms))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.txTailPreambleSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val bytes = (progress * MdcTimingParams.STEP_PREAMBLE_BYTES)
                    .coerceIn(MdcTimingParams.MIN_PREAMBLE_BYTES, MdcTimingParams.MAX_PREAMBLE_BYTES)
                binding.txTailPreambleText.text = "同步前导 Preamble：$bytes 字节"
                if (fromUser && !suppressTxTailEvents) {
                    coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(preambleBytes = bytes))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.txTailPostHoldSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = (MdcTimingParams.MIN_POST_HOLD_MS + progress * MdcTimingParams.STEP_POST_HOLD_MS)
                    .coerceIn(MdcTimingParams.MIN_POST_HOLD_MS, MdcTimingParams.MAX_POST_HOLD_MS)
                binding.txTailPostHoldText.text = "尾音保持 Post-Hold：$ms ms"
                if (fromUser && !suppressTxTailEvents) {
                    coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(postHoldMs = ms))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.txTailCwWpmSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val wpm = (TxTailToneSynthesizer.CW_MIN_CUSTOM_WPM + progress)
                    .coerceIn(TxTailToneSynthesizer.CW_MIN_CUSTOM_WPM, TxTailToneSynthesizer.CW_MAX_CUSTOM_WPM)
                binding.txTailCwWpmText.text = "CW 语速：$wpm WPM"
                if (fromUser && !suppressTxTailEvents) {
                    coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(cwWpm = wpm))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.txTailLevelSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (20 + progress).coerceIn(20, 90)
                binding.txTailLevelText.text = "尾音电平：${pct}%"
                if (fromUser && !suppressTxTailEvents) {
                    coordinator.setTxTailPrefs(coordinator.uiState.value.txTailPrefs.copy(levelPercent = pct))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.txTailPreviewBtn.setOnClickListener {
            val ok = coordinator.previewTxTail()
            if (!ok) {
                toast("仅在空闲接收态且已连接 Wi-Fi 音频时允许试听")
            }
        }
    }

    private fun renderTxTailSection(s: RadioUiState) {
        val prefs = s.txTailPrefs
        suppressTxTailEvents = true
        if (binding.checkTxTailEnabled.isChecked != prefs.enabled) {
            binding.checkTxTailEnabled.isChecked = prefs.enabled
        }
        if (binding.checkTxTailRxDecode.isChecked != prefs.rxDecodeEnabled) {
            binding.checkTxTailRxDecode.isChecked = prefs.rxDecodeEnabled
        }
        val pretimeProg = (prefs.pretimeMs / MdcTimingParams.STEP_PRETIME_MS).coerceIn(0, 25)
        if (binding.txTailPretimeSeekBar.progress != pretimeProg) {
            binding.txTailPretimeSeekBar.progress = pretimeProg
        }
        binding.txTailPretimeText.text = "前导延时 Pretime：${prefs.pretimeMs} ms"

        val preambleProg = (prefs.preambleBytes / MdcTimingParams.STEP_PREAMBLE_BYTES).coerceIn(0, 20)
        if (binding.txTailPreambleSeekBar.progress != preambleProg) {
            binding.txTailPreambleSeekBar.progress = preambleProg
        }
        binding.txTailPreambleText.text = "同步前导 Preamble：${prefs.preambleBytes} 字节"

        val postHoldProg = ((prefs.postHoldMs - MdcTimingParams.MIN_POST_HOLD_MS) / MdcTimingParams.STEP_POST_HOLD_MS)
            .coerceIn(0, 8)
        if (binding.txTailPostHoldSeekBar.progress != postHoldProg) {
            binding.txTailPostHoldSeekBar.progress = postHoldProg
        }
        binding.txTailPostHoldText.text = "尾音保持 Post-Hold：${prefs.postHoldMs} ms"

        val cwWpmProg = (prefs.cwWpm - TxTailToneSynthesizer.CW_MIN_CUSTOM_WPM).coerceIn(0, 10)
        if (binding.txTailCwWpmSeekBar.progress != cwWpmProg) {
            binding.txTailCwWpmSeekBar.progress = cwWpmProg
        }
        binding.txTailCwWpmText.text = "CW 语速：${prefs.cwWpm} WPM"

        val expectedProgress = (prefs.levelPercent - 20).coerceIn(0, 70)
        if (binding.txTailLevelSeekBar.progress != expectedProgress) {
            binding.txTailLevelSeekBar.progress = expectedProgress
        }
        binding.txTailLevelText.text = "尾音电平：${prefs.levelPercent}%"
        suppressTxTailEvents = false

        val mode = TxTailMode.fromId(prefs.modeId)
        styleToggle(binding.txTailModeMdcBtn, mode == TxTailMode.MDC1200)
        styleToggle(binding.txTailModeClassicBtn, mode == TxTailMode.CLASSIC_TONE)
        styleToggle(binding.txTailModeLocalBtn, mode == TxTailMode.LOCAL_FILE)

        val timing = TxTailTiming.fromId(prefs.timingId)
        styleToggle(binding.txTailTimingPostBtn, timing == TxTailTiming.POST_ID)
        styleToggle(binding.txTailTimingPreBtn, timing == TxTailTiming.PRE_ID)
        styleToggle(binding.txTailTimingBothBtn, timing == TxTailTiming.BOTH)

        val std = SignalingStandard.fromId(prefs.signalingStandardId)
        styleToggle(binding.txTailStdMdc1200Btn, std == SignalingStandard.MDC1200)
        styleToggle(binding.txTailStdMdc600Btn, std == SignalingStandard.MDC600)
        styleToggle(binding.txTailStdFleetSyncBtn, std == SignalingStandard.FLEETSYNC_1200)
        styleToggle(binding.txTailStdDtmfBtn, std == SignalingStandard.DTMF_ANI)
        styleToggle(binding.txTailStdFiveToneBtn, std == SignalingStandard.FIVE_TONE_ZVEI1)

        styleToggle(binding.txTailPktSingleBtn, prefs.packetCount <= 1)
        styleToggle(binding.txTailPktDoubleBtn, prefs.packetCount >= 2)

        val isMskStd = std == SignalingStandard.MDC1200 ||
            std == SignalingStandard.MDC600 ||
            std == SignalingStandard.FLEETSYNC_1200
        binding.txTailPreambleContainer.visibility = if (isMskStd) View.VISIBLE else View.GONE

        val idLabel = when (std) {
            SignalingStandard.MDC1200,
            SignalingStandard.MDC600,
            SignalingStandard.FLEETSYNC_1200 -> "ID(4Hex):"
            SignalingStandard.DTMF_ANI -> "DTMF(4-8):"
            SignalingStandard.FIVE_TONE_ZVEI1 -> "5音(5位):"
        }
        binding.txTailIdLabelText.text = idLabel
        val targetIdValue = when (std) {
            SignalingStandard.DTMF_ANI -> prefs.dtmfCode
            SignalingStandard.FIVE_TONE_ZVEI1 -> prefs.fiveToneCode
            else -> prefs.mdcUnitIdHex
        }
        if (!binding.txTailMdcIdInput.hasFocus() && binding.txTailMdcIdInput.text?.toString() != targetIdValue) {
            binding.txTailMdcIdInput.setText(targetIdValue)
        }

        val tone = ClassicTailTone.fromId(prefs.classicToneId)
        styleToggle(binding.txTailToneQuindarBtn, tone == ClassicTailTone.QUINDAR)
        styleToggle(binding.txTailToneRogerBtn, tone == ClassicTailTone.ROGER_BEEP)
        styleToggle(binding.txTailToneTripleRogerBtn, tone == ClassicTailTone.TRIPLE_ROGER)
        styleToggle(binding.txTailToneTalkPermitBtn, tone == ClassicTailTone.TALK_PERMIT)
        styleToggle(binding.txTailToneCwKBtn, tone == ClassicTailTone.CW_K)
        styleToggle(binding.txTailToneCwBtn, tone == ClassicTailTone.CW_CALLSIGN)

        binding.txTailCwOptionsContainer.visibility =
            if (tone == ClassicTailTone.CW_K || tone == ClassicTailTone.CW_CALLSIGN) View.VISIBLE else View.GONE
        binding.txTailCwCallsignRow.visibility =
            if (tone == ClassicTailTone.CW_CALLSIGN) View.VISIBLE else View.GONE

        binding.txTailMdcOptionsRow.visibility = if (mode == TxTailMode.MDC1200) View.VISIBLE else View.GONE
        binding.txTailClassicOptionsContainer.visibility = if (mode == TxTailMode.CLASSIC_TONE) View.VISIBLE else View.GONE
        binding.txTailLocalOptionsRow.visibility = if (mode == TxTailMode.LOCAL_FILE) View.VISIBLE else View.GONE

        if (!binding.txTailCallsignInput.hasFocus() && binding.txTailCallsignInput.text?.toString() != prefs.callsign) {
            binding.txTailCallsignInput.setText(prefs.callsign)
        }
        binding.txTailLocalFileText.text = if (!prefs.localFileName.isNullOrBlank()) {
            "已选：${prefs.localFileName}"
        } else {
            "未选择本地短音频（≤3.0s）"
        }

        val canPreview = s.txState is TxState.Idle && !s.txTailPlaying
        binding.txTailPreviewBtn.isEnabled = canPreview
        binding.txTailPreviewBtn.alpha = if (canPreview) 1.0f else 0.45f
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun hasLegacyReadStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.M..Build.VERSION_CODES.S_V2) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestLegacyReadStoragePermission(openPickerOnGrant: Boolean) {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.M..Build.VERSION_CODES.S_V2) return
        pendingTxTailAudioPickerAfterPerm = openPickerOnGrant
        requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_TX_TAIL_READ_STORAGE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_TX_TAIL_READ_STORAGE) {
            val shouldOpen = pendingTxTailAudioPickerAfterPerm
            pendingTxTailAudioPickerAfterPerm = false
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
                if (shouldOpen) launchTxTailLocalAudioPicker()
            } else {
                toast("未授予存储权限，部分系统目录音频可能无法读取")
            }
        }
    }

    private fun launchTxTailLocalAudioPicker() {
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
                pickTxTailAudioDocLauncher.launch(arrayOf("audio/*"))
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
                pickTxTailAudioGetLauncher.launch("audio/*")
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Throwable) {
            }
        }

        // 精简 ROM（如 DSJ-HECH1A1 无 DocumentsUI）兜底：内置扫描本地音频文件
        showTxTailLocalAudioFallbackDialog()
    }

    private fun handleSelectedTxTailAudioUri(uri: Uri?, persistable: Boolean) {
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
        val displayName = queryDisplayName(uri) ?: uri.lastPathSegment ?: "本地音频"
        cacheAndApplyTxTailLocalAudio(uri, displayName)
    }

    @Suppress("DEPRECATION")
    private fun showTxTailLocalAudioFallbackDialog() {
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
                if (f.isFile && f.canRead() && f.extension.lowercase() in supportedExts) {
                    candidates.putIfAbsent(f.absolutePath, f)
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
            .setTitle("选择本地尾音文件（≤3.0s）")
            .setItems(labels) { _, which ->
                val chosen = list.getOrNull(which) ?: return@setItems
                cacheAndApplyTxTailLocalAudio(Uri.fromFile(chosen), chosen.name)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun cacheAndApplyTxTailLocalAudio(uri: Uri, displayName: String) {
        val current = coordinator.uiState.value.txTailPrefs
        lifecycleScope.launch {
            val frames = withContext(Dispatchers.IO) {
                coordinator.txTailAudioCache.cacheLocalAudioFromFile(
                    applicationContext,
                    uri.toString(),
                    current.levelPercent
                )
            }
            if (frames.isEmpty()) {
                toast("无法解码所选音频文件")
            } else {
                val updated = current.copy(
                    modeId = TxTailMode.LOCAL_FILE.id,
                    localFileUri = uri.toString(),
                    localFileName = displayName
                )
                coordinator.setTxTailPrefs(updated)
                toast("已缓存本地尾音：${frames.size * 20}ms")
            }
        }
    }

    companion object {
        private const val REQ_TX_TAIL_READ_STORAGE = 2002
        private const val MDC_MIN_DURATION_MS = 170
        private const val MDC_MAX_DURATION_MS = 450
        private const val STATE_CURRENT_PAGE = "state_menu_current_page"
        private const val STATE_ACTIVE_VIEW = "state_menu_active_view"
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

    private fun setupTxMeterControls() {
        val minCount = editionProfile.layoutPolicy.txMeterMinCount
        val maxCount = editionProfile.layoutPolicy.txMeterMaxCount
        binding.txMeterCount1Button.visibility = if (minCount <= 1) View.VISIBLE else View.GONE
        binding.txMeterCount2Button.visibility = if (2 in minCount..maxCount) View.VISIBLE else View.GONE
        binding.txMeterCount3Button.visibility = if (3 in minCount..maxCount) View.VISIBLE else View.GONE
        binding.txMeterCount4Button.visibility = if (4 in minCount..maxCount) View.VISIBLE else View.GONE
        binding.txMeterCount5Button.visibility = if (5 in minCount..maxCount) View.VISIBLE else View.GONE
        binding.txMeterCount6Button.visibility = if (maxCount >= 6) View.VISIBLE else View.GONE

        binding.txMeterCount1Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(1, s.txMeterIds)
        }
        binding.txMeterCount2Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(2, s.txMeterIds)
        }
        binding.txMeterCount3Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(3, s.txMeterIds)
        }
        binding.txMeterCount4Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(4, s.txMeterIds)
        }
        binding.txMeterCount5Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(5, s.txMeterIds)
        }
        binding.txMeterCount6Button.setOnClickListener {
            val s = coordinator.uiState.value
            coordinator.setTxMeterConfig(6, s.txMeterIds)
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
                        ChannelLibraryDialog.show(this@FeatureSettingsActivity, coordinator, isLightTheme)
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
        binding.featureLinkSummaryText.text = "$linkLabel | $kindLabel"

        val isBtMode = s.transportKind == TransportKind.BLUETOOTH_SPP
        if (lastBluetoothModeFlag != isBtMode) {
            lastBluetoothModeFlag = isBtMode
            val vis = if (isBtMode) View.VISIBLE else View.GONE
            tileBadgeViews.values.forEach { it.visibility = vis }
        }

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
            if (binding.checkShowQuickScan.isChecked != s.showQuickScan) {
                binding.checkShowQuickScan.isChecked = s.showQuickScan
            }
            if (binding.checkShowQuickPeak.isChecked != s.showQuickPeak) {
                binding.checkShowQuickPeak.isChecked = s.showQuickPeak
            }
            if (binding.checkShowQuickReplay.isChecked != s.showQuickReplay) {
                binding.checkShowQuickReplay.isChecked = s.showQuickReplay
            }
            if (binding.checkShowQuickVoiceSlots.isChecked != s.showQuickVoiceSlots) {
                binding.checkShowQuickVoiceSlots.isChecked = s.showQuickVoiceSlots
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

        styleToggle(binding.txMeterCount1Button, s.txMeterCount == 1)
        styleToggle(binding.txMeterCount2Button, s.txMeterCount == 2)
        styleToggle(binding.txMeterCount3Button, s.txMeterCount == 3)
        styleToggle(binding.txMeterCount4Button, s.txMeterCount == 4)
        styleToggle(binding.txMeterCount5Button, s.txMeterCount == 5)
        styleToggle(binding.txMeterCount6Button, s.txMeterCount == 6)
        styleToggle(binding.txMeterPoButton, MeterId.POWER in s.txMeterIds)
        styleToggle(binding.txMeterSwrButton, MeterId.SWR in s.txMeterIds)
        styleToggle(binding.txMeterAlcButton, MeterId.ALC in s.txMeterIds)
        styleToggle(binding.txMeterIdButton, MeterId.ID in s.txMeterIds)
        styleToggle(binding.txMeterVdButton, MeterId.VD in s.txMeterIds)
        styleToggle(binding.txMeterCmpButton, MeterId.COMP in s.txMeterIds)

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
        channelLibraryPanelBinder?.render(s)
        renderModuleOrderSection(s.mainModuleOrder)
        renderTxTailSection(s)
    }

    private fun renderModuleOrderSection(order: List<MainPanelModule>) {
        if (lastRenderedModuleOrder == order) return
        lastRenderedModuleOrder = order
        val container = binding.moduleOrderListContainer
        container.layoutTransition = null
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val miniH = resources.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
            .coerceAtLeast((34 * density).toInt())
        val miniW = (38 * density).toInt()
        val gapPx = (4 * density).toInt()
        val primaryColor = ContextCompat.getColor(
            this,
            if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )
        val captionPx = resources.getDimension(R.dimen.ic705_body_text_size)

        order.forEachIndexed { idx, mod ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (3 * density).toInt(), 0, (3 * density).toInt())
                layoutTransition = null
            }
            val labelTv = TextView(this).apply {
                text = "${idx + 1}. ${mod.label}"
                setTextColor(primaryColor)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, captionPx)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            fun mkMoveBtn(symbol: String, enabled: Boolean) = Button(this).apply {
                text = symbol
                minWidth = 0
                minimumWidth = 0
                minHeight = miniH
                minimumHeight = miniH
                includeFontPadding = false
                setPadding(0, 0, 0, 0)
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.35f
                ThemeHelper.styleToggleButton(this, active = false, isLight = isLightTheme)
            }
            val upBtn = mkMoveBtn("↑", idx > 0).apply {
                setOnClickListener { coordinator.moveMainModuleUp(mod) }
            }
            val downBtn = mkMoveBtn("↓", idx < order.lastIndex).apply {
                setOnClickListener { coordinator.moveMainModuleDown(mod) }
            }
            row.addView(labelTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = gapPx
            })
            row.addView(upBtn, LinearLayout.LayoutParams(miniW, miniH).apply { marginEnd = gapPx })
            row.addView(downBtn, LinearLayout.LayoutParams(miniW, miniH))
            container.addView(row)
        }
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
