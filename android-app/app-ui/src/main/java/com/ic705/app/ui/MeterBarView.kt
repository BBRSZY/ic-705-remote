package com.ic705.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.ic705.app.R
import com.ic705.protocol.meter.MeterCalibration
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.meter.MeterReading
import kotlin.math.roundToInt

/**
 * ICOM IC-705 原厂风格原生 Canvas 多用表视图：
 * - 左右分栏：左侧约 72% 为高密度细竖条刻度（56 根）+ 极细基线与短刻度齿，右侧约 28% 为圆角黑底数值汇总箱。
 * - 接收态：S 表 1–9 亮蓝 #0068E8、+20/+40/+60dB 亮红 #D81C28 配顶部白/红标尺线。
 * - 发射态：Po/Vd 亮蓝 #0068E8（Vd 配红基准线），SWR/Id/COMP 银白 #D0D4D8（告警亮红 #D81C28），ALC 正常区配红基准线；未点亮槽位 #282C2E。
 * - 右侧汇总箱：标签（Po: / SWR: / Id:）左对齐，数值（10W / 1.1 / 2.2A）右对齐。
 * - 性能红线：所有 Paint、RectF、刻度数组与颜色常量均预分配，onDraw() 零高频对象分配。
 */
class MeterBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class STick(val norm: Float, val label: String, val isRed: Boolean)
    private data class TxMeterSpec(
        val id: MeterId,
        val label: String,
        val useBlue: Boolean,
        val labelColon: String = "$label:"
    )

    private var isTx: Boolean = false
    private var isLightTheme: Boolean = false
    private var maxTxMeters: Int = 3
    private var twoColumnGridFor3Plus: Boolean = false
    private var readings: Map<MeterId, MeterReading> = emptyMap()
    private val activeTxSpecs = ArrayList<TxMeterSpec>(6).apply {
        add(TX_SPECS[0]) // PO
        add(TX_SPECS[3]) // SWR
    }

    private val density = resources.displayMetrics.density
    private val textScale: Float = readFloatDimen(R.dimen.ic705_meter_text_scale, 1.0f).coerceIn(0.8f, 1.8f)
    private val windowHeightScale: Float = readFloatDimen(R.dimen.ic705_meter_window_height_scale, 1.0f).coerceIn(1.0f, 2.0f)
    private val rxFillBoost: Float = readFloatDimen(R.dimen.ic705_meter_rx_fill_boost, 1.0f).coerceIn(1.0f, 1.25f)

    private val trackPaint = Paint().apply {
        color = COLOR_TRACK
        style = Paint.Style.FILL
    }
    private val barPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val boxFillPaint = Paint().apply {
        color = COLOR_BOX_BG
        style = Paint.Style.FILL
    }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BOX_BORDER
        strokeWidth = density * 1f
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_WHITE
        textSize = density * LABEL_TEXT_DP * METER_SCALE * textScale
        typeface = Typeface.MONOSPACE
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PURE_WHITE
        textSize = density * VALUE_TEXT_DP * METER_SCALE * textScale
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val summaryLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_SILVER
        textSize = density * SUMMARY_TEXT_DP * METER_SCALE * textScale
        typeface = Typeface.MONOSPACE
    }
    private val summaryValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PURE_WHITE
        textSize = density * SUMMARY_TEXT_DP * METER_SCALE * textScale
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val tickPaint = Paint().apply {
        strokeWidth = density * 1f
    }
    private val tickTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = density * TICK_TEXT_DP * METER_SCALE * textScale
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }
    private val rect = RectF()
    private val boxRect = RectF()

    private var lowPerformanceMode: Boolean = false
    private var lastDrawRequestMs: Long = 0L
    private var pendingInvalidate: Boolean = false
    private val deferredInvalidate = Runnable {
        pendingInvalidate = false
        lastDrawRequestMs = android.os.SystemClock.uptimeMillis()
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun setLightTheme(light: Boolean) {
        if (isLightTheme == light) return
        isLightTheme = light
        invalidate()
    }

    fun setLowPerformanceMode(enabled: Boolean) {
        lowPerformanceMode = enabled
    }

    /**
     * 设置发射多用表容量与分段多列布局策略（由 EditionLayoutPolicy 注入）。
     * bodycam 维持 (3, false) 单列；generic 使用 (6, true)：1–3 单列 / 4 项 2×2 / 5–6 项 3×2。
     */
    fun setTxLayoutPolicy(maxTxMeters: Int, twoColumnGridFor3Plus: Boolean) {
        val clampedMax = maxTxMeters.coerceIn(1, TX_SPECS.size)
        if (this.maxTxMeters == clampedMax && this.twoColumnGridFor3Plus == twoColumnGridFor3Plus) {
            return
        }
        this.maxTxMeters = clampedMax
        this.twoColumnGridFor3Plus = twoColumnGridFor3Plus
        if (isTx) requestLayout()
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun setTxMeterSelection(selectedIds: List<MeterId>) {
        if (activeTxSpecs.size == selectedIds.size &&
            activeTxSpecs.indices.all { idx -> activeTxSpecs[idx].id == selectedIds[idx] }
        ) {
            return
        }
        activeTxSpecs.clear()
        for (id in selectedIds) {
            if (activeTxSpecs.size >= maxTxMeters) break
            val spec = TX_SPECS.firstOrNull { it.id == id }
            if (spec != null && spec !in activeTxSpecs) {
                activeTxSpecs.add(spec)
            }
        }
        if (activeTxSpecs.isEmpty()) {
            activeTxSpecs.add(TX_SPECS[0])
            if (maxTxMeters >= 2) activeTxSpecs.add(TX_SPECS[3])
        }
        if (isTx) requestLayout()
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun update(transmitting: Boolean, meterMap: Map<MeterId, MeterReading>) {
        val layoutChanged = isTx != transmitting
        isTx = transmitting
        readings = meterMap
        if (layoutChanged) requestLayout()
        if (!isAttachedToWindow || !isShown) return
        if (!lowPerformanceMode || layoutChanged) {
            removeCallbacks(deferredInvalidate)
            pendingInvalidate = false
            lastDrawRequestMs = android.os.SystemClock.uptimeMillis()
            invalidate()
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val elapsed = now - lastDrawRequestMs
        if (elapsed >= LOW_PERF_METER_INTERVAL_MS) {
            removeCallbacks(deferredInvalidate)
            pendingInvalidate = false
            lastDrawRequestMs = now
            invalidate()
        } else if (!pendingInvalidate) {
            pendingInvalidate = true
            postDelayed(deferredInvalidate, LOW_PERF_METER_INTERVAL_MS - elapsed)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(deferredInvalidate)
        pendingInvalidate = false
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val naturalRxH = RX_HEIGHT_DP * METER_SCALE * textScale * density
        val desiredHeight = if (windowHeightScale > 1.01f) {
            // generic 等高窗口模式：RX 与 TX(1..6) 严格等高（约 62.4dp），消除 RX↔TX 切换跳动
            (naturalRxH * windowHeightScale).roundToInt()
        } else if (isTx) {
            val count = activeTxSpecs.size.coerceIn(1, maxTxMeters)
            val rows = when {
                twoColumnGridFor3Plus && count >= 5 -> 3
                twoColumnGridFor3Plus && count == 4 -> 2
                else -> count
            }
            (rows * TX_ROW_HEIGHT_DP * METER_SCALE * textScale * density).roundToInt()
        } else {
            naturalRxH.roundToInt()
        }
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val resolvedH = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (!isTx) {
            val naturalRxH = RX_HEIGHT_DP * METER_SCALE * textScale * density
            if (windowHeightScale > 1.01f && h > naturalRxH + 0.5f) {
                val offsetY = (h - naturalRxH) * 0.5f
                canvas.save()
                canvas.translate(0f, offsetY)
                drawSingleSMeter(canvas, w, naturalRxH)
                canvas.restore()
            } else {
                drawSingleSMeter(canvas, w, h)
            }
        } else if (twoColumnGridFor3Plus && activeTxSpecs.size >= 4) {
            val rows = if (activeTxSpecs.size >= 5) 3 else 2
            drawTxMetersMultiCol(canvas, w, h, rows)
        } else {
            val count = activeTxSpecs.size.coerceIn(1, maxTxMeters)
            val targetH = if (windowHeightScale > 1.01f && count <= 2) {
                val naturalSingleH = (count * 26f * METER_SCALE * textScale * density)
                if (naturalSingleH < h - 0.5f) naturalSingleH else h
            } else {
                h
            }
            if (targetH < h - 0.5f) {
                canvas.save()
                canvas.translate(0f, (h - targetH) * 0.5f)
                drawTxMetersGrid(canvas, w, targetH)
                canvas.restore()
            } else {
                drawTxMetersGrid(canvas, w, h)
            }
        }
    }

    private fun drawSummaryBox(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, d: Float) {
        boxFillPaint.color = if (isLightTheme) COLOR_LIGHT_BOX_BG else COLOR_BOX_BG
        boxStrokePaint.color = if (isLightTheme) COLOR_LIGHT_BOX_BORDER else COLOR_BOX_BORDER
        boxRect.set(left + 0.5f, top + 0.5f, right - 0.5f, bottom - 0.5f)
        val r = d * 4f
        canvas.drawRoundRect(boxRect, r, r, boxFillPaint)
        canvas.drawRoundRect(boxRect, r, r, boxStrokePaint)
    }

    private fun drawSingleSMeter(canvas: Canvas, w: Float, h: Float) {
        val reading = readings[MeterId.S_METER]
        val raw = reading?.raw ?: 0
        val sVal = reading?.value ?: 0f
        val norm = MeterCalibration.normalizedOf(MeterId.S_METER, raw)

        val d = density * METER_SCALE * textScale
        labelPaint.textSize = density * LABEL_TEXT_DP * METER_SCALE * textScale
        valuePaint.textSize = density * VALUE_TEXT_DP * METER_SCALE * textScale
        tickTextPaint.textSize = density * TICK_TEXT_DP * METER_SCALE * textScale * rxFillBoost

        val textColor = if (isLightTheme) COLOR_LIGHT_TEXT else COLOR_PURE_WHITE
        val mutedColor = if (isLightTheme) COLOR_LIGHT_MUTED else COLOR_MUTED
        val blueColor = if (isLightTheme) COLOR_LIGHT_BLUE else COLOR_BLUE
        val redColor = COLOR_RED
        val orangeColor = if (isLightTheme) COLOR_LIGHT_ORANGE else COLOR_ORANGE
        trackPaint.color = if (isLightTheme) COLOR_LIGHT_TRACK else COLOR_TRACK

        // 左右分栏：左 72% 高密度细竖条刻度，右 28% 圆角黑底汇总箱
        val gapW = d * 6f
        val leftZoneRight = w * LEFT_PANEL_RATIO - gapW * 0.5f
        val boxLeft = w * LEFT_PANEL_RATIO + gapW * 0.5f

        val leftLabelW = d * 14f
        val barLeft = leftLabelW
        val barRight = leftZoneRight.coerceAtLeast(barLeft + d * 60f)
        val barWidth = barRight - barLeft

        // 顶部白/红标尺线 + 刻度文字（rxFillBoost > 1 时适度收紧上下留白，增高 S 刻度柱占比，零对象分配）
        val tightRx = rxFillBoost > 1.01f
        val tickTextY = d * (if (tightRx) 8.6f else 9.5f)
        val tickLineY = d * (if (tightRx) 11.4f else 12.5f)
        val tickTop = tickLineY - d * 2.0f
        val tickBottom = tickLineY + d * 1.5f
        val s9X = barLeft + barWidth * (120f / 255f)

        tickPaint.color = textColor
        canvas.drawLine(barLeft, tickLineY, s9X, tickLineY, tickPaint)
        tickPaint.color = redColor
        canvas.drawLine(s9X, tickLineY, barRight, tickLineY, tickPaint)

        for (i in S_TICKS.indices) {
            val tick = S_TICKS[i]
            val x = barLeft + barWidth * tick.norm
            val c = if (tick.isRed) redColor else textColor
            tickPaint.color = c
            tickTextPaint.color = c
            canvas.drawLine(x, tickTop, x, tickBottom, tickPaint)
            canvas.drawText(tick.label, x, tickTextY, tickTextPaint)
        }

        // 左侧 S 标签
        labelPaint.color = textColor
        labelPaint.textAlign = Paint.Align.LEFT
        val barTop = tickBottom + d * (if (tightRx) 1.6f else 2.5f)
        val barBottom = (h - d * (if (tightRx) 1.2f else 2.5f)).coerceAtLeast(barTop + d * 8f)
        canvas.drawText("S", 0f, (barTop + barBottom) * 0.5f + d * 4.5f, labelPaint)

        // 高密度极细竖条刻度（56 根）
        val segGap = (barWidth / S_SEGMENTS * 0.34f).coerceAtLeast(1f)
        val segW = ((barWidth - segGap * (S_SEGMENTS - 1)) / S_SEGMENTS).coerceAtLeast(1f)
        val activeSegments = (norm * S_SEGMENTS).roundToInt().coerceIn(0, S_SEGMENTS)
        for (i in 0 until S_SEGMENTS) {
            val sx = barLeft + i * (segW + segGap)
            rect.set(sx, barTop, sx + segW, barBottom)
            if (i < activeSegments) {
                barPaint.color = if (i >= S9_SEGMENT_INDEX) redColor else blueColor
                canvas.drawRect(rect, barPaint)
            } else {
                canvas.drawRect(rect, trackPaint)
            }
        }

        // 右侧圆角黑底细框数值汇总箱（标签左对齐，数值右对齐）
        drawSummaryBox(canvas, boxLeft, d * 1.5f, w, h - d * 1.5f, d)
        val boxPad = d * 6f
        val centerY = h * 0.5f + d * 4.5f
        labelPaint.color = mutedColor
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("S:", boxLeft + boxPad, centerY, labelPaint)

        val sText = if (reading == null) "--" else MeterCalibration.formatValue(MeterId.S_METER, raw)
        valuePaint.color = when {
            reading == null -> mutedColor
            sVal >= 9f -> orangeColor
            else -> textColor
        }
        valuePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(sText, w - boxPad, centerY, valuePaint)
    }

    private fun drawTxMetersGrid(canvas: Canvas, w: Float, h: Float) {
        val count = activeTxSpecs.size.coerceIn(1, maxTxMeters)
        val d = density * METER_SCALE * textScale
        labelPaint.textSize = density * LABEL_TEXT_DP * METER_SCALE * textScale
        summaryLabelPaint.textSize = density * SUMMARY_TEXT_DP * METER_SCALE * textScale
        summaryValuePaint.textSize = density * SUMMARY_TEXT_DP * METER_SCALE * textScale

        val textColor = if (isLightTheme) COLOR_LIGHT_TEXT else COLOR_PURE_WHITE
        val silverColor = if (isLightTheme) COLOR_LIGHT_SILVER else COLOR_SILVER
        val mutedColor = if (isLightTheme) COLOR_LIGHT_MUTED else COLOR_MUTED
        val blueColor = if (isLightTheme) COLOR_LIGHT_BLUE else COLOR_BLUE
        val orangeColor = if (isLightTheme) COLOR_LIGHT_ORANGE else COLOR_ORANGE
        val redColor = COLOR_RED
        val baseLineColor = if (isLightTheme) COLOR_LIGHT_MUTED else COLOR_BASE_LINE
        trackPaint.color = if (isLightTheme) COLOR_LIGHT_TRACK else COLOR_TRACK

        val gapW = d * 6f
        val leftZoneRight = w * LEFT_PANEL_RATIO - gapW * 0.5f
        val boxLeft = w * LEFT_PANEL_RATIO + gapW * 0.5f

        val rowH = h / count
        val labelColW = d * 28f
        val barLeft = labelColW
        val barRight = leftZoneRight.coerceAtLeast(barLeft + d * 50f)
        val barW = barRight - barLeft
        val segGap = (barW / TX_SEGMENTS * 0.34f).coerceAtLeast(1f)
        val segW = ((barW - segGap * (TX_SEGMENTS - 1)) / TX_SEGMENTS).coerceAtLeast(1f)

        // 右侧汇总箱外框
        drawSummaryBox(canvas, boxLeft, d * 1f, w, h - d * 1f, d)
        val boxPad = d * 6f

        for (i in 0 until count) {
            val spec = activeTxSpecs[i]
            val rowTop = i * rowH
            val rowCenterY = rowTop + rowH * 0.5f
            val textBaseline = rowCenterY + d * 4.2f

            val r = readings[spec.id]
            val raw = r?.raw ?: 0
            val norm = if (r == null) 0f else MeterCalibration.normalizedOf(spec.id, raw)
            val isSwrHigh = spec.id == MeterId.SWR && r != null && MeterCalibration.isSwrAlarm(raw)
            val isAlcOver = spec.id == MeterId.ALC && r != null && MeterCalibration.isAlcOverLimit(raw)

            // 左侧仪表标签
            labelPaint.color = when {
                isSwrHigh -> redColor
                isAlcOver -> orangeColor
                else -> textColor
            }
            labelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(spec.label, 0f, textBaseline, labelPaint)

            // 左侧高密度极细竖条刻度（56 根）
            val barTop = rowTop + rowH * 0.18f
            val barBottom = rowTop + rowH * 0.68f
            val activeSegs = (norm * TX_SEGMENTS).roundToInt().coerceIn(0, TX_SEGMENTS)

            for (s in 0 until TX_SEGMENTS) {
                val sx = barLeft + s * (segW + segGap)
                rect.set(sx, barTop, sx + segW, barBottom)
                if (s < activeSegs) {
                    barPaint.color = when {
                        isSwrHigh -> redColor
                        isAlcOver -> redColor
                        spec.useBlue -> blueColor
                        else -> silverColor
                    }
                    canvas.drawRect(rect, barPaint)
                } else {
                    canvas.drawRect(rect, trackPaint)
                }
            }

            // 发射仪表进度条下方 1dp 水平基线与短刻度齿（不画刻度数字）
            val baseLineY = barBottom + d * 2.2f
            val tickToothBottom = baseLineY + d * 2.0f
            when (spec.id) {
                MeterId.VD -> {
                    tickPaint.color = redColor
                    canvas.drawLine(barLeft, baseLineY, barRight, baseLineY, tickPaint)
                }
                MeterId.ALC -> {
                    val alcEndX = barLeft + barW * (120f / 255f)
                    tickPaint.color = redColor
                    canvas.drawLine(barLeft, baseLineY, alcEndX, baseLineY, tickPaint)
                    tickPaint.color = baseLineColor
                    canvas.drawLine(alcEndX, baseLineY, barRight, baseLineY, tickPaint)
                }
                else -> {
                    tickPaint.color = baseLineColor
                    canvas.drawLine(barLeft, baseLineY, barRight, baseLineY, tickPaint)
                }
            }
            for (t in 0..TX_BASE_TICKS) {
                val tx = barLeft + barW * (t / TX_BASE_TICKS.toFloat())
                tickPaint.color = when {
                    spec.id == MeterId.VD -> redColor
                    spec.id == MeterId.ALC && t <= 2 -> redColor
                    else -> baseLineColor
                }
                canvas.drawLine(tx, baseLineY, tx, tickToothBottom, tickPaint)
            }

            // 右侧汇总箱左右两端对齐：标签左对齐（Po: / SWR: / Id:），数值右对齐（10W / 1.1 / 2.2A）
            summaryLabelPaint.color = when {
                isSwrHigh -> redColor
                isAlcOver -> orangeColor
                else -> silverColor
            }
            summaryLabelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(spec.labelColon, boxLeft + boxPad, textBaseline, summaryLabelPaint)

            val valText = if (r == null) "--" else MeterCalibration.formatValue(spec.id, raw)
            summaryValuePaint.color = when {
                isSwrHigh -> redColor
                isAlcOver -> orangeColor
                r == null -> mutedColor
                else -> textColor
            }
            summaryValuePaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(valText, w - boxPad, textBaseline, summaryValuePaint)
        }
    }

    /**
     * 通用端分段多列发射多用表网格：
     * - 4 项：2×2（两行两列，rowH ≈ 31.2dp）；
     * - 5–6 项：3×2（三行两列，rowH ≈ 20.8dp；5 项时第 3 行左下角半宽、右下留空，5↔6 切换不跳动）。
     * 全程复用预分配 Paint / RectF / 字符串常量，零新对象分配。
     */
    private fun drawTxMetersMultiCol(canvas: Canvas, w: Float, h: Float, rows: Int) {
        val count = activeTxSpecs.size.coerceIn(4, 6)
        val d = density * METER_SCALE * textScale
        val rowH = h / rows
        val colGap = d * 8f
        val cellW = ((w - colGap) * 0.5f).coerceAtLeast(d * 40f)

        val cellTextSize = (rowH * 0.48f).coerceAtMost(d * 10.5f)
        summaryLabelPaint.textSize = cellTextSize
        summaryValuePaint.textSize = cellTextSize

        val textColor = if (isLightTheme) COLOR_LIGHT_TEXT else COLOR_PURE_WHITE
        val silverColor = if (isLightTheme) COLOR_LIGHT_SILVER else COLOR_SILVER
        val mutedColor = if (isLightTheme) COLOR_LIGHT_MUTED else COLOR_MUTED
        val blueColor = if (isLightTheme) COLOR_LIGHT_BLUE else COLOR_BLUE
        val orangeColor = if (isLightTheme) COLOR_LIGHT_ORANGE else COLOR_ORANGE
        val redColor = COLOR_RED
        val baseLineColor = if (isLightTheme) COLOR_LIGHT_MUTED else COLOR_BASE_LINE
        trackPaint.color = if (isLightTheme) COLOR_LIGHT_TRACK else COLOR_TRACK

        // 中缝 1dp 竖分隔线
        val midX = w * 0.5f
        tickPaint.color = if (isLightTheme) COLOR_LIGHT_BOX_BORDER else COLOR_BOX_BORDER
        canvas.drawLine(midX, d * 1.5f, midX, h - d * 1.5f, tickPaint)

        // 单元内部纵向几何（rowH=20dp..25dp 下严格不重叠不裁切）
        val topPad = rowH * 0.04f
        val textToBarGap = rowH * 0.09f
        val baseLineOffset = rowH * 0.06f
        val tickToothLen = rowH * 0.06f
        val bottomPad = rowH * 0.05f

        val segGap = (cellW / TX_CELL_SEGMENTS * 0.34f).coerceAtLeast(1f)
        val segW = ((cellW - segGap * (TX_CELL_SEGMENTS - 1)) / TX_CELL_SEGMENTS).coerceAtLeast(1f)

        for (i in 0 until count) {
            val spec = activeTxSpecs[i]
            val row = i / 2
            val col = i % 2
            val rowTop = row * rowH
            val cellLeft = if (col == 0) 0f else cellW + colGap
            val cellRight = cellLeft + cellW

            val textBaseline = rowTop + topPad + cellTextSize * 0.78f
            val barTop = textBaseline + textToBarGap
            val barBottom = (rowTop + rowH - bottomPad - tickToothLen - baseLineOffset)
                .coerceAtLeast(barTop + 2f)
            val baseLineY = barBottom + baseLineOffset
            val tickToothBottom = baseLineY + tickToothLen

            val r = readings[spec.id]
            val raw = r?.raw ?: 0
            val norm = if (r == null) 0f else MeterCalibration.normalizedOf(spec.id, raw)
            val isSwrHigh = spec.id == MeterId.SWR && r != null && MeterCalibration.isSwrAlarm(raw)
            val isAlcOver = spec.id == MeterId.ALC && r != null && MeterCalibration.isAlcOverLimit(raw)

            // 上行：左标签 / 右数值
            summaryLabelPaint.color = when {
                isSwrHigh -> redColor
                isAlcOver -> orangeColor
                else -> textColor
            }
            summaryLabelPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(spec.label, cellLeft, textBaseline, summaryLabelPaint)

            val valText = if (r == null) "--" else MeterCalibration.formatValue(spec.id, raw)
            summaryValuePaint.color = when {
                isSwrHigh -> redColor
                isAlcOver -> orangeColor
                r == null -> mutedColor
                else -> textColor
            }
            summaryValuePaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(valText, cellRight, textBaseline, summaryValuePaint)

            // 下行：28 根细竖条刻度
            val activeSegs = (norm * TX_CELL_SEGMENTS).roundToInt().coerceIn(0, TX_CELL_SEGMENTS)
            for (s in 0 until TX_CELL_SEGMENTS) {
                val sx = cellLeft + s * (segW + segGap)
                rect.set(sx, barTop, sx + segW, barBottom)
                if (s < activeSegs) {
                    barPaint.color = when {
                        isSwrHigh -> redColor
                        isAlcOver -> redColor
                        spec.useBlue -> blueColor
                        else -> silverColor
                    }
                    canvas.drawRect(rect, barPaint)
                } else {
                    canvas.drawRect(rect, trackPaint)
                }
            }

            // 1dp 水平基线与短刻度齿（保留 Vd / ALC 红色基准线）
            when (spec.id) {
                MeterId.VD -> {
                    tickPaint.color = redColor
                    canvas.drawLine(cellLeft, baseLineY, cellRight, baseLineY, tickPaint)
                }
                MeterId.ALC -> {
                    val alcEndX = cellLeft + cellW * (120f / 255f)
                    tickPaint.color = redColor
                    canvas.drawLine(cellLeft, baseLineY, alcEndX, baseLineY, tickPaint)
                    tickPaint.color = baseLineColor
                    canvas.drawLine(alcEndX, baseLineY, cellRight, baseLineY, tickPaint)
                }
                else -> {
                    tickPaint.color = baseLineColor
                    canvas.drawLine(cellLeft, baseLineY, cellRight, baseLineY, tickPaint)
                }
            }
            for (t in 0..TX_BASE_TICKS) {
                val tx = cellLeft + cellW * (t / TX_BASE_TICKS.toFloat())
                tickPaint.color = when {
                    spec.id == MeterId.VD -> redColor
                    spec.id == MeterId.ALC && t <= 2 -> redColor
                    else -> baseLineColor
                }
                canvas.drawLine(tx, baseLineY, tx, tickToothBottom, tickPaint)
            }
        }
    }

    private fun readFloatDimen(resId: Int, fallback: Float): Float = try {
        val out = TypedValue()
        resources.getValue(resId, out, true)
        out.float
    } catch (_: Throwable) {
        fallback
    }

    private companion object {
        const val METER_SCALE = 0.8f
        const val RX_HEIGHT_DP = 40f
        const val TX_ROW_HEIGHT_DP = 20f
        const val LEFT_PANEL_RATIO = 0.72f

        const val LABEL_TEXT_DP = 13.5f
        const val VALUE_TEXT_DP = 16.0f
        const val SUMMARY_TEXT_DP = 12.5f
        const val TICK_TEXT_DP = 9.5f

        const val COLOR_TRACK = 0xFF282C2E.toInt()
        const val COLOR_BOX_BG = 0xFF0A0C0E.toInt()
        const val COLOR_BOX_BORDER = 0xFF4A4E54.toInt()
        const val COLOR_BLUE = 0xFF0068E8.toInt()
        const val COLOR_SILVER = 0xFFD0D4D8.toInt()
        const val COLOR_BASE_LINE = 0xFF8A929A.toInt()
        const val COLOR_ORANGE = 0xFFE07818.toInt()
        const val COLOR_RED = 0xFFD81C28.toInt()
        const val COLOR_WHITE = 0xFFD2D2D2.toInt()
        const val COLOR_PURE_WHITE = 0xFFFFFFFF.toInt()
        const val COLOR_MUTED = 0xFF8A929A.toInt()

        const val COLOR_LIGHT_TRACK = 0xFFCBD5E1.toInt()
        const val COLOR_LIGHT_BOX_BG = 0xFFF8FAFC.toInt()
        const val COLOR_LIGHT_BOX_BORDER = 0xFF94A3B8.toInt()
        const val COLOR_LIGHT_TEXT = 0xFF0F172A.toInt()
        const val COLOR_LIGHT_SILVER = 0xFF475569.toInt()
        const val COLOR_LIGHT_MUTED = 0xFF64748B.toInt()
        const val COLOR_LIGHT_BLUE = 0xFF2563EB.toInt()
        const val COLOR_LIGHT_ORANGE = 0xFFEA580C.toInt()

        const val LOW_PERF_METER_INTERVAL_MS = 150L
        const val S_SEGMENTS = 56
        const val S9_SEGMENT_INDEX = 26
        const val TX_SEGMENTS = 56
        const val TX_CELL_SEGMENTS = 28
        const val TX_BASE_TICKS = 5

        val S_TICKS = arrayOf(
            STick(0.06f, "1", isRed = false),
            STick(0.18f, "3", isRed = false),
            STick(0.30f, "5", isRed = false),
            STick(0.42f, "7", isRed = false),
            STick(120f / 255f, "9", isRed = false),
            STick(168f / 255f, "+20", isRed = true),
            STick(210f / 255f, "+40", isRed = true),
            STick(248f / 255f, "+60", isRed = true)
        )

        val TX_SPECS = arrayOf(
            TxMeterSpec(MeterId.POWER, "Po", useBlue = true),
            TxMeterSpec(MeterId.ALC, "ALC", useBlue = false),
            TxMeterSpec(MeterId.COMP, "CMP", useBlue = false),
            TxMeterSpec(MeterId.SWR, "SWR", useBlue = false),
            TxMeterSpec(MeterId.ID, "Id", useBlue = false),
            TxMeterSpec(MeterId.VD, "Vd", useBlue = true)
        )
    }
}
