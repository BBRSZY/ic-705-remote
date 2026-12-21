package com.ic705.app.ui.quick

import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.ic705.app.R
import com.ic705.app.ThemeHelper
import kotlin.math.roundToInt

/**
 * 快捷模块公共样式与文字适配工具（包内私有）。
 *
 * 纯软件渲染规范（DSJ-HECH1A1 640x960 / Adreno 506）：
 * - 背景只用 `@drawable/...`/`@color/...`，经 ThemeHelper 打 tag 去重写入；文字颜色只用 `@color/...`；
 * - 代码创建的按钮去掉 Button 默认 4dp 左右与 5.6dp 上下内边距、关闭 AllCaps，改为资源字号，
 *   确保 640px 宽卡片内 3~4 等分按钮单行不截断；
 * - 严禁 layoutAnimation / animateLayoutChanges / elevation（阴影），显隐只切 GONE/VISIBLE。
 */
internal object QuickModuleStyle {

    /** 卡片可用宽度 dp：640px / density 1.0 − 主界面外边距 2×8 − 卡片左右内边距 2×10。 */
    const val CARD_CONTENT_WIDTH_DP = 604f

    /** 按钮间距 = @dimen/ic705_row_gap。 */
    const val ROW_GAP_DP = 4f

    /** 按钮最小水平内边距 dp（与 XML 的 1~2dp 对齐，略取大值偏保守）。 */
    private const val BTN_H_PADDING_DP = 2f

    /** 文字宽度估算容差 dp：覆盖圆角字宽与真实排版 ±1px 的误差。 */
    private const val OVERFLOW_TOLERANCE_DP = 2f

    /** 估算缓存上限，避免长会话堆积。 */
    private const val WIDTH_CACHE_LIMIT = 192

    private val widthCache = HashMap<String, Float>()

    /** 自定义初始化标记（复用工程既有只读 tag id 的“非主题色”任意槽位，不新增 tag id）。 */
    private val TAG_INIT = R.id.tag_bg_res

    /** 主题标记：背景选色表的最终来源，用于跳过重复 setBackgroundResource。 */
    private val TAG_BG_OWNER = R.id.tag_bg_res

    private const val INITIALIZED = true

    /** 一次性完成紧凑样式初始化，之后只替换文案。 */
    fun styleCompactButton(button: Button, @StringRes labelRes: Int) {
        if (button.getTag(TAG_INIT) != INITIALIZED) {
            button.setTag(TAG_INIT, INITIALIZED)
            button.gravity = Gravity.CENTER
            button.minWidth = 0
            button.minimumWidth = 0
            button.minHeight = 0
            button.minimumHeight = 0
            button.includeFontPadding = false
            button.maxLines = 1
            button.isSingleLine = true
            button.ellipsize = TextUtils.TruncateAt.END
            button.isAllCaps = false
            button.typeface = Typeface.create(button.typeface, Typeface.BOLD)
            button.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                button.resources.getDimension(R.dimen.ic705_quick_btn_text_size)
            )
        }
        setText(button, labelRes)
    }

    /**
     * 运行态底色：与 [ThemeHelper.styleToggleButton] 相同的选色表，先比对最近一次应用的背景资源，
     * 命中则直接返回（零 setBackgroundResource、零 drawable 解析）；首次调用必然按当前主题应用一次。
     */
    fun styleActiveButton(button: Button, active: Boolean, isLightTheme: Boolean) {
        val bg = when {
            active && isLightTheme -> R.drawable.bg_light_tile_active
            active -> R.drawable.bg_btn_icom_blue
            isLightTheme -> R.drawable.bg_light_btn_normal
            else -> R.drawable.bg_btn_icom_dark
        }
        val textColor = when {
            active -> R.color.ic705_text_primary
            isLightTheme -> R.color.ic705_light_text_primary
            else -> R.color.ic705_text_primary
        }
        val applied: Any? = button.getTag(TAG_BG_OWNER)
        if (applied == bg) return
        ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
        ThemeHelper.applyTextColorIfChanged(button, textColor)
        button.setTag(TAG_BG_OWNER, bg)
    }

    fun setText(view: TextView, text: String) = ThemeHelper.applyTextIfChanged(view, text)

    fun setText(view: TextView, @StringRes textRes: Int) = setText(view, view.context.getString(textRes))

    fun setText(view: TextView, textRes: Int, vararg args: Any) =
        setText(view, view.context.getString(textRes, *args))

    fun setVisibility(view: View, visible: Boolean) =
        ThemeHelper.applyVisibilityIfChanged(view, if (visible) View.VISIBLE else View.GONE)

    fun setTextColorRes(view: TextView, @ColorRes colorRes: Int) =
        ThemeHelper.applyTextColorIfChanged(view, colorRes)

    /** 卡片容器底色与顶部分割线按主题切换（经 tag 去重，零冗余重绘）。 */
    fun applyCardChrome(card: View, divider: View, isLightTheme: Boolean) {
        ThemeHelper.applyBackgroundResourceIfChanged(
            card,
            if (isLightTheme) R.color.ic705_light_display_bg else R.color.ic705_display_black
        )
        ThemeHelper.applyBackgroundResourceIfChanged(
            divider,
            if (isLightTheme) R.color.ic705_light_card_border else R.color.ic705_divider_metal
        )
    }

    /** 内嵌 LCD 状态槽背景按主题切换（经 tag 去重）。 */
    fun applyLcdSlotBackground(slotView: View, isLightTheme: Boolean) {
        ThemeHelper.applyBackgroundResourceIfChanged(
            slotView,
            if (isLightTheme) R.drawable.bg_light_quick_lcd_slot else R.drawable.bg_quick_lcd_slot
        )
    }

    /** 纯文字触控键样式：100% 复用主界面旧功能键（bg_tile_glass / bg_tile_cyan_active）及亮色同款。 */
    fun styleActionKey(
        container: View,
        label: TextView,
        active: Boolean,
        isLightTheme: Boolean,
        recordAccent: Boolean = false
    ) {
        val bg = when {
            recordAccent && active && isLightTheme -> R.drawable.bg_light_quick_btn_record_active
            recordAccent && active -> R.drawable.bg_quick_btn_record_active
            active && isLightTheme -> R.drawable.bg_light_tile_active
            active -> R.drawable.bg_tile_cyan_active
            isLightTheme -> R.drawable.bg_light_tile_glass
            else -> R.drawable.bg_tile_glass
        }
        val textColor = when {
            recordAccent && active && isLightTheme -> R.color.ic705_danger
            recordAccent && active -> R.color.ic705_text_primary
            active && isLightTheme -> R.color.ic705_text_primary
            active -> R.color.ic705_tile_cyan
            isLightTheme -> R.color.ic705_light_text_primary
            else -> R.color.ic705_text_primary
        }
        ThemeHelper.applyBackgroundResourceIfChanged(container, bg)
        ThemeHelper.applyTextColorIfChanged(label, textColor)
    }

    /** 按主题为单色矢量图标着色（使用 tag_text_color_res 去重，绝不写 tag=0）。 */
    fun setIconTintRes(icon: ImageView, @ColorRes colorRes: Int) {
        if (icon.getTag(R.id.tag_text_color_res) == colorRes) return
        icon.setTag(R.id.tag_text_color_res, colorRes)
        icon.setColorFilter(ContextCompat.getColor(icon.context, colorRes))
    }

    /** 更新 3dp 轻量进度轨道填充比例（0..100，无动画，仅值变化时调整 weight）。 */
    fun setProgressTrack(
        trackBg: View,
        fillView: View,
        restView: View,
        percent: Int,
        @ColorRes fillColorRes: Int,
        isLightTheme: Boolean
    ) {
        ThemeHelper.applyBackgroundResourceIfChanged(
            trackBg,
            if (isLightTheme) R.color.ic705_light_quick_track_bg else R.color.ic705_quick_track_bg
        )
        ThemeHelper.applyBackgroundResourceIfChanged(fillView, fillColorRes)
        val clamped = percent.coerceIn(0, 100)
        val fillLp = fillView.layoutParams as? LinearLayout.LayoutParams ?: return
        val restLp = restView.layoutParams as? LinearLayout.LayoutParams ?: return
        val targetFill = clamped.toFloat()
        val targetRest = (100 - clamped).toFloat()
        if (fillLp.weight != targetFill || restLp.weight != targetRest) {
            fillLp.weight = targetFill
            restLp.weight = targetRest
            fillView.layoutParams = fillLp
            restView.layoutParams = restLp
        }
    }

    /** 主题化弱化文字色（浅色下用高对比次级灰，避免强光下发淡）。 */
    fun setWeakTextColor(view: TextView, isLightTheme: Boolean) =
        setTextColorRes(view, if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_muted)

    /** `null` 兜底：ThemeHelper.applyTextIfChanged 对 null 会 NPE。 */
    fun nonNull(text: String?): String = text ?: ""

    /** 去首尾空白，空串即空态。 */
    fun clean(text: String?): String = text?.trim().orEmpty()

    /**
     * 估算 [text] 以 [view] 当前 TextSize/BOLD 排版后的宽度（dp）。
     *
     * 优先 Paint.measureText；若返回 0/非法（特定反射实现），退回按字符类别估宽：
     * 中日韩/全角 1.0em，空格 0.3em，`∂` 0.72em，大写/数字 0.62~0.68em，其余 0.55em。
     */
    fun estimateTextWidthDp(view: TextView, text: String): Float {
        if (text.isEmpty()) return 0f
        val key = view.textSize.roundToInt().toString() + '|' + text
        widthCache[key]?.let { return it }
        var widthPx = 0f
        runCatching {
            val paint = TextPaint().apply {
                typeface = Typeface.DEFAULT_BOLD
                textSize = view.textSize
            }
            widthPx = paint.measureText(text)
        }
        if (!(widthPx > 0f) || widthPx.isNaN() || widthPx.isInfinite()) {
            widthPx = emEstimate(text) * view.textSize
        }
        val widthDp = widthPx / view.resources.displayMetrics.density
        if (widthCache.size >= WIDTH_CACHE_LIMIT) widthCache.clear()
        widthCache[key] = widthDp
        return widthDp
    }

    /** [text] 在 [weights] 等分行内是否可单行完整显示（任一列放不下即返回 false）。 */
    fun fitsInRow(view: TextView, text: String, weights: FloatArray): Boolean {
        if (weights.isEmpty()) return true
        val available = CARD_CONTENT_WIDTH_DP - (weights.size - 1) * ROW_GAP_DP
        val total = weights.sum()
        val textWidth = estimateTextWidthDp(view, text)
        for (weight in weights) {
            val slotWidth = available * (weight / total) - 2f * BTN_H_PADDING_DP
            if (textWidth > slotWidth + OVERFLOW_TOLERANCE_DP) return false
        }
        return true
    }

    private fun emEstimate(text: String): Float {
        var em = 0f
        for (ch in text) {
            em += when {
                ch == ' ' -> 0.30f
                ch == '∂' -> 0.72f
                ch in 'A'..'Z' -> 0.68f
                ch in 'a'..'z' -> 0.58f
                ch in '0'..'9' -> 0.62f
                else -> if (ch.code >= 0x2E80) 1.0f else 0.55f
            }
        }
        return em
    }
}
