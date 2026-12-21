package com.ic705.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.ic705.app.R
import com.ic705.protocol.swr.SwrPoint
import com.ic705.protocol.swr.SwrSweepState
import com.ic705.protocol.swr.SwrSweepStatus
import java.util.Locale

/**
 * 复刻 IC-705 原厂 SWR GRAPH 的大画幅 Canvas 视图（无动画、纯实色绘制，兼容 hardwareAccelerated="false"）：
 * - 深色纯黑 #000000 液晶底（亮色 #FFFFFF 高对比适配）；
 * - 3.0 / 2.0 / 1.5 细网格线 + 1.0 底轴与起/中/止三刻度短线；
 * - 高对比柱状图：< 2.0 亮蓝 #0068E8、>= 2.0 亮红 #D81C28；
 * - 最低驻波柱上方绘制亮绿倒三角 #2EE070，顶部青绿读数，底部精确显示 起始 | 中心 | 结束 频率。
 * - 基准曲线叠加：基准用琥珀橙虚线 #F5A623 / #D97706，当前用青白实线 #38E8FF / #0284C7，
 *   图表右上角绘制「基准 / 当前」图例；所有 Paint / Path / DashPathEffect 均在构造期预分配，
 *   `onDraw()` 仅做 reset + 浮点计算，零对象分配、无动画、无阴影。
 */
class SwrGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var sweepState: SwrSweepState = SwrSweepState()
    private var startFreqHz: Long = 0L
    private var centerFreqHz: Long = 0L
    private var endFreqHz: Long = 0L
    private var isLightTheme: Boolean = false
    private var linkReady: Boolean = true

    private var baselineCurve: SwrBaselineCurve? = null
    private var hasBaselineOverlay: Boolean = false

    private val density = resources.displayMetrics.density
    private val captionTextPx = resources.getDimension(R.dimen.ic705_caption_text_size)

    // ---- 主题色常量（预解析，避免 onDraw 内重复解析字符串） ----
    private val colorBgDark = Color.BLACK
    private val colorBgLight = Color.WHITE
    private val gridDark = Color.parseColor("#2E3236")
    private val gridLight = Color.parseColor("#D5DCE6")
    private val axisDark = Color.parseColor("#8A9096")
    private val axisLight = Color.parseColor("#64748B")
    private val scaleDark = Color.parseColor("#B0B6BC")
    private val scaleLight = Color.parseColor("#334155")
    private val footerDark = Color.parseColor("#C8CED4")
    private val footerLight = Color.parseColor("#1E293B")
    private val bestMarkerDark = Color.parseColor("#2EE070")
    private val bestMarkerLight = Color.parseColor("#16A34A")
    private val headerWarnLink = Color.parseColor("#E07818")
    private val headerBusyDark = Color.parseColor("#FF5252")
    private val headerBusyLight = Color.parseColor("#DC2626")
    private val headerIdleDark = Color.parseColor("#40C4D8")
    private val headerIdleLight = Color.parseColor("#0F766E")
    private val barLow = Color.parseColor("#0068E8")
    private val barHigh = Color.parseColor("#D81C28")
    private val baselineDark = Color.parseColor("#F5A623")
    private val baselineLight = Color.parseColor("#D97706")
    private val currentDark = Color.parseColor("#38E8FF")
    private val currentLight = Color.parseColor("#0284C7")

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = gridDark
        strokeWidth = 1f * density
    }

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = axisDark
        strokeWidth = 1.3f * density
    }

    private val barPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val bestMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = bestMarkerDark
        style = Paint.Style.FILL
    }

    private val bestMarkerPath = Path()

    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = headerIdleDark
        textSize = captionTextPx * 1.02f
        isFakeBoldText = true
    }

    private val scaleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = scaleDark
        textSize = captionTextPx * 0.90f
    }

    private val footerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = footerDark
        textSize = captionTextPx * 0.92f
    }

    // ---- 双曲线叠加：全部对象构造期预分配 ----
    private val baselinePath = Path()
    private val currentPath = Path()

    private val baselineDash30 = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)

    private val baselineLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baselineDark
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
        pathEffect = baselineDash30
    }

    private val currentLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = currentDark
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = null
    }

    private val legendTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = scaleDark
        textSize = captionTextPx * 0.84f
        textAlign = Paint.Align.LEFT
    }

    private val legendTextBaseline = "基准"
    private val legendTextCurrent = "当前"

    private val gridLevels = floatArrayOf(1.5f, 2.0f, 3.0f)

    private val maxSwrAxis = 3.55f
    private val minSwrAxis = 1.0f

    /**
     * 设置/清除基准曲线。仅在内容变化时刷新，`null` 或空曲线关闭叠加层。
     */
    fun setBaselineCurve(baseline: SwrBaselineCurve?) {
        val next = if (baseline != null && baseline.points.isNotEmpty()) baseline else null
        if (baselineCurve != next) {
            baselineCurve = next
            hasBaselineOverlay = next != null
            invalidate()
        }
    }

    fun setThemeAndLink(isLight: Boolean, ready: Boolean) {
        if (isLightTheme != isLight || linkReady != ready) {
            isLightTheme = isLight
            linkReady = ready
            invalidate()
        }
    }

    fun updateState(
        state: SwrSweepState,
        centerHz: Long,
        stepHz: Long,
        pointCount: Int
    ) {
        val half = pointCount / 2
        val start = (centerHz - half * stepHz).coerceAtLeast(0L)
        val end = centerHz + (pointCount - 1 - half) * stepHz
        updateState(state, start, centerHz, end)
    }

    fun updateState(
        state: SwrSweepState,
        startHz: Long,
        centerHz: Long,
        endHz: Long
    ) {
        sweepState = state
        startFreqHz = startHz
        centerFreqHz = centerHz
        endFreqHz = endHz
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(if (isLightTheme) colorBgLight else colorBgDark)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        gridPaint.color = if (isLightTheme) gridLight else gridDark
        axisPaint.color = if (isLightTheme) axisLight else axisDark
        scaleTextPaint.color = if (isLightTheme) scaleLight else scaleDark
        footerTextPaint.color = if (isLightTheme) footerLight else footerDark
        bestMarkerPaint.color = if (isLightTheme) bestMarkerLight else bestMarkerDark
        legendTextPaint.color = if (isLightTheme) scaleLight else scaleDark
        baselineLinePaint.color = if (isLightTheme) baselineLight else baselineDark
        currentLinePaint.color = if (isLightTheme) currentLight else currentDark

        val scaleLabelWidth = scaleTextPaint.measureText("3.0")
        val padLeft = (scaleLabelWidth + 14f * density).coerceAtLeast(38f * density)
        val padRight = 14f * density
        val topHeaderH = (captionTextPx + 14f * density).coerceAtLeast(28f * density)
        val bottomFooterH = (captionTextPx + 14f * density).coerceAtLeast(26f * density)

        val chartLeft = padLeft
        val chartRight = (w - padRight).coerceAtLeast(chartLeft + 10f)
        val chartTop = topHeaderH + 8f * density
        val chartBottom = (h - bottomFooterH).coerceAtLeast(chartTop + 20f)
        val chartH = chartBottom - chartTop
        val chartW = chartRight - chartLeft

        // 顶部进度与最低驻波读数
        val headerText = buildHeaderText()
        headerPaint.color = when {
            !linkReady && sweepState.status == SwrSweepStatus.IDLE && sweepState.points.isEmpty() ->
                headerWarnLink
            sweepState.status == SwrSweepStatus.SWEEPING || sweepState.status == SwrSweepStatus.PREPARING ->
                if (isLightTheme) headerBusyLight else headerBusyDark
            isLightTheme -> headerIdleLight
            else -> headerIdleDark
        }
        canvas.drawText(headerText, 10f * density, 6f * density + captionTextPx, headerPaint)

        // 水平刻度线（1.0 / 1.5 / 2.0 / 3.0，纵轴映射 1.0..3.6，给 >3.0 高柱留出自然余量）
        val swrSpan = maxSwrAxis - minSwrAxis

        for (lvl in gridLevels) {
            val y = chartBottom - ((lvl - minSwrAxis) / swrSpan) * chartH
            canvas.drawLine(chartLeft, y, chartRight, y, gridPaint)
            canvas.drawText(
                String.format(Locale.US, "%.1f", lvl),
                8f * density,
                y + scaleTextPaint.textSize * 0.34f,
                scaleTextPaint
            )
        }

        // 1.0 底轴线与左侧 1.0 标签
        canvas.drawLine(chartLeft, chartBottom, chartRight, chartBottom, axisPaint)
        canvas.drawText(
            "1.0",
            8f * density,
            chartBottom + scaleTextPaint.textSize * 0.34f,
            scaleTextPaint
        )

        // 柱状图（动态适配最多 31 根柱子均匀排布）
        val totalSlots = when {
            sweepState.totalPoints > 0 -> sweepState.totalPoints.coerceAtLeast(sweepState.points.size)
            sweepState.points.isNotEmpty() -> sweepState.points.size
            else -> 17
        }.coerceAtLeast(1)
        val slotW = chartW / totalSlots
        val barW = (slotW * 0.64f).coerceAtLeast(3.5f * density)
        val bestIdx = sweepState.bestPoint?.index
        val minBarH = 4.5f * density

        for (pt: SwrPoint in sweepState.points) {
            if (pt.index !in 0 until totalSlots) continue
            val cx = chartLeft + (pt.index + 0.5f) * slotW
            val left = cx - barW / 2f
            val right = cx + barW / 2f
            val top = swrBarTop(pt.swr, chartBottom, chartH, minBarH)

            barPaint.color = if (pt.swr < 2.0f) barLow else barHigh
            canvas.drawRect(left, top, right, chartBottom, barPaint)

            if (bestIdx == pt.index) {
                // 最低驻波柱上方亮绿倒三角 #2EE070
                val triHalfW = (barW * 0.46f).coerceIn(4f * density, 6.5f * density)
                val triH = triHalfW * 1.22f
                val triBottomY = (top - 3.5f * density).coerceAtLeast(chartTop + triH)
                val triTopY = triBottomY - triH
                bestMarkerPath.reset()
                bestMarkerPath.moveTo(cx, triBottomY)
                bestMarkerPath.lineTo(cx - triHalfW, triTopY)
                bestMarkerPath.lineTo(cx + triHalfW, triTopY)
                bestMarkerPath.close()
                canvas.drawPath(bestMarkerPath, bestMarkerPaint)
            }
        }

        // 底轴三处短刻度（对应首柱、中柱、末柱中心位置）
        val firstTickX = chartLeft + 0.5f * slotW
        val midTickX = chartLeft + (totalSlots / 2 + 0.5f) * slotW
        val lastTickX = chartLeft + (totalSlots - 0.5f) * slotW
        val tickLen = 5f * density
        canvas.drawLine(firstTickX, chartBottom, firstTickX, chartBottom + tickLen, axisPaint)
        canvas.drawLine(midTickX, chartBottom, midTickX, chartBottom + tickLen, axisPaint)
        canvas.drawLine(lastTickX, chartBottom, lastTickX, chartBottom + tickLen, axisPaint)

        // 底部起止与中心频率标注：存在已绘制扫频点时严格取自 points 首/中/尾频点，绝不跳回默认
        val pts = sweepState.points
        val (dispStartHz, dispCenterHz, dispEndHz) = if (pts.isNotEmpty()) {
            val firstHz = pts.first().frequencyHz
            val midHz = pts[pts.size / 2].frequencyHz
            val lastHz = pts.last().frequencyHz
            Triple(firstHz, midHz, lastHz)
        } else if (hasBaselineOverlay) {
            // 当前尚无频点时，用基准频点确定起止频率，确保横轴与基准曲线对齐
            val bPts = baselineCurve?.points
            if (bPts != null && bPts.isNotEmpty()) {
                Triple(bPts.first().frequencyHz, bPts[bPts.size / 2].frequencyHz, bPts.last().frequencyHz)
            } else {
                Triple(startFreqHz, centerFreqHz, endFreqHz)
            }
        } else {
            Triple(startFreqHz, centerFreqHz, endFreqHz)
        }

        // 双曲线叠加层：基准虚线 + 当前实线（绘制于柱状图之上，不遮挡底部频率标注）
        if (hasBaselineOverlay) {
            drawComparisonOverlay(canvas, chartLeft, chartRight, chartTop, chartBottom, chartH, dispStartHz, dispEndHz)
        }

        if (dispCenterHz > 0L) {
            val startStr = formatMhz(dispStartHz)
            val centerStr = formatMhz(dispCenterHz)
            val endStr = formatMhz(dispEndHz)
            val yFooter = chartBottom + tickLen + footerTextPaint.textSize + 2f * density

            footerTextPaint.textAlign = Paint.Align.LEFT
            val startHalfW = footerTextPaint.measureText(startStr) / 2f
            val startDrawX = (firstTickX - startHalfW).coerceAtLeast(chartLeft - 4f * density)
            canvas.drawText(startStr, startDrawX, yFooter, footerTextPaint)

            footerTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(centerStr, midTickX, yFooter, footerTextPaint)

            footerTextPaint.textAlign = Paint.Align.RIGHT
            val endHalfW = footerTextPaint.measureText(endStr) / 2f
            val endDrawX = (lastTickX + endHalfW).coerceAtMost(w - 6f * density)
            canvas.drawText(endStr, endDrawX, yFooter, footerTextPaint)
        }
    }

    /**
     * 绘制基准虚线与当前实线（零分配：仅 reset 预分配 Path，无临时对象）。
     * 横轴频率范围取 [freqStartHz, freqEndHz]（与底部标注一致），基准点按自身 frequencyHz 映射，
     * 因此与当前频段重合时两曲线严格对齐。
     */
    private fun drawComparisonOverlay(
        canvas: Canvas,
        chartLeft: Float,
        chartRight: Float,
        chartTop: Float,
        chartBottom: Float,
        chartH: Float,
        freqStartHz: Long,
        freqEndHz: Long
    ) {
        val spanHz = (freqEndHz - freqStartHz).toFloat()
        val chartW = chartRight - chartLeft
        val usableStart: Long
        val usableEnd: Long
        val bPts = baselineCurve?.points ?: return
        if (spanHz > 0f) {
            usableStart = freqStartHz
            usableEnd = freqEndHz
        } else {
            // 单点范围：以基准自身起止兜底，统一映射到图表中点
            usableStart = bPts.first().frequencyHz
            usableEnd = usableStart
        }

        // 基准虚线
        baselinePath.reset()
        var started = false
        for (i in bPts.indices) {
            val pt = bPts[i]
            val x = freqToX(pt.frequencyHz, usableStart, usableEnd, chartLeft, chartW)
            val y = swrToChartY(pt.swr, chartBottom, chartH, chartTop)
            if (!started) {
                baselinePath.moveTo(x, y)
                started = true
            } else {
                baselinePath.lineTo(x, y)
            }
        }
        if (started) canvas.drawPath(baselinePath, baselineLinePaint)

        // 当前实线
        val curPts = sweepState.points
        if (curPts.isNotEmpty()) {
            currentPath.reset()
            started = false
            for (i in curPts.indices) {
                val pt = curPts[i]
                val x = freqToX(pt.frequencyHz, usableStart, usableEnd, chartLeft, chartW)
                val y = swrToChartY(pt.swr, chartBottom, chartH, chartTop)
                if (!started) {
                    currentPath.moveTo(x, y)
                    started = true
                } else {
                    currentPath.lineTo(x, y)
                }
            }
            if (started) canvas.drawPath(currentPath, currentLinePaint)
        }

        drawLegend(canvas, chartRight, chartTop)
    }

    /** 右上角简洁图例：「- - 基准」「—— 当前」。 */
    private fun drawLegend(canvas: Canvas, chartRight: Float, chartTop: Float) {
        val textH = legendTextPaint.textSize
        val sampleW = 16f * density
        val gap = 4f * density
        val between = 10f * density
        val baseW = legendTextPaint.measureText(legendTextBaseline)
        val curW = legendTextPaint.measureText(legendTextCurrent)
        val totalW = sampleW + gap + baseW + between + sampleW + gap + curW
        val top = chartTop + 2f * density
        val textY = top + textH
        var x = (chartRight - totalW).coerceAtLeast(0f)
        val midY = top + textH * 0.5f

        // 基准虚线样例（两段短划，避免放大阵列）
        x += dashSample(canvas, x, midY, sampleW, baselineLinePaint)
        x += gap
        canvas.drawText(legendTextBaseline, x, textY, legendTextPaint)
        x += baseW + between

        // 当前实线样例
        x += dashSample(canvas, x, midY, sampleW, currentLinePaint)
        x += gap
        canvas.drawText(legendTextCurrent, x, textY, legendTextPaint)
    }

    /** 用两条短线段绘制图例样例，返回占用宽度。 */
    private fun dashSample(canvas: Canvas, left: Float, y: Float, width: Float, paint: Paint): Float {
        val seg = width * 0.38f
        canvas.drawLine(left, y, left + seg, y, paint)
        if (paint.pathEffect != null) {
            canvas.drawLine(left + seg * 1.6f, y, left + width, y, paint)
        } else {
            canvas.drawLine(left + seg, y, left + width, y, paint)
        }
        return width
    }

    private fun freqToX(hz: Long, startHz: Long, endHz: Long, chartLeft: Float, chartW: Float): Float {
        if (endHz <= startHz) return chartLeft + chartW * 0.5f
        val norm = (hz - startHz).toFloat() / (endHz - startHz).toFloat()
        return chartLeft + norm.coerceIn(0f, 1f) * chartW
    }

    private fun swrToChartY(swr: Float, chartBottom: Float, chartH: Float, chartTop: Float): Float {
        val clamped = swr.coerceIn(minSwrAxis, maxSwrAxis)
        val y = chartBottom - ((clamped - minSwrAxis) / (maxSwrAxis - minSwrAxis)) * chartH
        return y.coerceIn(chartTop, chartBottom)
    }

    private fun swrBarTop(swr: Float, chartBottom: Float, chartH: Float, minBarH: Float): Float {
        val clamped = swr.coerceIn(minSwrAxis, maxSwrAxis)
        val y = chartBottom - ((clamped - minSwrAxis) / (maxSwrAxis - minSwrAxis)) * chartH
        return y.coerceAtMost(chartBottom - minBarH)
    }

    private fun buildHeaderText(): String {
        if (!linkReady && sweepState.status == SwrSweepStatus.IDLE && sweepState.points.isEmpty()) {
            return "未连接电台 | 最低: --"
        }
        val progress = if (sweepState.totalPoints > 0) {
            "${sweepState.completedPoints}/${sweepState.totalPoints}"
        } else {
            "0/0"
        }
        val best = sweepState.bestPoint
        val bestText = if (best != null) {
            String.format(Locale.US, "最低: %.1f @ %.3f MHz", best.swr, best.frequencyHz / 1_000_000.0)
        } else {
            "最低: --"
        }
        val statusPrefix = when (sweepState.status) {
            SwrSweepStatus.PREPARING -> "准备中"
            SwrSweepStatus.SWEEPING -> "扫频中 $progress"
            SwrSweepStatus.RESTORING -> "还原中"
            SwrSweepStatus.COMPLETED -> "完成 $progress"
            SwrSweepStatus.ABORTED -> if (sweepState.restored) "已中止 $progress" else "已中止(请核对电台)"
            SwrSweepStatus.IDLE -> "就绪"
        }
        return "$statusPrefix | $bestText"
    }

    private fun formatMhz(hz: Long): String =
        String.format(Locale.US, "%.3f", hz / 1_000_000.0)
}
