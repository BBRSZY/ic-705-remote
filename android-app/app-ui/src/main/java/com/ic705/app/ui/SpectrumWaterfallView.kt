package com.ic705.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import com.ic705.app.R
import com.ic705.app.ScopeFpsOption
import com.ic705.app.SpectrumPeakSummary
import com.ic705.protocol.scope.ScopeMode
import com.ic705.protocol.scope.ScopeSweep
import kotlin.math.roundToInt

/**
 * 原生 Canvas 实时频谱 + 滚动瀑布图控件。
 *
 * 上半区（45%）画实时频谱曲线与中心/调谐指示线；
 * 下半区（55%）用环形行缓存 Bitmap 向下滚动瀑布图，零分配绘制以适配 Android 7.1.2 硬件。
 */
class SpectrumWaterfallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onTuneFrequency: ((Long) -> Unit)? = null

    private var currentSweep: ScopeSweep? = null
    private var tunedHz: Long = 0L

    private val density = resources.displayMetrics.density
    private val textScale: Float = readFloatDimen(R.dimen.ic705_meter_text_scale, 1.0f).coerceIn(0.8f, 1.8f)

    private val bgPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        color = Color.parseColor("#FF4A4E54")
        strokeWidth = density * 1f
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#FF303438")
        strokeWidth = density * 0.8f
        style = Paint.Style.STROKE
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF2EE070")
        strokeWidth = density * 1.4f
        style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerPaint = Paint().apply {
        color = Color.parseColor("#CCFF5252")
        strokeWidth = density * 1.2f
        style = Paint.Style.STROKE
    }
    private val modeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF2EE070")
        textSize = density * 10f * textScale
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = density * 10f * textScale
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF64748B")
        textSize = density * 13f * textScale
        textAlign = Paint.Align.CENTER
    }
    private val bitmapPaint = Paint().apply {
        isFilterBitmap = true
    }

    private val spectrumPath = Path()
    private val fillPath = Path()
    private val waterfallDst = RectF()

    // 预分配 Peak 倒三角与顶标绘制对象，确保 onDraw() 零高频分配
    private val peakTrianglePath = Path()
    private val peakMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFC83D")
        style = Paint.Style.FILL
    }
    private val peakLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFE082")
        textSize = density * 8.5f * textScale
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val thresholdLinePaint = Paint().apply {
        color = Color.parseColor("#AAFFC83D")
        strokeWidth = density * 1.0f
        style = Paint.Style.STROKE
    }
    private val peakFreqs = LongArray(MAX_DRAW_PEAKS)
    private val peakAmps = IntArray(MAX_DRAW_PEAKS)
    private var peakCount = 0
    private var thresholdLineVisible = false
    private var thresholdNoiseFloor = 0
    private var thresholdDelta = 35
    private val peakLabelBuffer = StringBuilder(16)

    private var waterfallWidth = ScopeSweep.IC705_POINTS
    private val waterfallHeight = 96
    private var waterfallPixels = IntArray(waterfallWidth * waterfallHeight)
    private var waterfallBitmap = Bitmap.createBitmap(waterfallWidth, waterfallHeight, Bitmap.Config.ARGB_8888)

    private val palette = IntArray(ScopeSweep.WAVEFORM_MAX + 1) { amp ->
        colorForAmplitude(amp / ScopeSweep.WAVEFORM_MAX.toFloat())
    }

    private val renderThrottle = SpectrumRenderThrottle()
    private var pendingInvalidate = false
    private val deferredInvalidate = Runnable {
        pendingInvalidate = false
        renderThrottle.markDrawn(android.os.SystemClock.uptimeMillis())
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun setPerformanceConfig(lowPerf: Boolean, fps: Int) {
        val filterChanged = renderThrottle.configure(lowPerf, fps)
        bitmapPaint.isFilterBitmap = !lowPerf
        if (filterChanged && visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun updateSweep(sweep: ScopeSweep, currentFreqHz: Long) {
        val now = android.os.SystemClock.uptimeMillis()
        val decision = renderThrottle.onSweep(
            visible = visibility == VISIBLE && isAttachedToWindow,
            nowMs = now
        )
        if (!decision.accepted) return
        currentSweep = sweep
        tunedHz = currentFreqHz
        if (!sweep.outOfRange && sweep.pointCount > 1 && decision.shouldPushWaterfallRow) {
            pushWaterfallRow(sweep)
        }
        if (decision.shouldInvalidateNow) {
            removeCallbacks(deferredInvalidate)
            pendingInvalidate = false
            invalidate()
        } else if (!pendingInvalidate && decision.delayMs > 0L) {
            pendingInvalidate = true
            postDelayed(deferredInvalidate, decision.delayMs)
        }
    }

    fun updateTunedFrequency(hz: Long) {
        if (tunedHz == hz) return
        tunedHz = hz
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun updatePeaks(peaks: List<SpectrumPeakSummary>) {
        val nextCount = minOf(peaks.size, MAX_DRAW_PEAKS)
        var changed = nextCount != peakCount
        for (i in 0 until nextCount) {
            val p = peaks[i]
            if (!changed && (peakFreqs[i] != p.frequencyHz || peakAmps[i] != p.rawAmplitude)) {
                changed = true
            }
            peakFreqs[i] = p.frequencyHz
            peakAmps[i] = p.rawAmplitude
        }
        peakCount = nextCount
        if (changed && visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun updateThresholdLine(noiseFloor: Int, delta: Int, visible: Boolean) {
        if (thresholdNoiseFloor == noiseFloor &&
            thresholdDelta == delta &&
            thresholdLineVisible == visible
        ) {
            return
        }
        thresholdNoiseFloor = noiseFloor
        thresholdDelta = delta
        thresholdLineVisible = visible
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
        }
    }

    fun clear() {
        removeCallbacks(deferredInvalidate)
        pendingInvalidate = false
        renderThrottle.reset()
        currentSweep = null
        peakCount = 0
        waterfallPixels.fill(Color.BLACK)
        waterfallBitmap.setPixels(waterfallPixels, 0, waterfallWidth, 0, 0, waterfallWidth, waterfallHeight)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(deferredInvalidate)
        pendingInvalidate = false
        super.onDetachedFromWindow()
    }

    private fun pushWaterfallRow(sweep: ScopeSweep) {
        val count = sweep.pointCount
        if (count != waterfallWidth && count > 1) {
            waterfallWidth = count
            waterfallPixels = IntArray(waterfallWidth * waterfallHeight)
            waterfallBitmap.recycle()
            waterfallBitmap = Bitmap.createBitmap(waterfallWidth, waterfallHeight, Bitmap.Config.ARGB_8888)
        }
        // 整块向下平移 1 行，第 0 行写入最新扫频像素
        System.arraycopy(
            waterfallPixels,
            0,
            waterfallPixels,
            waterfallWidth,
            waterfallWidth * (waterfallHeight - 1)
        )
        for (x in 0 until waterfallWidth) {
            val raw = (sweep.amplitudes[x].toInt() and 0xFF).coerceIn(0, ScopeSweep.WAVEFORM_MAX)
            waterfallPixels[x] = palette[raw]
        }
        waterfallBitmap.setPixels(waterfallPixels, 0, waterfallWidth, 0, 0, waterfallWidth, waterfallHeight)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val specHeight = h * SPECTRUM_HEIGHT_RATIO
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, specHeight,
            Color.parseColor("#552EE070"),
            Color.parseColor("#082EE070"),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val specBottom = h * SPECTRUM_HEIGHT_RATIO
        // 背景网格
        for (i in 1..3) {
            val y = specBottom * i / 4f
            canvas.drawLine(0f, y, w, y, gridPaint)
        }
        for (i in 1..3) {
            val x = w * i / 4f
            canvas.drawLine(x, 0f, x, specBottom, gridPaint)
        }
        canvas.drawLine(0f, specBottom, w, specBottom, gridPaint)

        val sweep = currentSweep
        if (sweep == null) {
            canvas.drawText("等待频谱扫频数据…", w / 2f, specBottom * 0.6f, emptyPaint)
            canvas.drawRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, borderPaint)
            return
        }

        // 瀑布图区域
        waterfallDst.set(0f, specBottom + density, w, h)
        canvas.drawBitmap(waterfallBitmap, null, waterfallDst, bitmapPaint)

        // 频谱波形
        if (sweep.outOfRange) {
            canvas.drawText("频谱超出当前段范围", w / 2f, specBottom * 0.55f, emptyPaint)
        } else if (sweep.pointCount > 1) {
            val n = sweep.pointCount
            val topPad = density * 14f * textScale
            val drawH = (specBottom - topPad - density * 2f).coerceAtLeast(10f)
            spectrumPath.reset()
            fillPath.reset()
            for (i in 0 until n) {
                val x = w * i / (n - 1)
                val y = specBottom - sweep.normalized(i) * drawH
                if (i == 0) {
                    spectrumPath.moveTo(x, y)
                    fillPath.moveTo(x, specBottom)
                    fillPath.lineTo(x, y)
                } else {
                    spectrumPath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(w, specBottom)
            fillPath.close()
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(spectrumPath, linePaint)
        }

        // 当前调谐频率线
        if (tunedHz in sweep.lowHz..sweep.highHz && sweep.highHz > sweep.lowHz) {
            val ratio = (tunedHz - sweep.lowHz).toDouble() / (sweep.highHz - sweep.lowHz).toDouble()
            val markerX = (ratio * w).toFloat().coerceIn(0f, w)
            canvas.drawLine(markerX, 0f, markerX, h, markerPaint)
        }

        // 寻峰/哨兵水平门限线（noiseFloor + thresholdDelta 对应高度，零对象分配）
        if (thresholdLineVisible && !sweep.outOfRange && sweep.pointCount > 1) {
            val topPad = density * 14f * textScale
            val drawH = (specBottom - topPad - density * 2f).coerceAtLeast(10f)
            val triggerLevel = (thresholdNoiseFloor + thresholdDelta).coerceIn(0, ScopeSweep.WAVEFORM_MAX)
            val norm = triggerLevel / ScopeSweep.WAVEFORM_MAX.toFloat()
            val thresholdY = (specBottom - norm * drawH).coerceIn(topPad, specBottom)
            canvas.drawLine(0f, thresholdY, w, thresholdY, thresholdLinePaint)
        }

        // Peak 倒三角 + 顶标频点（零高频对象分配）
        if (!sweep.outOfRange && peakCount > 0 && sweep.highHz > sweep.lowHz) {
            val topPad = density * 14f * textScale
            val drawH = (specBottom - topPad - density * 2f).coerceAtLeast(10f)
            val triHalfW = density * 3.5f
            val triH = density * 5f
            val spanD = (sweep.highHz - sweep.lowHz).toDouble()
            val minLabelY = topPad + density * 2f
            for (i in 0 until peakCount) {
                val pHz = peakFreqs[i]
                if (pHz !in sweep.lowHz..sweep.highHz) continue
                val px = (((pHz - sweep.lowHz).toDouble() / spanD) * w).toFloat().coerceIn(triHalfW, w - triHalfW)
                val normAmp = (peakAmps[i].coerceIn(0, ScopeSweep.WAVEFORM_MAX)) / ScopeSweep.WAVEFORM_MAX.toFloat()
                val tipY = (specBottom - normAmp * drawH - density * 2f).coerceAtLeast(minLabelY)
                peakTrianglePath.reset()
                peakTrianglePath.moveTo(px, tipY)
                peakTrianglePath.lineTo(px - triHalfW, tipY - triH)
                peakTrianglePath.lineTo(px + triHalfW, tipY - triH)
                peakTrianglePath.close()
                canvas.drawPath(peakTrianglePath, peakMarkerPaint)

                if (i < 3) {
                    formatPeakShortMhzNoAlloc(pHz, peakLabelBuffer)
                    val textX = px.coerceIn(density * 20f, w - density * 20f)
                    val textY = (tipY - triH - density * 2f).coerceAtLeast(minLabelY)
                    canvas.drawText(peakLabelBuffer, 0, peakLabelBuffer.length, textX, textY, peakLabelPaint)
                }
            }
        }

        // 顶部边界标注：左上角模式(CTR/FIX/SCR-F/SCR-C) + 中心频率(白)，右上角 SPAN ±50k
        val pad = density * 5f
        val textY = density * 11f * textScale
        val modeLabel = sweep.mode.shortLabel
        modeLabelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(modeLabel, pad, textY, modeLabelPaint)

        val modeW = modeLabelPaint.measureText(modeLabel)
        val centerHz = (sweep.lowHz + sweep.highHz) / 2L
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(" ${formatShortMhz(centerHz)}", pad + modeW, textY, labelPaint)

        val halfSpanKhz = ((sweep.highHz - sweep.lowHz) / 2000L).coerceAtLeast(1L)
        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("SPAN ±${halfSpanKhz}k", w - pad, textY, labelPaint)

        // 1dp #4A4E54 外框
        canvas.drawRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, borderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val sweep = currentSweep ?: return super.onTouchEvent(event)
        if (sweep.highHz <= sweep.lowHz || width <= 0) return super.onTouchEvent(event)
        if (event.action == MotionEvent.ACTION_UP) {
            val ratio = (event.x / width.toFloat()).coerceIn(0f, 1f)
            val targetHz = sweep.lowHz + ((sweep.highHz - sweep.lowHz) * ratio.toDouble()).roundToInt()
            // 按 100 Hz 对齐更符合手动点频手感
            val snapped = (targetHz / 100L) * 100L
            onTuneFrequency?.invoke(snapped)
            performClick()
            return true
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun formatShortMhz(hz: Long): String {
        val mhz = hz / 1_000_000.0
        return String.format("%.3f", mhz)
    }

    private fun readFloatDimen(resId: Int, fallback: Float): Float = try {
        val out = TypedValue()
        resources.getValue(resId, out, true)
        out.float
    } catch (_: Throwable) {
        fallback
    }

    private fun formatPeakShortMhzNoAlloc(hz: Long, out: StringBuilder) {
        out.setLength(0)
        val khzTotal = (hz + 500L) / 1_000L
        val mhz = khzTotal / 1_000L
        val khz = khzTotal % 1_000L
        out.append(mhz).append('.')
        if (khz < 100L) out.append('0')
        if (khz < 10L) out.append('0')
        out.append(khz)
    }

    companion object {
        private const val SPECTRUM_HEIGHT_RATIO = 0.44f
        private const val MAX_DRAW_PEAKS = 5

        fun intervalMsForFps(fps: Int): Long = ScopeFpsOption.fromFps(fps).intervalMs

        private fun colorForAmplitude(norm: Float): Int {
            val v = norm.coerceIn(0f, 1f)
            return when {
                v < 0.25f -> {
                    val t = v / 0.25f
                    Color.rgb(7, (13 + t * 40).toInt(), (32 + t * 140).toInt())
                }
                v < 0.50f -> {
                    val t = (v - 0.25f) / 0.25f
                    Color.rgb(0, (53 + t * 185).toInt(), (172 + t * 60).toInt())
                }
                v < 0.75f -> {
                    val t = (v - 0.50f) / 0.25f
                    Color.rgb((t * 250).toInt(), 238, (232 - t * 200).toInt())
                }
                else -> {
                    val t = (v - 0.75f) / 0.25f
                    Color.rgb(255, (238 - t * 195).toInt(), 24)
                }
            }
        }
    }
}
