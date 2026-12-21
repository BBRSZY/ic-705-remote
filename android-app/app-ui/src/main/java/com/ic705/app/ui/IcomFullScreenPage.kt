package com.ic705.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.ic705.app.R
import com.ic705.app.RadioSessionCoordinator
import com.ic705.app.ThemeHelper
import com.ic705.app.edition.EditionProfileProvider
import com.ic705.hardware.PttKeyEvent
import com.ic705.hardware.PttKeyPath

/**
 * F1 / F2 / F3 共用全屏 ICOM 原厂固件风窗口底座：
 * - 边缘贴齐 MATCH_PARENT × MATCH_PARENT，无默认标题栏、无四周留白与圆角外框、无动画；
 * - 严格引用 @color/... 背景资源，零高斯模糊、零阴影，兼容 DSJ-HECH1A1 hardwareAccelerated="false"；
 * - 转发非返回键物理按键事件给 RadioSessionCoordinator，确保全屏子页内按实体 PTT 仍可立即急停/发话。
 */
object IcomFullScreenPage {

    fun createDialog(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean,
        title: String,
        bodyView: View
    ): Dialog {
        val themeRes = if (isLightTheme) {
            R.style.Theme_Ic705_Light_FullScreenDialog
        } else {
            R.style.Theme_Ic705_FullScreenDialog
        }

        val layoutPolicy = EditionProfileProvider.create().layoutPolicy
        var rootContainer: View? = null
        val dialog = object : Dialog(activity, themeRes) {
            override fun onStart() {
                super.onStart()
                window?.apply {
                    setBackgroundDrawableResource(
                        if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
                    )
                    decorView.setPadding(0, 0, 0, 0)
                    setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setWindowAnimations(0)
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                }
                rootContainer?.let { root ->
                    layoutPolicy.applyDialogWindowInsets(this, root, isLightTheme)
                }
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode != KeyEvent.KEYCODE_BACK &&
                    (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
                ) {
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
        }
        // 严格在 setContentView 之前声明无标题栏特性，避免 show()->onCreate() 时已添加 DecorView 触发 AndroidRuntimeException
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val res = activity.resources
        val density = res.displayMetrics.density
        val titleTextPx = res.getDimension(R.dimen.ic705_title_text_size)
        val footerHeightPx = res.getDimensionPixelSize(R.dimen.ic705_menu_footer_height)
        val backBtnWidthPx = res.getDimensionPixelSize(R.dimen.ic705_menu_back_btn_width)
        val backBtnHeightPx = res.getDimensionPixelSize(R.dimen.ic705_menu_back_btn_height)
        val backIconSizePx = res.getDimensionPixelSize(R.dimen.ic705_menu_back_icon_size)
        val dividerHeightPx = density.toInt().coerceAtLeast(1)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
            layoutTransition = null
        }

        // 顶部居中标题栏（与功能菜单 / 连接设置 100% 统一，无右上角旧式关闭按钮）
        val headerBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(
                if (isLightTheme) R.drawable.bg_light_header_bar else R.color.ic705_menu_header_bg
            )
            setPadding(
                (12 * density).toInt(),
                (10 * density).toInt(),
                (12 * density).toInt(),
                (10 * density).toInt()
            )
            layoutTransition = null
        }

        val titleView = TextView(activity).apply {
            text = title
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, titleTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
                )
            )
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        headerBar.addView(
            titleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val topDivider = View(activity).apply {
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_card_border else R.color.ic705_menu_tile_border_outer
            )
        }

        val bottomDivider = View(activity).apply {
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_card_border else R.color.ic705_menu_tile_border_outer
            )
        }

        // 统一底栏（100% 对齐功能菜单 / 连接设置：bodycam 68dp / generic 66dp + 右下角大号 ↩ 返回键）
        val footerBar = FrameLayout(activity).apply {
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_bar_sub else R.color.ic705_menu_footer_bg
            )
            setPadding(
                (12 * density).toInt(),
                (8 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt()
            )
            layoutTransition = null
        }

        val backButton = FrameLayout(activity).apply {
            setBackgroundResource(
                if (isLightTheme) R.drawable.bg_light_icom_menu_back_btn else R.drawable.bg_icom_menu_back_btn
            )
            isClickable = true
            isFocusable = true
            contentDescription = activity.getString(R.string.icom_menu_back_cd)
            setOnClickListener { dialog.dismiss() }
        }

        val backIcon = ImageView(activity).apply {
            setImageResource(R.drawable.ic_icom_menu_back)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = null
            if (isLightTheme) {
                setColorFilter(ContextCompat.getColor(activity, R.color.ic705_light_text_primary))
            }
        }
        backButton.addView(
            backIcon,
            FrameLayout.LayoutParams(backIconSizePx, backIconSizePx, Gravity.CENTER)
        )
        footerBar.addView(
            backButton,
            FrameLayout.LayoutParams(
                backBtnWidthPx,
                backBtnHeightPx,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )

        root.addView(
            headerBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            topDivider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dividerHeightPx)
        )
        root.addView(
            bodyView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(
            bottomDivider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dividerHeightPx)
        )
        root.addView(
            footerBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                footerHeightPx
            )
        )

        rootContainer = root
        dialog.setContentView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return dialog
    }

    /** 暗金属斜角按钮（#2C3034→#181A1C + #4A4E54 边）。 */
    fun styleDarkMetalButton(button: Button, isLightTheme: Boolean) {
        val bg = if (isLightTheme) R.drawable.bg_light_btn_normal else R.drawable.bg_btn_icom_dark
        val tc = if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
        ThemeHelper.applyTextColorIfChanged(button, tc)
    }

    /** 金属蓝选中态按钮（#305070→#183858 + #58A0C8 边）。 */
    fun styleBlueSelectButton(button: Button, selected: Boolean, isLightTheme: Boolean) {
        if (selected) {
            val bg = if (isLightTheme) R.drawable.bg_light_tile_active else R.drawable.bg_btn_icom_blue
            ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
            ThemeHelper.applyTextColorIfChanged(button, R.color.ic705_text_primary)
        } else {
            styleDarkMetalButton(button, isLightTheme)
        }
    }

    /** 暗青激活态按钮（#14363A + #30C8C8 青绿边框）。 */
    fun styleCyanActionButton(button: Button, active: Boolean, isLightTheme: Boolean) {
        if (active) {
            val bg = if (isLightTheme) R.drawable.bg_light_btn_cyan_outline else R.drawable.bg_tile_cyan_active
            val tc = if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_text_primary
            ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
            ThemeHelper.applyTextColorIfChanged(button, tc)
        } else {
            styleDarkMetalButton(button, isLightTheme)
        }
    }

    /** 暗金属底 + #E81020 亮红边框按钮（如 F3「立即停止」）。 */
    fun styleRedOutlineButton(button: Button, isLightTheme: Boolean) {
        val bg = if (isLightTheme) R.drawable.bg_light_btn_red_outline else R.drawable.bg_btn_icom_red_outline
        val tc = if (isLightTheme) R.color.ic705_danger else R.color.ic705_text_primary
        ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
        ThemeHelper.applyTextColorIfChanged(button, tc)
    }

    /** 常驻暗红底 #30080C + #E81020 红框录音按钮（如 F2「开始录音/停止录音」）。 */
    fun styleRecordRedButton(button: Button, isLightTheme: Boolean) {
        val bg = if (isLightTheme) R.drawable.bg_light_btn_record_red else R.drawable.bg_btn_record_red
        val tc = if (isLightTheme) R.color.ic705_danger else R.color.ic705_text_primary
        ThemeHelper.applyBackgroundResourceIfChanged(button, bg)
        ThemeHelper.applyTextColorIfChanged(button, tc)
    }

    fun buildDivider(context: Context, isLightTheme: Boolean): View {
        val hPx = context.resources.displayMetrics.density.toInt().coerceAtLeast(1)
        return View(context).apply {
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_card_border else R.color.ic705_card_border
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                hPx
            )
        }
    }
}

/**
 * ICOM SET 菜单风格高对比方形勾选框（纯 Canvas 绘制，onDraw 零分配，防 7.1.2 系统 CheckBox 着色异常）。
 */
class IcomCheckBoxView(context: Context) : View(context) {

    var checked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var highlightedRow: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var isLightTheme: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val boxRect = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val boxSize = 20f * density
        val left = (width - boxSize) / 2f
        val top = (height - boxSize) / 2f
        boxRect.set(left, top, left + boxSize, top + boxSize)
        val radius = 3f * density

        if (checked) {
            fillPaint.color = when {
                highlightedRow -> Color.parseColor("#102232")
                isLightTheme -> Color.parseColor("#2E5C9A")
                else -> Color.parseColor("#58A0C8")
            }
            checkPaint.color = when {
                highlightedRow -> Color.parseColor("#58A0C8")
                isLightTheme -> Color.WHITE
                else -> Color.parseColor("#0B1520")
            }
            canvas.drawRoundRect(boxRect, radius, radius, fillPaint)
            val x1 = left + boxSize * 0.23f
            val y1 = top + boxSize * 0.53f
            val x2 = left + boxSize * 0.43f
            val y2 = top + boxSize * 0.74f
            val x3 = left + boxSize * 0.78f
            val y3 = top + boxSize * 0.30f
            canvas.drawLine(x1, y1, x2, y2, checkPaint)
            canvas.drawLine(x2, y2, x3, y3, checkPaint)
        } else {
            strokePaint.color = when {
                highlightedRow -> Color.parseColor("#102232")
                isLightTheme -> Color.parseColor("#64748B")
                else -> Color.parseColor("#A4ACB4")
            }
            canvas.drawRoundRect(boxRect, radius, radius, strokePaint)
        }
    }
}

/**
 * ICOM 列表右侧简洁几何删除图标（纯 Canvas 线条绘制，onDraw 零分配）。
 */
class IcomTrashIconView(context: Context) : View(context) {

    var highlightedRow: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val bodyRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = if (highlightedRow) {
            Color.parseColor("#102232")
        } else {
            Color.parseColor("#E02028")
        }

        val cx = width / 2f
        val cy = height / 2f
        val iconW = 14f * density
        val iconH = 17f * density
        val topY = cy - iconH / 2f
        val lidY = topY + 3f * density
        val bottomY = cy + iconH / 2f

        // 顶部提手
        val handleHalf = 2.6f * density
        canvas.drawLine(cx - handleHalf, topY, cx + handleHalf, topY, paint)
        canvas.drawLine(cx - handleHalf, topY, cx - handleHalf, lidY, paint)
        canvas.drawLine(cx + handleHalf, topY, cx + handleHalf, lidY, paint)

        // 桶盖横线
        canvas.drawLine(cx - iconW / 2f - 1.2f * density, lidY, cx + iconW / 2f + 1.2f * density, lidY, paint)

        // 桶身
        val bodyHalf = iconW * 0.42f
        bodyRect.set(cx - bodyHalf, lidY + 0.5f * density, cx + bodyHalf, bottomY)
        canvas.drawRoundRect(bodyRect, 1.5f * density, 1.5f * density, paint)

        // 桶内双竖线
        val innerOffset = 2.2f * density
        val innerTop = lidY + 3.5f * density
        val innerBottom = bottomY - 3.0f * density
        canvas.drawLine(cx - innerOffset, innerTop, cx - innerOffset, innerBottom, paint)
        canvas.drawLine(cx + innerOffset, innerTop, cx + innerOffset, innerBottom, paint)
    }
}
