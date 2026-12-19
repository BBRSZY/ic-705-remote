package com.ic705.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatSeekBar

/**
 * 细长圆角内嵌胶囊式 ICOM 电平滑块：
 * - 外槽：#0A0C0E 底 + 1dp #4A4E54 圆角边框；
 * - 进度条：上下左右内嵌 1.5dp 间隙的连续圆角胶囊条；
 * - 两段固定配色：前 6/10 (0%~60%) 为纯净蓝 #1474F0，后 4/10 (60%~100%) 为琥珀橙 #F06E0C，固定总宽裁切；
 * - 10 等分纤细竖刻度：未填充区 #3A3E44，填充区叠加淡半透明细线。
 * - 预分配 Paint / RectF / Path，onDraw() 零对象分配，兼容深/亮主题与 Adreno 506。
 */
class TickSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    private var isLightTheme: Boolean = false
    private val density = resources.displayMetrics.density

    private val bgFillPaint = Paint().apply {
        color = COLOR_DARK_BG
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_DARK_BORDER
        strokeWidth = density * 1f
        style = Paint.Style.STROKE
    }
    private val bluePaint = Paint().apply {
        color = COLOR_BLUE_SEGMENT
        style = Paint.Style.FILL
    }
    private val orangePaint = Paint().apply {
        color = COLOR_ORANGE_SEGMENT
        style = Paint.Style.FILL
    }
    private val tickEmptyPaint = Paint().apply {
        color = COLOR_DARK_TICK_EMPTY
        strokeWidth = density * 0.8f
        style = Paint.Style.STROKE
    }
    private val tickFilledPaint = Paint().apply {
        color = COLOR_TICK_FILLED_OVERLAY
        strokeWidth = density * 0.8f
        style = Paint.Style.STROKE
    }

    private val trackRect = RectF()
    private val capsuleRect = RectF()
    private val capsulePath = Path()

    fun setLightTheme(light: Boolean) {
        if (isLightTheme == light) return
        isLightTheme = light
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val top = paddingTop.toFloat()
        val bottom = (height - paddingBottom).toFloat()
        val w = right - left
        val h = bottom - top
        if (w <= 0f || h <= 0f) return

        val outerRadius = (h * 0.5f).coerceAtMost(density * 5f)
        bgFillPaint.color = if (isLightTheme) COLOR_LIGHT_BG else COLOR_DARK_BG
        borderPaint.color = if (isLightTheme) COLOR_LIGHT_BORDER else COLOR_DARK_BORDER
        tickEmptyPaint.color = if (isLightTheme) COLOR_LIGHT_TICK_EMPTY else COLOR_DARK_TICK_EMPTY

        // 1. 细长圆角黑底外槽
        trackRect.set(left + 0.5f, top + 0.5f, right - 0.5f, bottom - 0.5f)
        canvas.drawRoundRect(trackRect, outerRadius, outerRadius, bgFillPaint)

        // 2. 内嵌连续圆角胶囊进度条（上下左右留 1.75dp 间隙）
        val inset = density * 1.75f
        val innerLeft = left + inset
        val innerRight = right - inset
        val innerTop = top + inset
        val innerBottom = bottom - inset
        val innerW = innerRight - innerLeft
        val innerH = innerBottom - innerTop

        if (innerW > 0f && innerH > 0f) {
            val maxVal = max.coerceAtLeast(1)
            val ratio = (progress.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            val fillRight = innerLeft + innerW * ratio
            val splitX = innerLeft + innerW * 0.6f
            val innerRadius = innerH * 0.5f

            if (fillRight > innerLeft + 1f) {
                capsuleRect.set(innerLeft, innerTop, fillRight, innerBottom)
                capsulePath.reset()
                capsulePath.addRoundRect(capsuleRect, innerRadius, innerRadius, Path.Direction.CW)

                val saveCount = canvas.save()
                canvas.clipPath(capsulePath)
                canvas.drawRect(innerLeft, innerTop, splitX, innerBottom, bluePaint)
                if (fillRight > splitX) {
                    canvas.drawRect(splitX, innerTop, innerRight, innerBottom, orangePaint)
                }
                canvas.restoreToCount(saveCount)
            }

            // 3. 10 等分纤细柔和竖刻度线
            val tickTop = innerTop + density * 0.5f
            val tickBottom = innerBottom - density * 0.5f
            if (tickBottom > tickTop) {
                for (i in 1 until SEGMENTS) {
                    val x = innerLeft + innerW * (i / SEGMENTS.toFloat())
                    val paint = if (x <= fillRight) tickFilledPaint else tickEmptyPaint
                    canvas.drawLine(x, tickTop, x, tickBottom, paint)
                }
            }
        }

        // 4. 外槽 1dp 细边框
        canvas.drawRoundRect(trackRect, outerRadius, outerRadius, borderPaint)
    }

    private companion object {
        const val SEGMENTS = 10
        const val COLOR_DARK_BG = 0xFF0A0C0E.toInt()
        const val COLOR_DARK_BORDER = 0xFF4A4E54.toInt()
        const val COLOR_DARK_TICK_EMPTY = 0xFF3A3E44.toInt()
        const val COLOR_TICK_FILLED_OVERLAY = 0x44FFFFFF

        const val COLOR_LIGHT_BG = 0xFFE2E8F0.toInt()
        const val COLOR_LIGHT_BORDER = 0xFF94A3B8.toInt()
        const val COLOR_LIGHT_TICK_EMPTY = 0xFF94A3B8.toInt()

        const val COLOR_BLUE_SEGMENT = 0xFF1474F0.toInt()
        const val COLOR_ORANGE_SEGMENT = 0xFFF06E0C.toInt()
    }
}
