package com.ic705.app

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.app.ui.SwrBaselineCurve
import com.ic705.app.ui.SwrComparisonSummary
import com.ic705.app.ui.SwrGraphView
import com.ic705.protocol.swr.AmateurBandSweepPreset
import com.ic705.protocol.swr.SwrSweepConfig
import com.ic705.protocol.swr.SwrSweepStatus
import com.ic705.protocol.transport.LinkState
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * F3「便携天线 SWR 扫频」全屏 ICOM 原厂固件风页面：
 * - 边缘贴齐 MATCH_PARENT × MATCH_PARENT，#383C40 顶栏 + #000000 液晶纯黑底；
 * - 顶部参数区紧凑 3 行（波段 / 短波 / 功率，选「自定义」时展开步进与点数行），选中态金属蓝；
 * - 中部大画幅 SwrGraphView（layout_weight="1"，外框 1dp #4A4E54）占满主视野，记忆所选波段与 X 轴频点；
 * - 底部固定 45dp 等宽三大按钮（开始扫频=金属蓝、立即停止=暗底+#E81020红框、切至最低点=暗青+#30C8C8青绿框）；
 * - 任何关闭/返回/取消行为均在 onDismiss 立即触发 cancelSwrSweep() 强制停发并还原电台原参数。
 */
object SwrSweepDialog {

    private var activeDialogRef: WeakReference<Dialog>? = null

    // 记忆用户上次所选波段与参数，确保扫频结束及重开页面保持选中态
    private var savedBand: AmateurBandSweepPreset? = null
    private var savedBandInitialized = false
    private var savedStepHz: Long = 50_000L
    private var savedPoints: Int = 11
    private var savedPowerPercent: Int = SwrSweepConfig.DEFAULT_TX_POWER_PERCENT

    private val STEP_OPTIONS_HZ = listOf(
        10_000L to "10k",
        50_000L to "50k",
        100_000L to "100k",
        500_000L to "500k"
    )
    private val POINT_OPTIONS = listOf(9, 11, 13)
    private val POWER_OPTIONS = listOf(5, 10)

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean
    ) {
        val existing = activeDialogRef?.get()
        if (existing != null && existing.isShowing) {
            return
        }

        if (!savedBandInitialized && coordinator.uiState.value.swrSweepState.bandPreset != null) {
            savedBand = coordinator.uiState.value.swrSweepState.bandPreset
            savedBandInitialized = true
        }

        var selectedBand: AmateurBandSweepPreset? = savedBand
        var selectedStepHz = savedStepHz
        var selectedPoints = savedPoints
        var selectedPowerPercent = savedPowerPercent

        val res = activity.resources
        val density = res.displayMetrics.density
        val scaledDensity = res.displayMetrics.scaledDensity
        val hPadPx = (10 * density).toInt()
        val normalTopPadPx = (10 * density).toInt()
        val normalBottomPadPx = (4 * density).toInt()
        val rowGapPx = (6 * density).toInt()
        val btnGapPx = (6 * density).toInt()
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val btnTextPx = res.getDimension(R.dimen.ic705_btn_text_size)
        val optionBtnHeight = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
            .coerceAtLeast((38 * density).toInt())
        val actionBtnHeightPx = (45 * density).toInt()

        // 仅在选中「自定义」（展开 5 行）时使用的紧凑尺寸：总高控制在全页 2/5 以内，且防 1.4x 字号裁切
        val compactTopPadPx = (5 * density).toInt()
        val compactBottomPadPx = (2 * density).toInt()
        val compactOptionBtnHeight = (29 * density).toInt()
        val compactRowGapPx = (3 * density).toInt()
        val compactBtnTextPx = minOf(btnTextPx, 14.5f * scaledDensity)
        val compactLabelTextPx = minOf(bodyTextPx, 15.0f * scaledDensity)

        val secondaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )

        val labelPaintMeasure = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
        }
        val labelWidthPx = (labelPaintMeasure.paint.measureText("波段:") + 10f * density).toInt()

        val bodyRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
            layoutTransition = null
        }

        val paramsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPadPx, normalTopPadPx, hPadPx, normalBottomPadPx)
            layoutTransition = null
        }
        bodyRoot.addView(
            paramsContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        data class OptionRowHolder(
            val row: LinearLayout,
            val label: TextView,
            val buttons: List<Button>
        )
        val allOptionRows = mutableListOf<OptionRowHolder>()

        fun buildOptionRow(
            title: String,
            items: List<Pair<String, () -> Unit>>
        ): Pair<LinearLayout, List<Button>> {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutTransition = null
            }
            val label = TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                setTextColor(secondaryColor)
                maxLines = 1
                includeFontPadding = false
            }
            row.addView(
                label,
                LinearLayout.LayoutParams(labelWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            val buttons = items.mapIndexed { idx, (btnLabel, onClick) ->
                val btn = Button(activity).apply {
                    text = btnLabel
                    minHeight = optionBtnHeight
                    minimumHeight = optionBtnHeight
                    minWidth = 0
                    minimumWidth = 0
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    maxLines = 1
                    setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                    setTypeface(typeface, Typeface.BOLD)
                    setOnClickListener { onClick() }
                }
                row.addView(
                    btn,
                    LinearLayout.LayoutParams(0, optionBtnHeight, 1f).apply {
                        if (idx < items.lastIndex) marginEnd = btnGapPx
                    }
                )
                btn
            }
            paramsContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = rowGapPx }
            )
            allOptionRows.add(OptionRowHolder(row, label, buttons))
            return row to buttons
        }

        lateinit var refreshParamsUi: () -> Unit

        // 顶部紧凑参数区：波段 / 短波 / （自定义时展开步进与点数） / 功率
        val bandItemsRow1: List<AmateurBandSweepPreset?> = listOf(
            null,
            AmateurBandSweepPreset.BAND_70CM,
            AmateurBandSweepPreset.BAND_2M,
            AmateurBandSweepPreset.BAND_6M
        )
        val bandItemsRow2: List<AmateurBandSweepPreset?> = listOf(
            AmateurBandSweepPreset.BAND_10M,
            AmateurBandSweepPreset.BAND_15M,
            AmateurBandSweepPreset.BAND_20M,
            AmateurBandSweepPreset.BAND_40M
        )

        val (_, bandButtonsRow1) = buildOptionRow(
            "波段:",
            bandItemsRow1.map { preset ->
                (preset?.label?.uppercase(Locale.US) ?: "自定义") to {
                    selectedBand = preset
                    savedBand = preset
                    savedBandInitialized = true
                    refreshParamsUi()
                }
            }
        )
        val (_, bandButtonsRow2) = buildOptionRow(
            "短波:",
            bandItemsRow2.map { preset ->
                (preset?.label?.uppercase(Locale.US) ?: "") to {
                    selectedBand = preset
                    savedBand = preset
                    savedBandInitialized = true
                    refreshParamsUi()
                }
            }
        )
        val allBandPairs: List<Pair<AmateurBandSweepPreset?, Button>> =
            bandItemsRow1.zip(bandButtonsRow1) + bandItemsRow2.zip(bandButtonsRow2)

        val (stepRow, stepButtons) = buildOptionRow(
            "步进:",
            STEP_OPTIONS_HZ.map { (hz, label) ->
                label to {
                    selectedStepHz = hz
                    savedStepHz = hz
                    refreshParamsUi()
                }
            }
        )
        val (pointRow, pointButtons) = buildOptionRow(
            "点数:",
            POINT_OPTIONS.map { pts ->
                "${pts}点" to {
                    selectedPoints = pts
                    savedPoints = pts
                    refreshParamsUi()
                }
            }
        )
        val (_, powerButtons) = buildOptionRow(
            "功率:",
            POWER_OPTIONS.map { pct ->
                "${pct}%" to {
                    selectedPowerPercent = pct
                    savedPowerPercent = pct
                    refreshParamsUi()
                }
            }
        )

        // 基准曲线持久化载入（关闭弹窗调完天线再回来仍保留）
        val settingsStore = AppSettingsStore.fromContext(activity)
        var baselineCurve: SwrBaselineCurve? = SwrBaselineCurve.deserialize(settingsStore.loadSwrBaselineRaw())

        // 基准对比摘要与「设为基准 / 清除基准」紧凑操作栏
        val compareRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(hPadPx, (2 * density).toInt(), hPadPx, (4 * density).toInt())
            layoutTransition = null
        }
        val compareSummaryText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, minOf(bodyTextPx, 12.5f * scaledDensity))
            setTextColor(secondaryColor)
            maxLines = 2
            includeFontPadding = false
            text = "暂无扫频数据"
        }
        val compareBtnH = (32 * density).toInt()
        val compareBtnTextPx = minOf(btnTextPx, 12.0f * scaledDensity)
        fun createCompareBtn(label: String): Button = Button(activity).apply {
            text = label
            minHeight = compareBtnH
            minimumHeight = compareBtnH
            minWidth = 0
            minimumWidth = 0
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, compareBtnTextPx)
            setTypeface(typeface, Typeface.BOLD)
        }
        val btnSetBaseline = createCompareBtn("设为基准")
        val btnClearBaseline = createCompareBtn("清除基准")
        compareRow.addView(
            compareSummaryText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
        )
        compareRow.addView(
            btnSetBaseline,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, compareBtnH).apply {
                marginEnd = (4 * density).toInt()
            }
        )
        compareRow.addView(
            btnClearBaseline,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, compareBtnH)
        )
        bodyRoot.addView(
            compareRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 中部大画幅 SwrGraphView（layout_weight="1"，外框 1dp #4A4E54）
        val borderPx = density.toInt().coerceAtLeast(1)
        val graphFrame = FrameLayout(activity).apply {
            setBackgroundResource(
                if (isLightTheme) R.drawable.bg_light_swr_graph_frame else R.drawable.bg_swr_graph_frame
            )
            setPadding(borderPx, borderPx, borderPx, borderPx)
            layoutTransition = null
        }
        val graphView = SwrGraphView(activity)
        graphFrame.addView(
            graphView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        bodyRoot.addView(
            graphFrame,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                marginStart = hPadPx
                marginEnd = hPadPx
                topMargin = (2 * density).toInt()
                bottomMargin = (10 * density).toInt()
            }
        )

        // 底部固定高度 3 等宽大按钮：开始扫频 / 立即停止 / 切至最低点
        val bottomRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(hPadPx, 0, hPadPx, (10 * density).toInt())
            layoutTransition = null
        }

        fun createActionBtn(label: String): Button = Button(activity).apply {
            text = label
            minHeight = actionBtnHeightPx
            minimumHeight = actionBtnHeightPx
            minWidth = 0
            minimumWidth = 0
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
        }

        val btnStart = createActionBtn("开始扫频")
        val btnStop = createActionBtn("立即停止")
        val btnTuneBest = createActionBtn("切至最低点")

        val actionGapPx = (8 * density).toInt()
        bottomRow.addView(
            btnStart,
            LinearLayout.LayoutParams(0, actionBtnHeightPx, 1f).apply { marginEnd = actionGapPx }
        )
        bottomRow.addView(
            btnStop,
            LinearLayout.LayoutParams(0, actionBtnHeightPx, 1f).apply { marginEnd = actionGapPx }
        )
        bottomRow.addView(
            btnTuneBest,
            LinearLayout.LayoutParams(0, actionBtnHeightPx, 1f)
        )
        bodyRoot.addView(
            bottomRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = "驻波检测",
            bodyView = bodyRoot
        )
        activeDialogRef = WeakReference(dialog)

        var lastCustomCompactApplied: Boolean? = null

        refreshParamsUi = {
            val uiState = coordinator.uiState.value
            val swrState = uiState.swrSweepState
            val running = swrState.status == SwrSweepStatus.PREPARING ||
                swrState.status == SwrSweepStatus.SWEEPING ||
                swrState.status == SwrSweepStatus.RESTORING

            for ((preset, btn) in allBandPairs) {
                btn.isEnabled = !running
                IcomFullScreenPage.styleBlueSelectButton(
                    button = btn,
                    selected = selectedBand == preset,
                    isLightTheme = isLightTheme
                )
            }

            val band = selectedBand
            val isCustomCompact = (band == null)
            if (band != null) {
                stepRow.visibility = View.GONE
                pointRow.visibility = View.GONE
            } else {
                stepRow.visibility = View.VISIBLE
                pointRow.visibility = View.VISIBLE
            }

            // 仅在「自定义」5 行模式与「预设业余波段」3 行模式切换时动态更新高度/字号/间距，预设模式尺寸保持分毫不差
            if (lastCustomCompactApplied != isCustomCompact) {
                lastCustomCompactApplied = isCustomCompact
                val targetTopPad = if (isCustomCompact) compactTopPadPx else normalTopPadPx
                val targetBottomPad = if (isCustomCompact) compactBottomPadPx else normalBottomPadPx
                val targetBtnHeight = if (isCustomCompact) compactOptionBtnHeight else optionBtnHeight
                val targetRowGap = if (isCustomCompact) compactRowGapPx else rowGapPx
                val targetBtnText = if (isCustomCompact) compactBtnTextPx else btnTextPx
                val targetLabelText = if (isCustomCompact) compactLabelTextPx else bodyTextPx

                paramsContainer.setPadding(hPadPx, targetTopPad, hPadPx, targetBottomPad)
                for (holder in allOptionRows) {
                    (holder.row.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = targetRowGap
                    holder.label.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetLabelText)
                    for (btn in holder.buttons) {
                        btn.minHeight = targetBtnHeight
                        btn.minimumHeight = targetBtnHeight
                        (btn.layoutParams as? LinearLayout.LayoutParams)?.height = targetBtnHeight
                        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetBtnText)
                    }
                }
                paramsContainer.requestLayout()
            }

            STEP_OPTIONS_HZ.forEachIndexed { i, (hz, _) ->
                stepButtons[i].isEnabled = !running
                IcomFullScreenPage.styleBlueSelectButton(
                    button = stepButtons[i],
                    selected = selectedStepHz == hz,
                    isLightTheme = isLightTheme
                )
            }
            POINT_OPTIONS.forEachIndexed { i, pts ->
                pointButtons[i].isEnabled = !running
                IcomFullScreenPage.styleBlueSelectButton(
                    button = pointButtons[i],
                    selected = selectedPoints == pts,
                    isLightTheme = isLightTheme
                )
            }
            POWER_OPTIONS.forEachIndexed { i, pct ->
                powerButtons[i].isEnabled = !running
                IcomFullScreenPage.styleBlueSelectButton(
                    button = powerButtons[i],
                    selected = selectedPowerPercent == pct,
                    isLightTheme = isLightTheme
                )
            }

            graphView.setBaselineCurve(baselineCurve)
            graphView.setThemeAndLink(
                isLight = isLightTheme,
                ready = uiState.linkState == LinkState.READY
            )
            val comparison = SwrComparisonSummary.compute(baselineCurve, swrState.points)
            compareSummaryText.text = comparison.summaryText
            btnSetBaseline.isEnabled = !running && swrState.points.isNotEmpty()
            btnSetBaseline.alpha = if (btnSetBaseline.isEnabled) 1.0f else 0.45f
            btnClearBaseline.isEnabled = baselineCurve != null
            btnClearBaseline.alpha = if (btnClearBaseline.isEnabled) 1.0f else 0.45f
            IcomFullScreenPage.styleBlueSelectButton(btnSetBaseline, selected = false, isLightTheme = isLightTheme)
            IcomFullScreenPage.styleRedOutlineButton(btnClearBaseline, isLightTheme = isLightTheme)
            if (band != null) {
                graphView.updateState(
                    state = swrState,
                    startHz = band.startHz,
                    centerHz = band.centerHz,
                    endHz = band.endHz
                )
            } else {
                val center = uiState.frequencyHz ?: 0L
                graphView.updateState(
                    state = swrState,
                    centerHz = center,
                    stepHz = selectedStepHz,
                    pointCount = selectedPoints
                )
            }
        }

        btnSetBaseline.setOnClickListener {
            val swrState = coordinator.uiState.value.swrSweepState
            if (swrState.points.isEmpty()) {
                Toast.makeText(activity, "请先完成一次扫频再设为基准", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val curve = SwrBaselineCurve(
                points = swrState.points,
                bandPresetId = swrState.bandPreset?.id,
                savedAtMs = System.currentTimeMillis()
            )
            baselineCurve = curve
            settingsStore.saveSwrBaselineRaw(curve.serialize())
            refreshParamsUi()
            Toast.makeText(activity, "已保存为基准曲线", Toast.LENGTH_SHORT).show()
        }

        btnClearBaseline.setOnClickListener {
            baselineCurve = null
            settingsStore.clearSwrBaseline()
            refreshParamsUi()
            Toast.makeText(activity, "已清除基准曲线", Toast.LENGTH_SHORT).show()
        }

        btnStart.setOnClickListener {
            val state = coordinator.uiState.value
            val band = selectedBand
            if (state.linkState != LinkState.READY || (band == null && state.frequencyHz == null)) {
                Toast.makeText(activity, "请先连接电台并同步当前频率", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val bandTitle = band?.label?.uppercase(Locale.US)
            val msg = if (band != null) {
                String.format(
                    Locale.US,
                    "将在 %s 波段（%.3f–%.3f MHz）以 FM %d%% 功率极短脉冲扫频 %d 点，请确认已接好天线或假负载。",
                    bandTitle,
                    band.startHz / 1_000_000.0,
                    band.endHz / 1_000_000.0,
                    selectedPowerPercent,
                    band.pointCount
                )
            } else {
                val centerMhz = String.format(Locale.US, "%.3f", (state.frequencyHz ?: 0L) / 1_000_000.0)
                "将在 $centerMhz MHz 附近以 FM ${selectedPowerPercent}% 功率极短脉冲扫频（${selectedPoints} 点），请确认已接好天线或假负载。"
            }
            AlertDialog.Builder(activity)
                .setTitle("低功率发射确认")
                .setMessage(msg)
                .setPositiveButton("确认扫频") { _, _ ->
                    savedBand = band
                    savedBandInitialized = true
                    savedStepHz = selectedStepHz
                    savedPoints = selectedPoints
                    savedPowerPercent = selectedPowerPercent
                    coordinator.startSwrSweep(
                        stepHz = band?.stepHz ?: selectedStepHz,
                        pointCount = band?.pointCount ?: selectedPoints,
                        powerPercent = selectedPowerPercent,
                        bandPreset = band
                    )
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnStop.setOnClickListener {
            coordinator.cancelSwrSweep()
        }

        btnTuneBest.setOnClickListener {
            if (coordinator.uiState.value.swrSweepState.bestPoint == null) {
                Toast.makeText(activity, "请先执行扫频以获取最低驻波点", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (coordinator.tuneToSwrBestPoint()) {
                val best = coordinator.uiState.value.swrSweepState.bestPoint
                if (best != null) {
                    Toast.makeText(
                        activity,
                        String.format(Locale.US, "已切至 %.3f MHz (SWR %.2f)", best.frequencyHz / 1_000_000.0, best.swr),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        fun renderState(state: RadioUiState) {
            val swr = state.swrSweepState
            val isRunning = swr.status == SwrSweepStatus.PREPARING ||
                swr.status == SwrSweepStatus.SWEEPING ||
                swr.status == SwrSweepStatus.RESTORING
            val canStart = !isRunning
            val hasBest = state.linkState == LinkState.READY && !isRunning && swr.bestPoint != null

            refreshParamsUi()

            // 三大按钮常驻专属固件配色：开始扫频（金属蓝）/ 立即停止（暗底+亮红框）/ 切至最低点（暗青+青绿框）
            IcomFullScreenPage.styleBlueSelectButton(btnStart, selected = true, isLightTheme = isLightTheme)
            IcomFullScreenPage.styleRedOutlineButton(btnStop, isLightTheme = isLightTheme)
            IcomFullScreenPage.styleCyanActionButton(btnTuneBest, active = true, isLightTheme = isLightTheme)

            btnStart.isEnabled = canStart
            btnStart.alpha = if (state.linkState == LinkState.READY && canStart) 1.0f else 0.65f
            btnStop.isEnabled = true
            btnStop.alpha = 1.0f
            btnTuneBest.isEnabled = !isRunning
            btnTuneBest.alpha = if (hasBest) 1.0f else 0.65f
        }

        renderState(coordinator.uiState.value)

        val collectJob = activity.lifecycleScope.launch {
            coordinator.uiState.collect { st ->
                if (dialog.isShowing) {
                    renderState(st)
                }
            }
        }

        dialog.setOnDismissListener {
            collectJob.cancel()
            coordinator.cancelSwrSweep()
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
        }

        dialog.show()
    }
}
