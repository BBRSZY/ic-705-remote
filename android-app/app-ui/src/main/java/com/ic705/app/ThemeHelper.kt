package com.ic705.app

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat

/**
 * 统一主题工具：支持深色（ICOM 默认黑蓝工业风格）与亮色（户外强光高对比浅色风格）切换。
 * 所有背景与颜色均引用资源 ID，严禁写死动态色值以规避 DSJ-HECH1A1 渲染花屏。
 */
object ThemeHelper {

    fun isLightTheme(context: Context): Boolean =
        AppSettingsStore.fromContext(context).loadThemeMode() == AppThemeMode.LIGHT

    fun applyActivityTheme(activity: Activity): Boolean {
        val isLight = isLightTheme(activity)
        activity.setTheme(if (isLight) R.style.Theme_Ic705_Light else R.style.Theme_Ic705)
        WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            .isAppearanceLightStatusBars = isLight
        return isLight
    }

    fun applyViewTree(root: View, isLight: Boolean) {
        if (!isLight) return
        applyLightRecursive(root.context, root)
    }

    private fun applyLightRecursive(context: Context, view: View) {
        if (view.tag == "metal_divider") {
            view.setBackgroundResource(R.color.ic705_light_card_border)
        }
        when (view.id) {
            R.id.topStatusHeaderRow -> view.setBackgroundResource(R.drawable.bg_light_header_bar)
            R.id.topActionRow,
            R.id.coreFreqCard,
            R.id.meterCard,
            R.id.scopeCard,
            R.id.controlsCard,
            R.id.quickScanCard,
            R.id.quickPeakCard,
            R.id.quickReplayCard,
            R.id.quickVoiceSlotsCard,
            R.id.pttBottomBar -> view.setBackgroundResource(R.color.ic705_light_display_bg)
            R.id.subpageWifiCard,
            R.id.subpageBtCard,
            R.id.subpageDisplayFeedbackCard,
            R.id.subpageTxAudioCard,
            R.id.subpageLogsCard,
            R.id.physicalKeysModuleCard,
            R.id.repeaterModuleCard,
            R.id.channelLibraryRepeaterCard,
            R.id.txTailModuleCard,
            R.id.mainModulesCard,
            R.id.featureQuickActionsContainer -> view.setBackgroundResource(R.drawable.bg_light_control_panel)
            R.id.menuHeaderBar,
            R.id.settingsHeaderBar -> view.setBackgroundResource(R.drawable.bg_light_header_bar)
            R.id.mainRootContainer,
            R.id.fullPanel,
            R.id.fullPanelContent,
            R.id.featureSettingsRoot,
            R.id.menuContentFrame,
            R.id.menuGridLayer,
            R.id.subpageMainModules,
            R.id.subpageRepeater,
            R.id.subpageTxTail,
            R.id.subpagePhysicalKeys,
            R.id.settingsRoot,
            R.id.settingsContentFrame,
            R.id.settingsMainLayer,
            R.id.subpageWifi,
            R.id.subpageBluetooth,
            R.id.subpageDisplayFeedback,
            R.id.subpageTxAudio,
            R.id.subpageLogs -> view.setBackgroundResource(R.color.ic705_light_background)
            R.id.settingsRowWifi,
            R.id.settingsRowBt,
            R.id.settingsRowDisplayFeedback,
            R.id.settingsRowTxAudio,
            R.id.settingsRowLogs -> view.setBackgroundResource(R.drawable.bg_light_icom_menu_tile)
            R.id.menuFooterBar,
            R.id.settingsFooterBar -> view.setBackgroundResource(R.color.ic705_light_bar_sub)
            R.id.backButton -> if (view !is Button) view.setBackgroundResource(R.drawable.bg_light_icom_menu_back_btn)
            R.id.audioBar,
            R.id.hardwareBar,
            R.id.mdc1200StatusText,
            R.id.txMeterHeaderRow,
            R.id.controlLevelHeaderRow -> view.setBackgroundResource(R.color.ic705_light_bar_sub)
            R.id.bluetoothSpinnerBox,
            R.id.scopeFpsSpinnerBox -> view.setBackgroundResource(R.drawable.bg_light_btn_normal)
            R.id.compactPanel -> view.setBackgroundResource(R.color.ic705_light_display_bg)
            else -> {
                val bg = view.background
                if (bg != null) {
                    val parent = view.parent
                    if (parent is ViewGroup && parent.id == android.R.id.content) {
                        view.setBackgroundResource(R.color.ic705_light_background)
                    } else if (view is ViewGroup && view !is Button) {
                        if (view.childCount > 0 && isHeaderBar(view)) {
                            view.setBackgroundResource(R.drawable.bg_light_header_bar)
                        } else if (isControlCard(view)) {
                            view.setBackgroundResource(R.drawable.bg_light_control_panel)
                        }
                    }
                }
            }
        }

        when (view) {
            is CompoundButton -> {
                // CheckBox 等复合控件不能替换为按钮框背景
                view.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            }
            is Button -> {
                restyleButtonForLight(context, view)
            }
            is com.ic705.app.ui.TickSeekBar -> {
                view.setLightTheme(true)
            }
            is SeekBar -> {
                val oldBounds = view.progressDrawable?.bounds
                view.progressDrawable = ContextCompat.getDrawable(context, R.drawable.seekbar_icom_light_progress)
                if (oldBounds != null && !oldBounds.isEmpty) {
                    view.progressDrawable?.bounds = oldBounds
                }
            }
            is EditText -> {
                view.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
                view.setHintTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_muted))
                if (view.id == R.id.repeaterOffsetInput) {
                    view.setBackgroundResource(R.color.ic705_light_bar_sub)
                }
            }
            is TextView -> {
                recolorTextViewForLight(context, view)
            }
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyLightRecursive(context, view.getChildAt(i))
            }
        }
    }

    private fun restyleButtonForLight(context: Context, button: Button) {
        if (button.id == R.id.offAlarmAckButton) return
        if (button.id == R.id.pttButton) {
            button.setBackgroundResource(R.drawable.bg_light_ptt_idle)
            button.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            return
        }
        if (button.id == R.id.connectWifiButton) {
            button.setBackgroundResource(R.drawable.bg_light_set_btn_wifi)
            button.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            return
        }
        if (button.id == R.id.connectBluetoothButton) {
            button.setBackgroundResource(R.drawable.bg_light_set_btn_bt)
            button.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_cyan_dark))
            return
        }
        if (button.id == R.id.disconnectButton) {
            button.setBackgroundResource(R.drawable.bg_light_set_btn_disconnect)
            button.setTextColor(ContextCompat.getColor(context, R.color.ic705_danger))
            return
        }
        val cs = button.background?.constantState
        val blueCs = ContextCompat.getDrawable(context, R.drawable.bg_btn_icom_blue)?.constantState
        val tileActiveCs = ContextCompat.getDrawable(context, R.drawable.bg_tile_cyan_active)?.constantState
        val lightTileActiveCs = ContextCompat.getDrawable(context, R.drawable.bg_light_tile_active)?.constantState
        val tileGlassCs = ContextCompat.getDrawable(context, R.drawable.bg_tile_glass)?.constantState
        when {
            cs != null && (cs == blueCs || cs == tileActiveCs || cs == lightTileActiveCs) -> {
                button.setBackgroundResource(R.drawable.bg_light_tile_active)
                button.setTextColor(ContextCompat.getColor(context, R.color.ic705_text_primary))
            }
            cs != null && cs == tileGlassCs -> {
                button.setBackgroundResource(R.drawable.bg_light_tile_glass)
                button.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            }
            else -> {
                button.setBackgroundResource(R.drawable.bg_light_btn_normal)
                button.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            }
        }
    }

    private fun isHeaderBar(view: ViewGroup): Boolean {
        val parent = view.parent as? ViewGroup ?: return false
        return parent.parent is ViewGroup && (parent.parent as ViewGroup).id == android.R.id.content &&
            parent.indexOfChild(view) == 0
    }

    private fun isControlCard(view: ViewGroup): Boolean {
        val cs = view.background?.constantState ?: return false
        val ref = ContextCompat.getDrawable(view.context, R.drawable.bg_control_panel)?.constantState
        return ref != null && cs == ref
    }

    private fun recolorTextViewForLight(context: Context, tv: TextView) {
        if (tv.id == R.id.txStatusBadge || tv.id == R.id.rxStatusBadge ||
            tv.id == R.id.keepAliveWarningText || tv.id == R.id.audioWarningText ||
            tv.id == R.id.linkRttText
        ) {
            return
        }
        when (tv.id) {
            R.id.linkCapText,
            R.id.featureLinkSummaryText,
            R.id.settingsLinkSummaryText -> {
                tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
                return
            }
            R.id.menuSubpageFooterHintText,
            R.id.authorSignatureText -> {
                tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_secondary))
                return
            }
            R.id.mdc1200StatusText,
            R.id.appChannelBannerText,
            R.id.expPerfText -> {
                tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_cyan_dark))
                return
            }
        }
        val color = tv.currentTextColor
        val darkPrimary = ContextCompat.getColor(context, R.color.ic705_text_primary)
        val darkSecondary = ContextCompat.getColor(context, R.color.ic705_text_secondary)
        val darkMuted = ContextCompat.getColor(context, R.color.ic705_text_muted)
        val darkFreq = ContextCompat.getColor(context, R.color.ic705_freq)
        val darkCyan = ContextCompat.getColor(context, R.color.ic705_cyan_glow)
        val darkWarn = ContextCompat.getColor(context, R.color.ic705_warn)
        when (color) {
            darkPrimary, darkFreq -> tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_primary))
            darkSecondary -> tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_secondary))
            darkMuted -> tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_text_muted))
            darkCyan -> tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_light_cyan_dark))
            darkWarn -> tv.setTextColor(ContextCompat.getColor(context, R.color.ic705_warn))
        }
    }

    fun styleToggleButton(button: Button, active: Boolean, isLight: Boolean) {
        val bg = when {
            active && isLight -> R.drawable.bg_light_tile_active
            active -> R.drawable.bg_btn_icom_blue
            isLight -> R.drawable.bg_light_btn_normal
            else -> R.drawable.bg_btn_icom_dark
        }
        val textColor = when {
            active -> R.color.ic705_text_primary
            isLight -> R.color.ic705_light_text_primary
            else -> R.color.ic705_text_primary
        }
        applyBackgroundResourceIfChanged(button, bg)
        applyTextColorIfChanged(button, textColor)
    }

    fun styleScopeToggleButton(button: Button, active: Boolean, isLight: Boolean) {
        val text = if (active) "● 开" else "关"
        applyTextIfChanged(button, text)
        val bg = when {
            active && isLight -> R.drawable.bg_light_tile_active
            active -> R.drawable.bg_btn_scope_on
            isLight -> R.drawable.bg_light_btn_normal
            else -> R.drawable.bg_btn_icom_dark
        }
        val textColor = when {
            active && isLight -> R.color.ic705_text_primary
            active -> R.color.ic705_scope_green
            isLight -> R.color.ic705_light_text_primary
            else -> R.color.ic705_text_primary
        }
        applyBackgroundResourceIfChanged(button, bg)
        applyTextColorIfChanged(button, textColor)
    }

    fun styleTileButton(
        button: Button,
        active: Boolean,
        isLight: Boolean,
        title: String? = null,
        sub: String? = null
    ) {
        val bg = when {
            active && isLight -> R.drawable.bg_light_tile_active
            active -> R.drawable.bg_tile_cyan_active
            isLight -> R.drawable.bg_light_tile_glass
            else -> R.drawable.bg_tile_glass
        }
        applyBackgroundResourceIfChanged(button, bg)
        if (title != null && sub != null && !isLight) {
            val full = "$title\n$sub"
            val stateKey = if (active) 1 else 0
            if (button.text.contentEquals(full) && button.getTag(R.id.tag_text_color_res) == stateKey) {
                return
            }
            button.setTag(R.id.tag_text_color_res, stateKey)
            val titleColor = ContextCompat.getColor(
                button.context,
                if (active) R.color.ic705_tile_cyan else R.color.ic705_text_primary
            )
            val subColor = ContextCompat.getColor(
                button.context,
                if (active) R.color.ic705_tile_cyan else R.color.ic705_text_muted
            )
            val ssb = android.text.SpannableStringBuilder(full)
            ssb.setSpan(
                android.text.style.ForegroundColorSpan(titleColor),
                0,
                title.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                android.text.style.ForegroundColorSpan(subColor),
                title.length + 1,
                full.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                android.text.style.RelativeSizeSpan(0.82f),
                title.length + 1,
                full.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.NORMAL),
                title.length + 1,
                full.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            button.text = ssb
            return
        }
        if (title != null && sub != null) {
            applyTextIfChanged(button, "$title\n$sub")
        }
        val textColor = when {
            active && isLight -> R.color.ic705_text_primary
            active -> R.color.ic705_tile_cyan
            isLight -> R.color.ic705_light_text_primary
            else -> R.color.ic705_text_primary
        }
        applyTextColorIfChanged(button, textColor)
    }

    fun applyBackgroundResourceIfChanged(view: View, resId: Int) {
        if (view.getTag(R.id.tag_bg_res) == resId) return
        view.setTag(R.id.tag_bg_res, resId)
        view.setBackgroundResource(resId)
    }

    fun applyTextColorIfChanged(view: TextView, colorResId: Int) {
        if (view.getTag(R.id.tag_text_color_res) == colorResId) return
        view.setTag(R.id.tag_text_color_res, colorResId)
        view.setTextColor(ContextCompat.getColor(view.context, colorResId))
    }

    fun applyTextIfChanged(view: TextView, text: CharSequence) {
        if (view.text.contentEquals(text)) return
        view.text = text
    }

    fun applyVisibilityIfChanged(view: View, visibility: Int) {
        if (view.visibility == visibility) return
        view.visibility = visibility
    }
}
