package com.ic705.app.edition

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ic705.app.ThemeHelper
import java.util.WeakHashMap

/**
 * 视图原始内边距快照（单位 px），用于全面屏安全边距叠加计算。
 */
data class ViewPadding(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * 状态栏与导航栏前景图标亮度策略（纯数据对象，便于 JVM 单测）。
 */
data class SystemBarAppearance(
    val lightStatusBars: Boolean,
    val lightNavigationBars: Boolean
)

/**
 * 阶段 7B/7C 及通用大屏版全面屏（状态栏、挖孔屏、底部手势条）安全边距自适应辅助器。
 * 兼容 Android 7.1 (API 25) 至 Android 15 (API 35)。
 */
object GenericWindowInsetsHelper {

    private val basePaddingCache = WeakHashMap<View, ViewPadding>()

    /**
     * 根据当前浅色/深色主题推导状态栏与导航栏图标着色策略：
     * - 浅色主题：启用深色图标（lightStatusBars / lightNavigationBars = true），防止亮底白字看不清；
     * - 深色主题：启用浅色图标（false）。
     */
    fun resolveSystemBarAppearance(isLightTheme: Boolean): SystemBarAppearance =
        SystemBarAppearance(
            lightStatusBars = isLightTheme,
            lightNavigationBars = isLightTheme
        )

    /**
     * 基于视图原始内边距与系统安全边距计算目标内边距，避免多次回调导致重复累加。
     */
    fun computeSafePadding(
        base: ViewPadding,
        insetLeft: Int,
        insetTop: Int,
        insetRight: Int,
        insetBottom: Int
    ): ViewPadding = ViewPadding(
        left = base.left + insetLeft.coerceAtLeast(0),
        top = base.top + insetTop.coerceAtLeast(0),
        right = base.right + insetRight.coerceAtLeast(0),
        bottom = base.bottom + insetBottom.coerceAtLeast(0)
    )

    fun apply(activity: Activity, rootView: View) {
        applyToWindow(
            window = activity.window,
            rootView = rootView,
            isLightTheme = ThemeHelper.isLightTheme(activity)
        )
    }

    fun applyDialog(dialog: Dialog, rootView: View, isLightTheme: Boolean) {
        val window = dialog.window ?: return
        applyToWindow(
            window = window,
            rootView = rootView,
            isLightTheme = isLightTheme
        )
    }

    private fun applyToWindow(window: Window, rootView: View, isLightTheme: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val appearance = resolveSystemBarAppearance(isLightTheme)
        WindowInsetsControllerCompat(window, rootView).apply {
            isAppearanceLightStatusBars = appearance.lightStatusBars
            isAppearanceLightNavigationBars = appearance.lightNavigationBars
        }

        val basePadding = basePaddingCache.getOrPut(rootView) {
            ViewPadding(
                left = rootView.paddingLeft,
                top = rootView.paddingTop,
                right = rootView.paddingRight,
                bottom = rootView.paddingBottom
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val safeInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val target = computeSafePadding(
                base = basePadding,
                insetLeft = safeInsets.left,
                insetTop = safeInsets.top,
                insetRight = safeInsets.right,
                insetBottom = safeInsets.bottom
            )
            view.setPadding(target.left, target.top, target.right, target.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootView)
    }
}
