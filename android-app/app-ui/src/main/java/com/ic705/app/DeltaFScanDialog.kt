package com.ic705.app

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
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.protocol.civ.DeltaFSpan
import com.ic705.protocol.scanner.DeltaFHit
import com.ic705.protocol.scanner.DeltaFScanStatus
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

    private var activeDialogRef: WeakReference<Dialog>? = null
    private var savedSpan: DeltaFSpan = DeltaFSpan.SPAN_50K
    private var savedFine: Boolean = false
    private var savedResume: Boolean = true

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean,
        mode: DialogMode = DialogMode.DF_SCAN_ONLY
    ) {
        val existing = activeDialogRef?.get()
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
            text = "当前为蓝牙 SPP 模式，仅 Wi-Fi 模式支持频谱寻峰与抓台哨兵"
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
            text = "Wi-Fi 频谱寻峰与抓台哨兵"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cyanColor)
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }
        sentinelSection.addView(sentinelTitle)

        val sentinelStatusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        sentinelSection.addView(sentinelStatusText)

        val sentinelBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val sentinelToggleBtn = Button(activity).apply {
            text = "开启哨兵"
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
        thresholdRow.addView(
            thresholdLabelText,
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
            setPadding(0, 0, 0, gapPx)
        }
        sentinelSection.addView(ignoreStatusText)

        val peaksContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        sentinelSection.addView(peaksContainer)
        content.addView(sentinelSection)

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = if (mode == DialogMode.DF_SCAN_ONLY) "硬件 ∂F 周边快扫" else "Wi-Fi 频谱寻峰与抓台哨兵",
            bodyView = bodyRoot
        )
        activeDialogRef = WeakReference(dialog)

        spanButtons.forEach { (s, b) ->
            IcomFullScreenPage.styleBlueSelectButton(b, s == selectedSpan, isLightTheme)
        }

        var lastRenderedHits: List<DeltaFHit>? = null
        var lastRenderedPeaks: List<SpectrumPeakSummary>? = null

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

                // 寻峰专页才显示频谱哨兵；蓝牙 SPP 下提示仅 Wi-Fi 支持，不留假入口
                val showSentinel = mode == DialogMode.PEAK_SENTINEL_ONLY && s.capabilities.scope
                sentinelSection.visibility = if (showSentinel) View.VISIBLE else View.GONE
                btScopeUnavailableText.visibility =
                    if (mode == DialogMode.PEAK_SENTINEL_ONLY && !s.capabilities.scope) View.VISIBLE else View.GONE
                if (showSentinel) {
                    sentinelStatusText.text = "状态：${s.sentinelStatusText}（防爆盘：静噪关 4s 停录 / 单段上限 180s）"
                    sentinelToggleBtn.text = if (s.sentinelEnabled) "停止哨兵" else "开启哨兵"
                    IcomFullScreenPage.styleCyanActionButton(sentinelToggleBtn, s.sentinelEnabled, isLightTheme)
                    sentinelAutoJumpBtn.text = if (s.sentinelAutoJumpEnabled) "自动跳频：开" else "自动跳频：关"
                    IcomFullScreenPage.styleBlueSelectButton(sentinelAutoJumpBtn, s.sentinelAutoJumpEnabled, isLightTheme)
                    sentinelRecBtn.text = if (s.sentinelAutoRecordEnabled) "自动录音：开" else "自动录音：关"
                    IcomFullScreenPage.styleBlueSelectButton(sentinelRecBtn, s.sentinelAutoRecordEnabled, isLightTheme)
                    thresholdLabelText.text = buildThresholdLabel(s.peakThresholdDelta, s.currentNoiseFloor)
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
                        "已忽略 ${s.ignoredPeakCount} 个频点（剩余 ${s.ignoredPeakMaxRemainingSec}s）"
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
            }
        }

        dialog.setOnDismissListener {
            observerJob.cancel()
            activeDialogRef = null
        }
        dialog.show()
    }

    private fun buildThresholdLabel(delta: Int, noiseFloor: Int): String {
        val triggerLine = (noiseFloor + delta).coerceAtMost(SpectrumPeakDetector.AMPLITUDE_MAX)
        return "阈值 +$delta（底噪 $noiseFloor → 触发 $triggerLine）"
    }

    private fun formatFreqMhz(hz: Long?): String =
        if (hz == null) "--" else String.format(Locale.US, "%.3f MHz", hz / 1_000_000.0)
}
