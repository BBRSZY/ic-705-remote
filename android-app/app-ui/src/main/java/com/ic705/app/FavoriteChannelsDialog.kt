package com.ic705.app

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ic705.app.ui.IcomCheckBoxView
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.app.ui.IcomTrashIconView
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.scanner.ScannerStatus
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * F1「收藏夹与自动扫频」全屏 ICOM 原厂固件风页面：
 * - 边缘贴齐 MATCH_PARENT × MATCH_PARENT，#383C40 顶栏 + #000000 液晶纯黑底；
 * - 单行 4 等高金属斜角键（+ 收藏当前 / 开始·停止扫频 / 极速 / 快）；
 * - SET 菜单风格全宽列表（#484848 1dp 分隔线、命中/选中行 #58A0C8 整行高亮 + 深色高对比字）；
 * - 严守 Adreno 506 防花屏红线（纯 @color/... 与原生 XML shape + Canvas，零动画、零阴影）。
 */
object FavoriteChannelsDialog {

    private var activeDialogRef: WeakReference<Dialog>? = null
    private var selectedFavoriteId: String? = null

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean
    ) {
        val existing = activeDialogRef?.get()
        if (existing != null && existing.isShowing) {
            return
        }

        val res = activity.resources
        val density = res.displayMetrics.density
        val hPadPx = (10 * density).toInt()
        val btnGapPx = (6 * density).toInt()
        val btnTextPx = res.getDimension(R.dimen.ic705_dialog_btn_text_size)
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val captionTextPx = res.getDimension(R.dimen.ic705_caption_text_size)
        val actionBtnHeight = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
            .coerceAtLeast((38 * density).toInt())

        val primaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )
        val secondaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )
        val scopeGreenColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_scope_green
        )
        val highlightTextColor = ContextCompat.getColor(activity, R.color.ic705_highlight_row_text)

        val bodyRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
            layoutTransition = null
        }

        // 1. 状态行：亮绿圆点 #2EE070 + 状态文字
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (12 * density).toInt(),
                (10 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt()
            )
            layoutTransition = null
        }
        val dotSizePx = (11 * density).toInt()
        val statusDot = View(activity).apply {
            setBackgroundResource(R.drawable.bg_dot_status_green)
        }
        val statusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTextColor(scopeGreenColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        statusRow.addView(
            statusDot,
            LinearLayout.LayoutParams(dotSizePx, dotSizePx).apply {
                marginEnd = (8 * density).toInt()
            }
        )
        statusRow.addView(
            statusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        bodyRoot.addView(
            statusRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 2. 单行操作栏：4 个紧凑等高金属斜角键（+ 收藏当前 / 开始·停止扫频 / 极速 / 快）
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(hPadPx, 0, hPadPx, (10 * density).toInt())
            layoutTransition = null
        }

        fun createBarButton(label: String): Button = Button(activity).apply {
            text = label
            minHeight = actionBtnHeight
            minimumHeight = actionBtnHeight
            minWidth = 0
            minimumWidth = 0
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
        }

        val addButton = createBarButton("+ 收藏当前").apply {
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
        }
        val scanButton = createBarButton("开始扫频").apply {
            IcomFullScreenPage.styleCyanActionButton(this, active = false, isLightTheme = isLightTheme)
        }
        val turboButton = createBarButton("极速").apply {
            setOnClickListener { coordinator.setScanSpeedPreset(ScanSpeedPreset.TURBO) }
        }
        val fastButton = createBarButton("快").apply {
            setOnClickListener { coordinator.setScanSpeedPreset(ScanSpeedPreset.FAST) }
        }

        actionRow.addView(
            addButton,
            LinearLayout.LayoutParams(0, actionBtnHeight, 1.42f).apply { marginEnd = btnGapPx }
        )
        actionRow.addView(
            scanButton,
            LinearLayout.LayoutParams(0, actionBtnHeight, 1.24f).apply { marginEnd = btnGapPx }
        )
        actionRow.addView(
            turboButton,
            LinearLayout.LayoutParams(0, actionBtnHeight, 0.88f).apply { marginEnd = btnGapPx }
        )
        actionRow.addView(
            fastButton,
            LinearLayout.LayoutParams(0, actionBtnHeight, 0.88f)
        )
        bodyRoot.addView(
            actionRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // ∂F 硬件周边快扫入口（从功能设置页迁入「收藏夹与扫频」）
        val dfEntryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(hPadPx, 0, hPadPx, (8 * density).toInt())
            layoutTransition = null
        }
        val dfEntryButton = createBarButton("硬件 ∂F 周边快扫（0x0E）").apply {
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            setOnClickListener {
                DeltaFScanDialog.show(
                    activity,
                    coordinator,
                    isLightTheme,
                    DeltaFScanDialog.DialogMode.DF_SCAN_ONLY
                )
            }
        }
        dfEntryRow.addView(
            dfEntryButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, actionBtnHeight)
        )
        bodyRoot.addView(
            dfEntryRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 列表顶部 1dp #484848 分隔线
        bodyRoot.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))

        // 3. 下方全宽列表（SET 菜单风格）
        val listScroll = ScrollView(activity).apply {
            isFillViewport = true
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_display_bg else R.color.ic705_display_black
            )
            layoutTransition = null
        }
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        listScroll.addView(
            listContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        bodyRoot.addView(
            listScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = "收藏夹与自动扫频",
            bodyView = bodyRoot
        )
        activeDialogRef = WeakReference(dialog)

        addButton.setOnClickListener {
            val s = coordinator.uiState.value
            val freq = s.frequencyHz
            if (freq == null) {
                Toast.makeText(activity, "当前暂无有效电台频率", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val defaultLabel = String.format(Locale.US, "%.3f %s", freq / 1_000_000.0, s.mode.label)
            showAddNamePrompt(activity, defaultLabel, isLightTheme) { inputName ->
                val saved = coordinator.saveCurrentAsFavorite(inputName)
                if (saved != null) {
                    selectedFavoriteId = saved.id
                    Toast.makeText(activity, "已收藏：${saved.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        scanButton.setOnClickListener {
            coordinator.toggleFavoriteScan()
        }

        fun renderState(state: RadioUiState) {
            IcomFullScreenPage.styleBlueSelectButton(
                turboButton,
                selected = state.scanSpeedPreset == ScanSpeedPreset.TURBO,
                isLightTheme = isLightTheme
            )
            IcomFullScreenPage.styleBlueSelectButton(
                fastButton,
                selected = state.scanSpeedPreset == ScanSpeedPreset.FAST,
                isLightTheme = isLightTheme
            )

            val scan = state.scannerState
            val enabledCount = state.favorites.count { it.scanEnabled }
            when (scan.status) {
                ScannerStatus.IDLE -> {
                    statusDot.setBackgroundResource(
                        if (enabledCount > 0) R.drawable.bg_dot_status_green else R.drawable.bg_dot_status_muted
                    )
                    statusText.text = if (state.favorites.isEmpty()) {
                        "待机（暂无收藏频点）"
                    } else {
                        "待机（勾选 $enabledCount / ${state.favorites.size} 条）"
                    }
                    statusText.setTextColor(if (enabledCount > 0) scopeGreenColor else secondaryColor)
                    scanButton.text = "开始扫频"
                    IcomFullScreenPage.styleCyanActionButton(scanButton, active = false, isLightTheme = isLightTheme)
                }
                ScannerStatus.SCANNING -> {
                    statusDot.setBackgroundResource(R.drawable.bg_dot_status_green)
                    val ch = scan.currentChannel
                    val freqStr = ch?.let { formatFreqMhz(it.frequencyHz) } ?: "--"
                    statusText.text = "扫描中: $freqStr"
                    statusText.setTextColor(scopeGreenColor)
                    scanButton.text = "停止扫频"
                    IcomFullScreenPage.styleCyanActionButton(scanButton, active = true, isLightTheme = isLightTheme)
                }
                ScannerStatus.HOLDING -> {
                    statusDot.setBackgroundResource(R.drawable.bg_dot_status_green)
                    val ch = scan.currentChannel
                    val freqStr = ch?.let { formatFreqMhz(it.frequencyHz) } ?: "--"
                    statusText.text = "驻留: $freqStr"
                    statusText.setTextColor(scopeGreenColor)
                    scanButton.text = "停止扫频"
                    IcomFullScreenPage.styleCyanActionButton(scanButton, active = true, isLightTheme = isLightTheme)
                }
            }

            listContainer.removeAllViews()
            if (state.favorites.isEmpty()) {
                val emptyView = TextView(activity).apply {
                    text = "暂无收藏频点，点击上方「+ 收藏当前」添加。"
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                    setTextColor(secondaryColor)
                    setPadding(hPadPx, (24 * density).toInt(), hPadPx, (24 * density).toInt())
                    gravity = Gravity.CENTER
                }
                listContainer.addView(emptyView)
                return
            }

            if (selectedFavoriteId != null && state.favorites.none { it.id == selectedFavoriteId }) {
                selectedFavoriteId = null
            }
            val activeHighlightId: String? = if (scan.status != ScannerStatus.IDLE) {
                scan.currentChannel?.id
            } else {
                selectedFavoriteId ?: state.frequencyHz?.let { curHz ->
                    state.favorites.firstOrNull { it.frequencyHz == curHz && it.mode == state.mode }?.id
                }
            }

            val rowMinHeight = (50 * density).toInt()
            val checkTouchW = (36 * density).toInt()
            val checkTouchH = (40 * density).toInt()
            val trashTouchW = (36 * density).toInt()
            val trashTouchH = (40 * density).toInt()

            for (ch in state.favorites) {
                val isHighlighted = activeHighlightId != null && activeHighlightId == ch.id

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = rowMinHeight
                    setPadding(
                        (8 * density).toInt(),
                        (5 * density).toInt(),
                        (8 * density).toInt(),
                        (5 * density).toInt()
                    )
                    setBackgroundResource(
                        when {
                            isHighlighted -> R.color.ic705_highlight_row_bg
                            isLightTheme -> R.color.ic705_light_display_bg
                            else -> R.color.ic705_display_black
                        }
                    )
                    isClickable = true
                    setOnClickListener {
                        selectedFavoriteId = ch.id
                        coordinator.tuneToFavorite(ch)
                    }
                    layoutTransition = null
                }

                val checkBox = IcomCheckBoxView(activity).apply {
                    checked = ch.scanEnabled
                    highlightedRow = isHighlighted
                    this.isLightTheme = isLightTheme
                    isClickable = true
                    setOnClickListener {
                        coordinator.toggleFavoriteScanEnabled(ch.id, !ch.scanEnabled)
                    }
                }

                val nameTv = TextView(activity).apply {
                    text = ch.name
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (isHighlighted) highlightTextColor else primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setPadding((4 * density).toInt(), 0, (6 * density).toInt(), 0)
                }

                val freqTv = TextView(activity).apply {
                    text = formatIcomSetFreq(ch.frequencyHz)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (isHighlighted) highlightTextColor else primaryColor)
                    maxLines = 1
                    includeFontPadding = false
                    setPadding(0, 0, (8 * density).toInt(), 0)
                }

                val modeBadge = TextView(activity).apply {
                    text = ch.mode.label
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx * 0.92f)
                    setTypeface(typeface, if (isHighlighted) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        when {
                            isHighlighted -> highlightTextColor
                            isLightTheme -> secondaryColor
                            else -> secondaryColor
                        }
                    )
                    setBackgroundResource(
                        when {
                            isHighlighted -> R.drawable.bg_badge_mode_highlight
                            isLightTheme -> R.drawable.bg_badge_mode_light
                            else -> R.drawable.bg_badge_mode_dark
                        }
                    )
                    setPadding(
                        (6 * density).toInt(),
                        (2 * density).toInt(),
                        (6 * density).toInt(),
                        (2 * density).toInt()
                    )
                    maxLines = 1
                    includeFontPadding = false
                }

                val trashView = IcomTrashIconView(activity).apply {
                    highlightedRow = isHighlighted
                    isClickable = true
                    setOnClickListener {
                        if (selectedFavoriteId == ch.id) {
                            selectedFavoriteId = null
                        }
                        coordinator.deleteFavorite(ch.id)
                    }
                }

                row.addView(
                    checkBox,
                    LinearLayout.LayoutParams(checkTouchW, checkTouchH)
                )
                row.addView(
                    nameTv,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(
                    freqTv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                row.addView(
                    modeBadge,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (4 * density).toInt() }
                )
                row.addView(
                    trashView,
                    LinearLayout.LayoutParams(trashTouchW, trashTouchH)
                )

                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                listContainer.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
            }
        }

        renderState(coordinator.uiState.value)

        val collectJob = activity.lifecycleScope.launch {
            coordinator.uiState.collect { st ->
                if (dialog.isShowing) {
                    renderState(st)
                }
            }
        }

        dialog.setOnDismissListener {
            collectJob.cancel()
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
        }

        dialog.show()
    }

    private fun showAddNamePrompt(
        activity: ComponentActivity,
        defaultName: String,
        isLightTheme: Boolean,
        onConfirm: (String) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val padPx = (12 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, padPx / 2, padPx, padPx / 2)
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
        }
        val edit = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(defaultName)
            setSelection(text.length)
            hint = "输入简短备注名"
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
                )
            )
            setHintTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isLightTheme) R.color.ic705_light_text_muted else R.color.ic705_text_muted
                )
            )
        }
        container.addView(edit)

        AlertDialog.Builder(activity)
            .setTitle("收藏当前频点")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                onConfirm(edit.text?.toString().orEmpty())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatFreqMhz(hz: Long): String =
        String.format(Locale.US, "%.3f MHz", hz / 1_000_000.0)

    /** ICOM SET / 存储列表等宽频率样式：438.500.00 */
    private fun formatIcomSetFreq(hz: Long): String {
        val safeHz = hz.coerceAtLeast(0L)
        val mhz = safeHz / 1_000_000L
        val khz = (safeHz % 1_000_000L) / 1_000L
        val tenHz = (safeHz % 1_000L) / 10L
        return String.format(Locale.US, "%d.%03d.%02d", mhz, khz, tenHz)
    }
}
