package com.ic705.app.edition

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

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
 * 阶段 7B/7C 通用版全面屏（状态栏、挖孔屏、底部手势条）安全边距自适应辅助器。
 * 兼容 Android 7.1 (API 25) 至 Android 15 (API 35)。
 */
object GenericWindowInsetsHelper {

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
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        WindowInsetsControllerCompat(window, rootView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val basePadding = ViewPadding(
            left = rootView.paddingLeft,
            top = rootView.paddingTop,
            right = rootView.paddingRight,
            bottom = rootView.paddingBottom
        )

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
