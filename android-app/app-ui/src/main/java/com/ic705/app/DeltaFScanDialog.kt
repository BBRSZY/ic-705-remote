package com.ic705.app

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ic705.app.ui.IcomCheckBoxView
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.protocol.civ.DeltaFSpan
import com.ic705.protocol.favorites.ChannelScanScope
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.scanner.DeltaFHit
import com.ic705.protocol.scanner.DeltaFScanStatus
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.scanner.ScannerStatus
import com.ic705.protocol.scanner.ScannerStopReason
import com.ic705.protocol.scope.SpectrumPeakDetector
import com.ic705.protocol.transport.LinkState
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * ∂F 硬件周边快扫 & 频谱寻峰哨兵全屏页面：
 * - 复用 IcomFullScreenPage（#383C40 顶栏 + #000000 纯黑液晶底，@color/... 无动画防花屏）；
 * - 上半区：硬件级 ∂F 周边快扫（±5k..±1M 跨度、Fine/恢复开关、启停与命中列表一键写入 F1 收藏夹）；
 * - 下半区：Wi-Fi 频谱寻峰与抓台哨兵（蓝牙 SPP 模式下自动隐藏，绝不留假入口）。
 */
object DeltaFScanDialog {

    enum class DialogMode {
        DF_SCAN_ONLY,
        PEAK_SENTINEL_ONLY
    }

    enum class ScanHubTab {
        PEAK_WATERFALL,
        CHANNEL_SCAN
    }

    private var activeHubDialogRef: WeakReference<Dialog>? = null
    private var activeDfDialogRef: WeakReference<Dialog>? = null
    private var lastSelectedHubTab: ScanHubTab = ScanHubTab.PEAK_WATERFALL
    private var savedSpan: DeltaFSpan = DeltaFSpan.SPAN_50K
    private var savedFine: Boolean = false
    private var savedResume: Boolean = true

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean,
        mode: DialogMode = DialogMode.DF_SCAN_ONLY,
        initialTab: ScanHubTab? = null
    ) {
        val currentRef = if (mode == DialogMode.DF_SCAN_ONLY) activeDfDialogRef else activeHubDialogRef
        val existing = currentRef?.get()
        if (existing != null && existing.isShowing) {
            return
        }

        val res = activity.resources
        val density = res.displayMetrics.density
        val hPadPx = (10 * density).toInt()
        val gapPx = (6 * density).toInt()
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val captionTextPx = res.getDimension(R.dimen.ic705_caption_text_size)
        val btnTextPx = res.getDimension(R.dimen.ic705_dialog_btn_text_size)
        val compactBtnH = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
            .coerceAtLeast((36 * density).toInt())

        val primaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )
        val secondaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )
        val cyanColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_cyan_glow
        )
        val warnColor = ContextCompat.getColor(activity, R.color.ic705_warn)

        val bodyRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
            layoutTransition = null
        }

        // 顶部轻量页签栏（仅合并页 PEAK_SENTINEL_ONLY 显示：「瀑布寻峰 | 信道扫频」，零动画切换）
        var activeTab = initialTab ?: lastSelectedHubTab
        if (initialTab != null && mode == DialogMode.PEAK_SENTINEL_ONLY) {
            lastSelectedHubTab = initialTab
        }
        var onTabChanged: (() -> Unit)? = null
        var tabPeakBtn: Button? = null
        var tabScanBtn: Button? = null
        if (mode == DialogMode.PEAK_SENTINEL_ONLY) {
            val tabRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(hPadPx, (6 * density).toInt(), hPadPx, (6 * density).toInt())
                layoutTransition = null
            }
            val peakTab = Button(activity).apply {
                text = "瀑布寻峰"
                minHeight = compactBtnH
                minimumHeight = compactBtnH
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    if (activeTab != ScanHubTab.PEAK_WATERFALL) {
                        activeTab = ScanHubTab.PEAK_WATERFALL
                        lastSelectedHubTab = activeTab
                        onTabChanged?.invoke()
                    }
                }
            }
            val scanTab = Button(activity).apply {
                text = "信道扫频"
                minHeight = compactBtnH
                minimumHeight = compactBtnH
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    if (activeTab != ScanHubTab.CHANNEL_SCAN) {
                        activeTab = ScanHubTab.CHANNEL_SCAN
                        lastSelectedHubTab = activeTab
                        onTabChanged?.invoke()
                    }
                }
            }
            tabPeakBtn = peakTab
            tabScanBtn = scanTab
            tabRow.addView(peakTab, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = gapPx })
            tabRow.addView(scanTab, LinearLayout.LayoutParams(0, compactBtnH, 1f))
            bodyRoot.addView(tabRow)
            bodyRoot.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
        }

        val scrollView = ScrollView(activity).apply {
            layoutTransition = null
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPadPx, (8 * density).toInt(), hPadPx, (10 * density).toInt())
            layoutTransition = null
        }
        scrollView.addView(content)
        bodyRoot.addView(
            scrollView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // ---------------- 1. 硬件 ∂F 周边快扫 ----------------
        val dfSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
            visibility = if (mode == DialogMode.DF_SCAN_ONLY) View.VISIBLE else View.GONE
        }
        val dfTitle = TextView(activity).apply {
            text = "硬件 ∂F 周边快扫（0x0E）"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cyanColor)
        }
        dfSection.addView(dfTitle)

        val dfStatusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
        }
        dfSection.addView(dfStatusText)

        // 跨度两行选择（±5k/±10k/±20k/±50k 与 ±100k/±500k/±1M）
        var selectedSpan = savedSpan
        var selectedFine = savedFine
        var selectedResume = savedResume

        val spanButtons = linkedMapOf<DeltaFSpan, Button>()
        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * density).toInt(), 0, 0)
            layoutTransition = null
        }
        val spans = DeltaFSpan.entries
        spans.forEachIndexed { idx, span ->
            val btn = Button(activity).apply {
                text = span.label.replace(" kHz", "k").replace(" MHz", "M")
                setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                minHeight = compactBtnH
                minimumHeight = compactBtnH
                maxLines = 1
                includeFontPadding = false
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                setOnClickListener {
                    selectedSpan = span
                    savedSpan = span
                    spanButtons.forEach { (s, b) ->
                        IcomFullScreenPage.styleBlueSelectButton(b, s == selectedSpan, isLightTheme)
                    }
                }
            }
            spanButtons[span] = btn
            val lp = LinearLayout.LayoutParams(0, compactBtnH, 1f).apply {
                if (idx != 3 && idx != spans.lastIndex) marginEnd = (4 * density).toInt()
            }
            if (idx < 4) row1.addView(btn, lp) else row2.addView(btn, lp)
        }
        dfSection.addView(row1)
        dfSection.addView(row2)

        // Fine & Resume 选项行
        val optionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gapPx, 0, 0)
            layoutTransition = null
        }
        val fineBtn = Button(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            maxLines = 1
            includeFontPadding = false
        }
        val resumeBtn = Button(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            maxLines = 1
            includeFontPadding = false
        }
        fun refreshOptionButtons() {
            fineBtn.text = if (selectedFine) "Fine ∂F：开" else "Fine ∂F：关"
            IcomFullScreenPage.styleBlueSelectButton(fineBtn, selectedFine, isLightTheme)
            resumeBtn.text = if (selectedResume) "遇台恢复：开" else "遇台恢复：关"
            IcomFullScreenPage.styleBlueSelectButton(resumeBtn, selectedResume, isLightTheme)
        }
        fineBtn.setOnClickListener {
            selectedFine = !selectedFine
            savedFine = selectedFine
            refreshOptionButtons()
        }
        resumeBtn.setOnClickListener {
            selectedResume = !selectedResume
            savedResume = selectedResume
            refreshOptionButtons()
        }
        refreshOptionButtons()
        optionRow.addView(fineBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = gapPx })
        optionRow.addView(resumeBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f))
        dfSection.addView(optionRow)

        // ∂F 操作行：启动/停止 + 清空命中
        val dfActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gapPx, 0, gapPx)
            layoutTransition = null
        }
        val dfToggleBtn = Button(activity).apply {
            text = "启动 ∂F 快扫"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
        }
        val dfClearBtn = Button(activity).apply {
            text = "清空命中"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.clearDeltaFHits() }
        }
        dfActionRow.addView(dfToggleBtn, LinearLayout.LayoutParams(0, compactBtnH, 1.5f).apply { marginEnd = gapPx })
        dfActionRow.addView(dfClearBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f))
        dfSection.addView(dfActionRow)

        dfToggleBtn.setOnClickListener {
            val st = coordinator.uiState.value.deltaFScanState
            if (st.status != DeltaFScanStatus.IDLE) {
                coordinator.stopDeltaFScan()
            } else {
                coordinator.startDeltaFScan(
                    span = selectedSpan,
                    fineStep = selectedFine,
                    scanResume = selectedResume
                )
            }
        }

        val hitsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        dfSection.addView(hitsContainer)
        content.addView(dfSection)

        // 蓝牙模式在寻峰专页下的提示（仅 PEAK_SENTINEL_ONLY 且不支持频谱时可见）
        val btScopeUnavailableText = TextView(activity).apply {
            text = "当前为蓝牙 SPP 模式，仅 Wi-Fi 模式支持频谱瀑布自动寻峰；可切至上方「信道扫频」直接使用扫频功能"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTextColor(warnColor)
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
            visibility = View.GONE
        }
        content.addView(btScopeUnavailableText)

        // ---------------- 2. Wi-Fi 频谱寻峰与抓台哨兵 ----------------
        val sentinelSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
            visibility = if (mode == DialogMode.PEAK_SENTINEL_ONLY) View.VISIBLE else View.GONE
        }

        val sentinelTitle = TextView(activity).apply {
            text = "频谱瀑布自动寻峰"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cyanColor)
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }
        sentinelSection.addView(sentinelTitle)

        val sentinelStatusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            setPadding(0, 0, 0, (2 * density).toInt())
        }
        sentinelSection.addView(sentinelStatusText)

        val peakModeProfileText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(cyanColor)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        sentinelSection.addView(peakModeProfileText)

        val activeChannelScanHintText = TextView(activity).apply {
            text = "提示：当前正在扫描信道库，开启寻峰自动跳频将抢占频率"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(warnColor)
            setPadding(0, 0, 0, (4 * density).toInt())
            visibility = View.GONE
        }
        sentinelSection.addView(activeChannelScanHintText)

        val sentinelBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val sentinelToggleBtn = Button(activity).apply {
            text = "开启自动寻峰"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            setOnClickListener { coordinator.toggleSentinel() }
        }
        val sentinelAutoJumpBtn = Button(activity).apply {
            text = "自动跳频：关"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            setOnClickListener {
                val cur = coordinator.uiState.value.sentinelAutoJumpEnabled
                coordinator.setSentinelAutoJumpEnabled(!cur)
            }
        }
        val sentinelRecBtn = Button(activity).apply {
            text = "自动录音：开"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            setOnClickListener {
                val cur = coordinator.uiState.value.sentinelAutoRecordEnabled
                coordinator.setSentinelAutoRecordEnabled(!cur)
            }
        }
        sentinelBtnRow.addView(sentinelToggleBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = (4 * density).toInt() })
        sentinelBtnRow.addView(sentinelAutoJumpBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = (4 * density).toInt() })
        sentinelBtnRow.addView(sentinelRecBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f))
        sentinelSection.addView(sentinelBtnRow)

        val lockStrongestBtn = Button(activity).apply {
            text = "锁定最强峰"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            includeFontPadding = false
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            setOnClickListener { coordinator.toggleLockStrongestPeak() }
        }
        sentinelSection.addView(
            lockStrongestBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, compactBtnH).apply {
                topMargin = (4 * density).toInt()
            }
        )

        val dwellLabelText = TextView(activity).apply {
            text = "切峰/跳峰停留时长（静噪开时暂停计时）"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, gapPx, 0, (3 * density).toInt())
        }
        sentinelSection.addView(dwellLabelText)

        val dwellPresetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val dwellPresetBtns = AppSettingsStore.PEAK_DWELL_PRESET_SECONDS.mapIndexed { idx, sec ->
            Button(activity).apply {
                text = if (sec == 0) "关闭" else "${sec}s"
                minWidth = 0
                minimumWidth = 0
                minHeight = compactBtnH
                minimumHeight = compactBtnH
                includeFontPadding = false
                setPadding((2 * density).toInt(), 0, (2 * density).toInt(), 0)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener { coordinator.setPeakDwellSeconds(sec) }
                val lp = LinearLayout.LayoutParams(0, compactBtnH, 1f).apply {
                    if (idx < AppSettingsStore.PEAK_DWELL_PRESET_SECONDS.lastIndex) {
                        marginEnd = (4 * density).toInt()
                    }
                }
                dwellPresetRow.addView(this, lp)
            } to sec
        }
        sentinelSection.addView(dwellPresetRow)

        // 寻峰/哨兵触发阈值调节：线性 SeekBar（10..100，步进 1），实时展示底噪与触发线
        val thresholdRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, gapPx, 0, 0)
            layoutTransition = null
        }
        val thresholdLabelText = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(primaryColor)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        // 拖动中屏蔽 uiState 回写，避免手指与状态互相拉扯
        var draggingThresholdSeek = false
        val thresholdSeekBar = SeekBar(activity).apply {
            max = SpectrumPeakDetector.MAX_THRESHOLD_DELTA - SpectrumPeakDetector.MIN_THRESHOLD_DELTA
            progress = (coordinator.uiState.value.peakThresholdDelta - SpectrumPeakDetector.MIN_THRESHOLD_DELTA)
                .coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    draggingThresholdSeek = true
                    val delta = SpectrumPeakDetector.MIN_THRESHOLD_DELTA + progress
                    thresholdLabelText.text = buildThresholdLabel(delta, coordinator.uiState.value.currentNoiseFloor)
                    coordinator.setPeakThresholdDelta(delta)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    draggingThresholdSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    draggingThresholdSeek = false
                }
            })
        }
        // 寻峰阈值三档预设（灵敏 +18 / 均衡 +30 / 抗噪 +45）
        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
            layoutTransition = null
        }
        val thresholdPresets = listOf(
            "灵敏(+18)" to 18,
            "均衡(+30)" to 30,
            "抗噪(+45)" to 45
        )
        val thresholdPresetBtns = thresholdPresets.mapIndexed { idx, (label, delta) ->
            Button(activity).apply {
                text = label
                minWidth = 0
                minimumWidth = 0
                minHeight = compactBtnH
                minimumHeight = compactBtnH
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    draggingThresholdSeek = false
                    coordinator.setPeakThresholdDelta(delta)
                    thresholdLabelText.text = buildThresholdLabel(delta, coordinator.uiState.value.currentNoiseFloor)
                    thresholdSeekBar.progress = (delta - SpectrumPeakDetector.MIN_THRESHOLD_DELTA)
                        .coerceIn(0, thresholdSeekBar.max)
                }
                val lp = LinearLayout.LayoutParams(0, compactBtnH, 1f).apply {
                    if (idx < thresholdPresets.lastIndex) marginEnd = (4 * density).toInt()
                }
                presetRow.addView(this, lp)
            } to delta
        }
        thresholdRow.addView(
            thresholdLabelText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        thresholdRow.addView(
            presetRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        thresholdRow.addView(
            thresholdSeekBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        sentinelSection.addView(thresholdRow)

        // 寻峰窗口模式（A/B 双方案切换，按钮独占整行，文案同时表达当前状态与点击动作）
        val windowStrategyBtn = Button(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            includeFontPadding = false
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.togglePeakWindowStrategy() }
        }
        sentinelSection.addView(
            windowStrategyBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = gapPx
            }
        )

        val peakJumpRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gapPx, 0, gapPx)
            layoutTransition = null
        }
        val jumpMaxBtn = Button(activity).apply {
            text = "跳至最强峰"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.jumpToMaxPeak() }
        }
        val jumpNextBtn = Button(activity).apply {
            text = "切换下一峰"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.jumpToNextPeak() }
        }
        peakJumpRow.addView(jumpMaxBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = gapPx })
        peakJumpRow.addView(jumpNextBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f))
        sentinelSection.addView(peakJumpRow)

        // 忽略峰管理：忽略当前峰(60s) / 清除忽略 + 状态展示
        val ignoreRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, gapPx)
            layoutTransition = null
        }
        val ignorePeakBtn = Button(activity).apply {
            text = "忽略当前峰(60s)"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            includeFontPadding = false
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.ignoreCurrentPeak() }
        }
        val clearIgnoreBtn = Button(activity).apply {
            text = "清除忽略"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            includeFontPadding = false
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { coordinator.clearIgnoredPeaks() }
        }
        ignoreRow.addView(ignorePeakBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = gapPx
        })
        ignoreRow.addView(clearIgnoreBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sentinelSection.addView(ignoreRow)

        val ignoreStatusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (2 * density).toInt(), 0, gapPx)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                showIgnoredPeaksDialog(activity, coordinator)
            }
        }
        sentinelSection.addView(ignoreStatusText)

        val peaksContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        sentinelSection.addView(peaksContainer)
        content.addView(sentinelSection)

        // ---------------- 3. 信道扫频子区（合并自原 F1「收藏夹与自动扫频」，蓝牙 SPP 亦可用） ----------------
        val channelScanSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
            visibility = View.GONE
        }
        val scanStatusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(cyanColor)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (4 * density).toInt(), 0, (6 * density).toInt())
        }
        channelScanSection.addView(scanStatusText)

        // 扫描范围行：当前分组 | 全部信道 | 管理信道库
        val scanScopeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
            setPadding(0, 0, 0, gapPx)
        }
        val scopeGroupBtn = Button(activity).apply {
            text = "当前分组"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setOnClickListener { coordinator.setChannelScanScope(ChannelScanScope.CURRENT_GROUP) }
        }
        val scopeAllBtn = Button(activity).apply {
            text = "全部信道"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setOnClickListener { coordinator.setChannelScanScope(ChannelScanScope.ALL_CHANNELS) }
        }
        val openLibraryBtn = Button(activity).apply {
            text = "信道库(CH)"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener { ChannelLibraryDialog.show(activity, coordinator, isLightTheme) }
        }
        scanScopeRow.addView(scopeGroupBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = (4 * density).toInt() })
        scanScopeRow.addView(scopeAllBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f).apply { marginEnd = (4 * density).toInt() })
        scanScopeRow.addView(openLibraryBtn, LinearLayout.LayoutParams(0, compactBtnH, 1f))
        channelScanSection.addView(scanScopeRow)

        // 扫频操作行：开始/停止扫频 | 极速 | 快
        val scanCtrlRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
            setPadding(0, 0, 0, gapPx)
        }
        val scanStartBtn = Button(activity).apply {
            text = "开始扫频"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { coordinator.toggleChannelLibraryScan() }
        }
        val speedTurboBtn = Button(activity).apply {
            text = "极速"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setOnClickListener { coordinator.setScanSpeedPreset(ScanSpeedPreset.TURBO) }
        }
        val speedFastBtn = Button(activity).apply {
            text = "快"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setOnClickListener { coordinator.setScanSpeedPreset(ScanSpeedPreset.FAST) }
        }
        scanCtrlRow.addView(scanStartBtn, LinearLayout.LayoutParams(0, compactBtnH, 1.45f).apply { marginEnd = (4 * density).toInt() })
        scanCtrlRow.addView(speedTurboBtn, LinearLayout.LayoutParams(0, compactBtnH, 0.8f).apply { marginEnd = (4 * density).toInt() })
        scanCtrlRow.addView(speedFastBtn, LinearLayout.LayoutParams(0, compactBtnH, 0.75f))
        channelScanSection.addView(scanCtrlRow)

        // 硬件 ∂F 周边快扫子入口
        val dfSubEntryBtn = Button(activity).apply {
            text = "硬件 ∂F 周边快扫（0x0E）"
            minHeight = compactBtnH
            minimumHeight = compactBtnH
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener {
                show(activity, coordinator, isLightTheme, DialogMode.DF_SCAN_ONLY)
            }
        }
        channelScanSection.addView(
            dfSubEntryBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, compactBtnH).apply {
                bottomMargin = gapPx
            }
        )

        channelScanSection.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))

        val scanListContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        channelScanSection.addView(scanListContainer)
        content.addView(channelScanSection)

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = if (mode == DialogMode.DF_SCAN_ONLY) "硬件 ∂F 周边快扫" else "自动寻峰与扫频",
            bodyView = bodyRoot
        )
        if (mode == DialogMode.DF_SCAN_ONLY) {
            activeDfDialogRef = WeakReference(dialog)
        } else {
            activeHubDialogRef = WeakReference(dialog)
        }

        spanButtons.forEach { (s, b) ->
            IcomFullScreenPage.styleBlueSelectButton(b, s == selectedSpan, isLightTheme)
        }

        var lastRenderedHits: List<DeltaFHit>? = null
        var lastRenderedPeaks: List<SpectrumPeakSummary>? = null
        var lastRenderedScanListKey: Any? = null
        val scanRowRefs = mutableMapOf<String, ScanRowViews>()
        var lastHighlightedScanRowId: String? = null

        fun refreshHubSectionVisibility(s: RadioUiState) {
            if (mode == DialogMode.PEAK_SENTINEL_ONLY) {
                tabPeakBtn?.let { IcomFullScreenPage.styleBlueSelectButton(it, activeTab == ScanHubTab.PEAK_WATERFALL, isLightTheme) }
                tabScanBtn?.let { IcomFullScreenPage.styleBlueSelectButton(it, activeTab == ScanHubTab.CHANNEL_SCAN, isLightTheme) }
                val onPeak = activeTab == ScanHubTab.PEAK_WATERFALL
                val onScan = activeTab == ScanHubTab.CHANNEL_SCAN
                sentinelSection.visibility = if (onPeak && s.capabilities.scope) View.VISIBLE else View.GONE
                btScopeUnavailableText.visibility = if (onPeak && !s.capabilities.scope) View.VISIBLE else View.GONE
                channelScanSection.visibility = if (onScan) View.VISIBLE else View.GONE
            } else {
                sentinelSection.visibility = View.GONE
                btScopeUnavailableText.visibility = View.GONE
                channelScanSection.visibility = View.GONE
            }
        }
        onTabChanged = { refreshHubSectionVisibility(coordinator.uiState.value) }
        refreshHubSectionVisibility(coordinator.uiState.value)

        val observerJob = activity.lifecycleScope.launch {
            coordinator.uiState.collect { s ->
                if (mode == DialogMode.DF_SCAN_ONLY) {
                    val df = s.deltaFScanState
                    val dfRunning = df.status != DeltaFScanStatus.IDLE
                    val statusLabel = when (df.status) {
                        DeltaFScanStatus.IDLE -> df.stopReason?.message ?: "就绪（VFO 模式且需关闭 SPLIT，调高 SQL 防止 15 01=01 常开）"
                        DeltaFScanStatus.CHECK_PRECONDITION -> "正在检查前置门禁（MEMO / SPLIT / 15 01 静噪）…"
                        DeltaFScanStatus.SCANNING -> "正在 ∂F 扫描 (${df.span.label})…"
                        DeltaFScanStatus.HIT_HOLD -> "命中停台：${formatFreqMhz(df.currentFrequencyHz)}"
                        DeltaFScanStatus.STOPPING -> "正在下发 0E 00 停扫…"
                    }
                    dfStatusText.text = statusLabel
                    dfStatusText.setTextColor(if (df.stopReason != null && !dfRunning) warnColor else secondaryColor)

                    dfToggleBtn.text = if (dfRunning) "停止 ∂F 快扫" else "启动 ∂F 快扫"
                    if (dfRunning) {
                        IcomFullScreenPage.styleRedOutlineButton(dfToggleBtn, isLightTheme)
                    } else {
                        IcomFullScreenPage.styleBlueSelectButton(dfToggleBtn, s.linkState == LinkState.READY, isLightTheme)
                    }

                    if (lastRenderedHits != df.hits) {
                        lastRenderedHits = df.hits
                        hitsContainer.removeAllViews()
                        if (df.hits.isEmpty()) {
                            val emptyTv = TextView(activity).apply {
                                text = "暂无 ∂F 命中频点"
                                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                setTextColor(secondaryColor)
                                setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                            }
                            hitsContainer.addView(emptyTv)
                        } else {
                            df.hits.asReversed().forEach { hit ->
                                val row = LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                                    layoutTransition = null
                                }
                                val tv = TextView(activity).apply {
                                    text = String.format(
                                        Locale.US,
                                        "%.3f MHz  (命中 %d 次)",
                                        hit.frequencyHz / 1_000_000.0,
                                        hit.hitCount
                                    )
                                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                                    setTextColor(primaryColor)
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                }
                                val hitBtnMinH = (34 * density).toInt()
                                val hitBtnHPad = (8 * density).toInt()
                                val hitBtnVPad = (4 * density).toInt()
                                val tuneBtn = Button(activity).apply {
                                    text = "调谐"
                                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                    includeFontPadding = false
                                    gravity = Gravity.CENTER
                                    maxLines = 1
                                    setPadding(hitBtnHPad, hitBtnVPad, hitBtnHPad, hitBtnVPad)
                                    minHeight = hitBtnMinH
                                    minimumHeight = hitBtnMinH
                                    IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
                                    setOnClickListener { coordinator.setFrequency(hit.frequencyHz) }
                                }
                                val favBtn = Button(activity).apply {
                                    text = "存F1"
                                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                    includeFontPadding = false
                                    gravity = Gravity.CENTER
                                    maxLines = 1
                                    setPadding(hitBtnHPad, hitBtnVPad, hitBtnHPad, hitBtnVPad)
                                    minHeight = hitBtnMinH
                                    minimumHeight = hitBtnMinH
                                    IcomFullScreenPage.styleCyanActionButton(this, true, isLightTheme)
                                    setOnClickListener {
                                        val saved = coordinator.saveFrequencyAsFavorite(hit.frequencyHz)
                                        if (saved != null) {
                                            Toast.makeText(activity, "已存入 F1 收藏夹：${saved.name}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                                row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                                row.addView(tuneBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = (4 * density).toInt()
                                })
                                row.addView(favBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                                hitsContainer.addView(row)
                                hitsContainer.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
                            }
                        }
                    }
                }

                // 根据当前页签切换「瀑布寻峰」与「信道扫频」（零动画）
                refreshHubSectionVisibility(s)
                val showSentinel = mode == DialogMode.PEAK_SENTINEL_ONLY && activeTab == ScanHubTab.PEAK_WATERFALL && s.capabilities.scope
                if (showSentinel) {
                    activeChannelScanHintText.visibility =
                        if (s.scannerState.status != ScannerStatus.IDLE) View.VISIBLE else View.GONE
                    val dwellSuffix = when {
                        s.peakLockStrongest -> " · 已锁定最强峰"
                        s.peakDwellRemainingSec > 0 ->
                            " · 停留 ${s.peakDwellRemainingSec}s" + if (s.peakDwellPausedBySquelch) "（静噪暂停）" else ""
                        else -> ""
                    }
                    sentinelStatusText.text = "状态：${s.sentinelStatusText}$dwellSuffix（静噪关 4s 停录 / 单段 180s）"
                    peakModeProfileText.text = SpectrumPeakDetector.modeProfile(s.mode).summaryLabel()
                    lockStrongestBtn.text = if (s.peakLockStrongest) {
                        val lockMhz = (s.lockedPeakFrequencyHz ?: s.frequencyHz ?: 0L) / 1_000_000.0
                        String.format(Locale.US, "已锁定最强峰 %.3f MHz（点击解除）", lockMhz)
                    } else {
                        "锁定最强峰（抑制自动跳向其他干扰峰）"
                    }
                    IcomFullScreenPage.styleCyanActionButton(lockStrongestBtn, s.peakLockStrongest, isLightTheme)
                    dwellPresetBtns.forEach { (btn, sec) ->
                        IcomFullScreenPage.styleBlueSelectButton(btn, s.peakDwellSeconds == sec, isLightTheme)
                    }
                    sentinelToggleBtn.text = if (s.sentinelEnabled) "停止自动寻峰" else "开启自动寻峰"
                    IcomFullScreenPage.styleCyanActionButton(sentinelToggleBtn, s.sentinelEnabled, isLightTheme)
                    sentinelAutoJumpBtn.text = if (s.sentinelAutoJumpEnabled) "自动跳频：开" else "自动跳频：关"
                    IcomFullScreenPage.styleBlueSelectButton(sentinelAutoJumpBtn, s.sentinelAutoJumpEnabled, isLightTheme)
                    sentinelRecBtn.text = if (s.sentinelAutoRecordEnabled) "自动录音：开" else "自动录音：关"
                    IcomFullScreenPage.styleBlueSelectButton(sentinelRecBtn, s.sentinelAutoRecordEnabled, isLightTheme)
                    thresholdLabelText.text = buildThresholdLabel(s.peakThresholdDelta, s.currentNoiseFloor)
                    thresholdPresetBtns.forEach { (btn, delta) ->
                        IcomFullScreenPage.styleBlueSelectButton(btn, s.peakThresholdDelta == delta, isLightTheme)
                    }
                    if (!draggingThresholdSeek) {
                        val expectedProgress = (s.peakThresholdDelta - SpectrumPeakDetector.MIN_THRESHOLD_DELTA)
                            .coerceIn(0, thresholdSeekBar.max)
                        if (thresholdSeekBar.progress != expectedProgress) {
                            thresholdSeekBar.progress = expectedProgress
                        }
                    }
                    windowStrategyBtn.text = when (s.peakWindowStrategy) {
                        PeakWindowStrategy.PLAN_B_SCROLL_F -> "当前：方案B·SCROLL-F（点击切方案A）"
                        PeakWindowStrategy.PLAN_A_FIX_EDGE_4 -> "当前：方案A·FIX Edge4（点击切方案B）"
                    }
                    IcomFullScreenPage.styleBlueSelectButton(
                        windowStrategyBtn,
                        s.peakWindowStrategy == PeakWindowStrategy.PLAN_A_FIX_EDGE_4,
                        isLightTheme
                    )
                    ignoreStatusText.text = if (s.ignoredPeakCount > 0) {
                        "已忽略 ${s.ignoredPeakCount} 个频点（剩余 ${s.ignoredPeakMaxRemainingSec}s）· 点击查看/解除"
                    } else {
                        "暂无忽略频点"
                    }
                    ignoreStatusText.setTextColor(if (s.ignoredPeakCount > 0) warnColor else secondaryColor)

                    if (lastRenderedPeaks != s.spectrumPeaks) {
                        lastRenderedPeaks = s.spectrumPeaks
                        peaksContainer.removeAllViews()
                        if (s.spectrumPeaks.isEmpty()) {
                            val emptyPeakTv = TextView(activity).apply {
                                text = "当前频谱暂无有效峰"
                                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                setTextColor(secondaryColor)
                            }
                            peaksContainer.addView(emptyPeakTv)
                        } else {
                            s.spectrumPeaks.forEachIndexed { idx, pk ->
                                val pBtn = Button(activity).apply {
                                    text = String.format(
                                        Locale.US,
                                        "#%d  %.3f MHz  (幅值 %d)",
                                        idx + 1,
                                        pk.frequencyHz / 1_000_000.0,
                                        pk.rawAmplitude
                                    )
                                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                    includeFontPadding = false
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    setPadding(
                                        (8 * density).toInt(),
                                        (6 * density).toInt(),
                                        (8 * density).toInt(),
                                        (6 * density).toInt()
                                    )
                                    minHeight = compactBtnH
                                    minimumHeight = compactBtnH
                                    IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
                                    setOnClickListener { coordinator.setFrequency(pk.frequencyHz) }
                                }
                                peaksContainer.addView(
                                    pBtn,
                                    LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    ).apply { bottomMargin = (4 * density).toInt() }
                                )
                            }
                        }
                    }
                }

                // 渲染「信道扫频」子区（合并页）
                if (mode == DialogMode.PEAK_SENTINEL_ONLY && activeTab == ScanHubTab.CHANNEL_SCAN) {
                    val scanSt = s.scannerState
                    val scanRunning = scanSt.status != ScannerStatus.IDLE
                    val lib = s.channelLibrary
                    val activeGroup = lib.activeGroup()
                    val displayList = when (s.scanScope) {
                        ChannelScanScope.CURRENT_GROUP -> lib.channelsInGroup(activeGroup.id)
                        ChannelScanScope.ALL_CHANNELS -> lib.channels
                    }
                    val enabledCount = displayList.count { it.scanEnabled }
                    scanStatusText.text = when (scanSt.status) {
                        ScannerStatus.IDLE -> {
                            val stopReason = scanSt.stopReason
                            if (stopReason != null && stopReason != ScannerStopReason.USER_STOP) {
                                val reasonShort = when (stopReason) {
                                    ScannerStopReason.PTT_PRESSED -> "PTT急停"
                                    ScannerStopReason.MANUAL_FREQ_CHANGE -> "手动改频"
                                    ScannerStopReason.LINK_LOST -> "链路断开"
                                    ScannerStopReason.NO_SCAN_CHANNELS -> "无勾选信道"
                                    ScannerStopReason.TUNE_FAILED -> "调谐失败"
                                    ScannerStopReason.USER_STOP -> "用户停止"
                                }
                                val detail = scanSt.stopDetail?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""
                                "已停（$reasonShort$detail） | 就绪 ${s.scanScope.label}（$enabledCount/${displayList.size}）"
                            } else {
                                "就绪：${s.scanScope.label}（已勾选 $enabledCount/${displayList.size} 条）"
                            }
                        }
                        ScannerStatus.SCANNING -> "扫描中 ${scanSt.currentIndex + 1}/${scanSt.totalEnabled}：${scanSt.currentChannel?.name ?: ""}"
                        ScannerStatus.HOLDING -> "驻留中（已应用频差/亚音，可直接 PTT）：${scanSt.currentChannel?.name ?: ""}"
                    }
                    scanStatusText.setTextColor(
                        if (!scanRunning && scanSt.stopReason != null && scanSt.stopReason != ScannerStopReason.USER_STOP) {
                            warnColor
                        } else {
                            secondaryColor
                        }
                    )
                    IcomFullScreenPage.styleBlueSelectButton(scopeGroupBtn, s.scanScope == ChannelScanScope.CURRENT_GROUP, isLightTheme)
                    IcomFullScreenPage.styleBlueSelectButton(scopeAllBtn, s.scanScope == ChannelScanScope.ALL_CHANNELS, isLightTheme)
                    scanStartBtn.text = if (scanRunning) "停止扫频" else "开始扫频"
                    IcomFullScreenPage.styleCyanActionButton(scanStartBtn, scanRunning, isLightTheme)
                    IcomFullScreenPage.styleBlueSelectButton(speedTurboBtn, s.scanSpeedPreset == ScanSpeedPreset.TURBO, isLightTheme)
                    IcomFullScreenPage.styleBlueSelectButton(speedFastBtn, s.scanSpeedPreset == ScanSpeedPreset.FAST, isLightTheme)

                    val listKey = Triple(s.scanScope, activeGroup.id, displayList)
                    if (lastRenderedScanListKey != listKey) {
                        lastRenderedScanListKey = listKey
                        scanRowRefs.clear()
                        lastHighlightedScanRowId = null
                        scanListContainer.removeAllViews()
                        if (displayList.isEmpty()) {
                            val emptyTv = TextView(activity).apply {
                                text = "当前范围暂无信道，请点上方「信道库(CH)」新增"
                                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                                setTextColor(secondaryColor)
                                setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
                            }
                            scanListContainer.addView(emptyTv)
                        } else {
                            displayList.forEach { ch ->
                                val refs = buildScanCheckRow(activity, coordinator, ch, false, isLightTheme, bodyTextPx, captionTextPx, primaryColor, cyanColor, density)
                                scanRowRefs[ch.id] = refs
                                scanListContainer.addView(refs.row)
                                scanListContainer.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
                            }
                        }
                    }
                    // 原地 O(2) 高亮刷新：仅清除旧高亮并点亮新高亮，彻底消除扫频跳频全量重建 View
                    val nextHighlightId = if (scanRunning) scanSt.currentChannel?.id else null
                    if (nextHighlightId != lastHighlightedScanRowId) {
                        lastHighlightedScanRowId?.let { oldId ->
                            scanRowRefs[oldId]?.let { applyScanRowHighlight(it, false, isLightTheme, primaryColor, cyanColor) }
                        }
                        nextHighlightId?.let { newId ->
                            scanRowRefs[newId]?.let { applyScanRowHighlight(it, true, isLightTheme, primaryColor, cyanColor) }
                        }
                        lastHighlightedScanRowId = nextHighlightId
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            observerJob.cancel()
            if (mode == DialogMode.DF_SCAN_ONLY) {
                activeDfDialogRef = null
            } else {
                activeHubDialogRef = null
            }
        }
        dialog.show()
    }

    private fun showIgnoredPeaksDialog(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator
    ) {
        val entries = coordinator.ignoredPeakSnapshots()
        if (entries.isEmpty()) {
            Toast.makeText(activity, "当前没有忽略中的频点", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { snap ->
            String.format(Locale.US, "%.3f MHz（剩余 %ds） · 点击解除", snap.frequencyHz / 1_000_000.0, snap.remainingSec)
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("已忽略频点（${entries.size}）")
            .setItems(labels) { _, which ->
                coordinator.unignorePeak(entries[which].frequencyHz)
            }
            .setNeutralButton("全部清空") { _, _ ->
                coordinator.clearIgnoredPeaks()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun buildThresholdLabel(delta: Int, noiseFloor: Int): String {
        val triggerLine = (noiseFloor + delta).coerceAtMost(SpectrumPeakDetector.AMPLITUDE_MAX)
        return "阈值 +$delta（底噪 $noiseFloor → 触发 $triggerLine）"
    }

    private data class ScanRowViews(
        val row: View,
        val checkBox: IcomCheckBoxView,
        val nameTv: TextView,
        val detailTv: TextView
    )

    private fun applyScanRowHighlight(
        views: ScanRowViews,
        highlighted: Boolean,
        isLightTheme: Boolean,
        primaryColor: Int,
        cyanColor: Int
    ) {
        val ctx = views.row.context
        views.row.setBackgroundResource(
            when {
                highlighted -> R.color.ic705_highlight_row_bg
                isLightTheme -> R.color.ic705_light_display_bg
                else -> R.color.ic705_display_black
            }
        )
        views.checkBox.highlightedRow = highlighted
        views.checkBox.invalidate()
        views.nameTv.setTextColor(
            if (highlighted) ContextCompat.getColor(ctx, R.color.ic705_highlight_row_text) else primaryColor
        )
        views.detailTv.setTextColor(
            if (highlighted) ContextCompat.getColor(ctx, R.color.ic705_highlight_row_subtext) else cyanColor
        )
    }

    private fun buildScanCheckRow(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        ch: FavoriteChannel,
        highlighted: Boolean,
        isLightTheme: Boolean,
        bodyTextPx: Float,
        captionTextPx: Float,
        primaryColor: Int,
        cyanColor: Int,
        density: Float
    ): ScanRowViews {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
            layoutTransition = null
        }
        val checkBox = IcomCheckBoxView(activity).apply {
            checked = ch.scanEnabled
            this.isLightTheme = isLightTheme
            val size = (24 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = (8 * density).toInt() }
            setOnClickListener {
                coordinator.toggleFavoriteScanEnabled(ch.id, !ch.scanEnabled)
            }
        }
        val infoCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            layoutTransition = null
            setOnClickListener { coordinator.tuneToAppChannel(ch) }
        }
        val grpPrefix = coordinator.uiState.value.channelLibrary.findGroup(ch.groupId)?.name
            ?.takeIf { coordinator.uiState.value.scanScope == ChannelScanScope.ALL_CHANNELS }
            ?.let { "[$it] " } ?: ""
        val nameTv = TextView(activity).apply {
            text = "$grpPrefix${ch.name}"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val detailTv = TextView(activity).apply {
            text = ChannelLibraryPanelBinder.formatChannelDetail(ch)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        infoCol.addView(nameTv)
        infoCol.addView(detailTv)
        row.addView(checkBox)
        row.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return ScanRowViews(row, checkBox, nameTv, detailTv).also {
            applyScanRowHighlight(it, highlighted, isLightTheme, primaryColor, cyanColor)
        }
    }

    private fun formatFreqMhz(hz: Long?): String =
        if (hz == null) "--" else String.format(Locale.US, "%.3f MHz", hz / 1_000_000.0)
}
