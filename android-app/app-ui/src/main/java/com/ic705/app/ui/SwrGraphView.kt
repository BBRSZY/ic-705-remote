package com.ic705.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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

    private val density = resources.displayMetrics.density
    private val captionTextPx = resources.getDimension(R.dimen.ic705_caption_text_size)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E3236")
        strokeWidth = 1f * density
    }

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A9096")
        strokeWidth = 1.3f * density
    }

    private val barPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val bestMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2EE070")
        style = Paint.Style.FILL
    }

    private val bestMarkerPath = Path()

    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#40C4D8")
        textSize = captionTextPx * 1.02f
        isFakeBoldText = true
    }

    private val scaleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0B6BC")
        textSize = captionTextPx * 0.90f
    }

    private val footerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C8CED4")
        textSize = captionTextPx * 0.92f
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
        canvas.drawColor(if (isLightTheme) Color.WHITE else Color.BLACK)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        gridPaint.color = if (isLightTheme) Color.parseColor("#D5DCE6") else Color.parseColor("#2E3236")
        axisPaint.color = if (isLightTheme) Color.parseColor("#64748B") else Color.parseColor("#8A9096")
        scaleTextPaint.color = if (isLightTheme) Color.parseColor("#334155") else Color.parseColor("#B0B6BC")
        footerTextPaint.color = if (isLightTheme) Color.parseColor("#1E293B") else Color.parseColor("#C8CED4")
        bestMarkerPaint.color = if (isLightTheme) Color.parseColor("#16A34A") else Color.parseColor("#2EE070")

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
                Color.parseColor("#E07818")
            sweepState.status == SwrSweepStatus.SWEEPING || sweepState.status == SwrSweepStatus.PREPARING ->
                if (isLightTheme) Color.parseColor("#DC2626") else Color.parseColor("#FF5252")
            isLightTheme -> Color.parseColor("#0F766E")
            else -> Color.parseColor("#40C4D8")
        }
        canvas.drawText(headerText, 10f * density, 6f * density + captionTextPx, headerPaint)

        // 水平刻度线（1.0 / 1.5 / 2.0 / 3.0，纵轴映射 1.0..3.6，给 >3.0 高柱留出自然余量）
        val maxSwrAxis = 3.55f
        val minSwrAxis = 1.0f
        fun swrToY(swr: Float): Float {
            val clamped = swr.coerceIn(minSwrAxis, maxSwrAxis)
            val norm = (clamped - minSwrAxis) / (maxSwrAxis - minSwrAxis)
            return chartBottom - norm * chartH
        }

        val gridLevels = floatArrayOf(1.5f, 2.0f, 3.0f)
        for (lvl in gridLevels) {
            val y = swrToY(lvl)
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

        for (pt: SwrPoint in sweepState.points) {
            if (pt.index !in 0 until totalSlots) continue
            val cx = chartLeft + (pt.index + 0.5f) * slotW
            val left = cx - barW / 2f
            val right = cx + barW / 2f
            val minBarH = 4.5f * density
            val top = swrToY(pt.swr).coerceAtMost(chartBottom - minBarH)

            barPaint.color = if (pt.swr < 2.0f) {
                Color.parseColor("#0068E8")
            } else {
                Color.parseColor("#D81C28")
            }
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
        } else {
            Triple(startFreqHz, centerFreqHz, endFreqHz)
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
