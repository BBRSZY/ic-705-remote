package com.ic705.app

import android.app.Dialog
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.ic705.app.ui.IcomFullScreenPage
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * 独立全屏「信道库（CH）」页面（由 MENU → 信道库、主屏 CH 快捷键及实体键 OPEN_FAVORITES 打开）。
 * 与 `中继设置（DUP）` 下半屏共用 `ChannelLibraryPanelBinder` 与同一套 `RadioSessionCoordinator` 数据源。
 */
object ChannelLibraryDialog {

    private var activeDialogRef: WeakReference<Dialog>? = null
    private var activeOwnerRef: WeakReference<ComponentActivity>? = null

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean,
        onBackupClick: (() -> Unit)? = null
    ) {
        val existing = activeDialogRef?.get()
        val owner = activeOwnerRef?.get()
        if (existing != null && existing.isShowing) {
            if (owner === activity && !activity.isFinishing && !activity.isDestroyed) {
                return
            }
            runCatching { existing.dismiss() }
            activeDialogRef = null
            activeOwnerRef = null
        }

        val density = activity.resources.displayMetrics.density
        val padPx = (8 * density).toInt()

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            setBackgroundResource(if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background)
            layoutTransition = null
        }
        val panelContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, padPx, padPx, padPx)
            layoutTransition = null
        }
        scroll.addView(
            panelContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val binder = ChannelLibraryPanelBinder(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            container = panelContainer,
            onBackupClick = onBackupClick
        )
        binder.render(coordinator.uiState.value)

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = "App 内置信道库 (CH)",
            bodyView = scroll
        )
        activeDialogRef = WeakReference(dialog)
        activeOwnerRef = WeakReference(activity)

        val observerJob = activity.lifecycleScope.launch {
            coordinator.uiState.collect { s ->
                binder.render(s)
            }
        }

        dialog.setOnDismissListener {
            observerJob.cancel()
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
                activeOwnerRef = null
            }
        }
        dialog.show()
    }
}
