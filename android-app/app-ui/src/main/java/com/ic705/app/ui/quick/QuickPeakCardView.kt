package com.ic705.app.ui.quick

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.ic705.app.R
import com.ic705.app.ThemeHelper

/**
 * 主界面「Wi-Fi 频谱寻峰 / 抓台哨兵」子仪表条（IC-705 中性炭灰 + 仪器青色系）。
 */
open class QuickPeakCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var onToggleSentinel: (() -> Unit)? = null
    var onToggleAutoJump: (() -> Unit)? = null
    var onToggleLockStrongest: (() -> Unit)? = null
    var onJumpMax: (() -> Unit)? = null
    var onJumpNext: (() -> Unit)? = null
    var onIgnorePeak: (() -> Unit)? = null

    private val dividerView: View
    private val lcdSlot: View
    private val accentBar: View
    private val summaryText: TextView
    private val thresholdPill: TextView
    private val ignoredText: TextView

    private val sentinelButton: View
    private val sentinelLabel: TextView
    private val autoJumpButton: View
    private val autoJumpLabel: TextView
    private val lockButton: View
    private val lockLabel: TextView
    private val maxButton: View
    private val maxLabel: TextView
    private val nextButton: View
    private val nextLabel: TextView
    private val ignoreButton: View
    private val ignoreLabel: TextView

    private var lastThresholdDelta: Int = Int.MIN_VALUE

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.ic705_display_black)
        layoutTransition = null
        layoutAnimation = null
        elevation = 0f
        val hPad = resources.getDimensionPixelSize(R.dimen.ic705_main_card_padding)
        val vPad = resources.getDimensionPixelSize(R.dimen.ic705_row_gap)
        setPadding(hPad, vPad, hPad, vPad)
        LayoutInflater.from(context).inflate(R.layout.view_quick_peak_card, this, true)

        dividerView = checkNotNull(findViewById(R.id.quickPeakDivider))
        lcdSlot = checkNotNull(findViewById(R.id.quickPeakLcdSlot))
        accentBar = checkNotNull(findViewById(R.id.quickPeakAccentBar))
        summaryText = checkNotNull(findViewById(R.id.quickPeakSummaryText))
        thresholdPill = checkNotNull(findViewById(R.id.quickPeakThresholdPill))
        ignoredText = checkNotNull(findViewById(R.id.quickPeakIgnoredText))

        sentinelButton = checkNotNull(findViewById(R.id.quickPeakSentinelButton))
        sentinelLabel = checkNotNull(findViewById(R.id.quickPeakSentinelLabel))
        autoJumpButton = checkNotNull(findViewById(R.id.quickPeakAutoJumpButton))
        autoJumpLabel = checkNotNull(findViewById(R.id.quickPeakAutoJumpLabel))
        lockButton = checkNotNull(findViewById(R.id.quickPeakLockButton))
        lockLabel = checkNotNull(findViewById(R.id.quickPeakLockLabel))
        maxButton = checkNotNull(findViewById(R.id.quickPeakMaxButton))
        maxLabel = checkNotNull(findViewById(R.id.quickPeakMaxLabel))
        nextButton = checkNotNull(findViewById(R.id.quickPeakNextButton))
        nextLabel = checkNotNull(findViewById(R.id.quickPeakNextLabel))
        ignoreButton = checkNotNull(findViewById(R.id.quickPeakIgnoreButton))
        ignoreLabel = checkNotNull(findViewById(R.id.quickPeakIgnoreLabel))

        sentinelButton.setOnClickListener { onToggleSentinel?.invoke() }
        autoJumpButton.setOnClickListener { onToggleAutoJump?.invoke() }
        lockButton.setOnClickListener { onToggleLockStrongest?.invoke() }
        maxButton.setOnClickListener { onJumpMax?.invoke() }
        nextButton.setOnClickListener { onJumpNext?.invoke() }
        ignoreButton.setOnClickListener { onIgnorePeak?.invoke() }
    }

    fun render(state: QuickPeakUiState, isLightTheme: Boolean) {
        QuickModuleStyle.applyCardChrome(this, dividerView, isLightTheme)
        QuickModuleStyle.applyLcdSlotBackground(lcdSlot, isLightTheme)

        val cyanColorRes = if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_tile_cyan
        ThemeHelper.applyBackgroundResourceIfChanged(accentBar, cyanColorRes)

        val supported = state.scopeSupported
        val sentinelOn = supported && state.sentinelEnabled
        val autoJumpOn = supported && state.autoJumpEnabled
        val ignored = state.ignoredCount.coerceAtLeast(0)

        val secondaryTextRes = if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary

        // 1. LCD 读数槽左侧
        if (!supported) {
            QuickModuleStyle.setText(summaryText, R.string.quick_peak_bt_unsupported)
            QuickModuleStyle.setTextColorRes(
                summaryText,
                if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_warn
            )
        } else {
            val summary = QuickModuleStyle.clean(state.topPeakSummary)
            val hasPeakDetail = summary.isNotEmpty() && summary != context.getString(R.string.quick_peak_summary_idle)
            if (summary.isNotEmpty()) QuickModuleStyle.setText(summaryText, summary)
            else QuickModuleStyle.setText(summaryText, R.string.quick_peak_summary_idle)
            QuickModuleStyle.setTextColorRes(
                summaryText,
                when {
                    hasPeakDetail && isLightTheme -> R.color.ic705_light_cyan_dark
                    hasPeakDetail -> R.color.ic705_tile_cyan
                    isLightTheme -> R.color.ic705_light_text_primary
                    else -> R.color.ic705_text_primary
                }
            )
        }

        // 2. 克制中性青灰阈值胶囊 + 忽略计数
        QuickModuleStyle.setVisibility(thresholdPill, supported)
        if (supported) {
            if (lastThresholdDelta != state.thresholdDelta) {
                lastThresholdDelta = state.thresholdDelta
                QuickModuleStyle.setText(thresholdPill, R.string.quick_peak_threshold_fmt, state.thresholdDelta)
            }
            ThemeHelper.applyBackgroundResourceIfChanged(
                thresholdPill,
                if (isLightTheme) R.drawable.bg_light_quick_amber_pill else R.drawable.bg_quick_amber_pill
            )
            QuickModuleStyle.setTextColorRes(thresholdPill, secondaryTextRes)
        }

        QuickModuleStyle.setVisibility(ignoredText, supported)
        if (supported) {
            QuickModuleStyle.setText(ignoredText, R.string.quick_peak_ignored_fmt, ignored)
            QuickModuleStyle.setTextColorRes(ignoredText, secondaryTextRes)
        }

        // 3. 中层 2 枚宽开关 + 下层 3 等宽大键（纯文字，同主界面旧功能键风格）
        QuickModuleStyle.setText(
            sentinelLabel,
            if (sentinelOn) R.string.quick_peak_btn_sentinel_on else R.string.quick_peak_btn_sentinel
        )
        QuickModuleStyle.setText(
            autoJumpLabel,
            if (autoJumpOn) R.string.quick_peak_btn_auto_jump_on else R.string.quick_peak_btn_auto_jump_off
        )
        QuickModuleStyle.setText(
            lockLabel,
            if (supported && state.lockStrongest) R.string.quick_peak_btn_lock_on else R.string.quick_peak_btn_lock_off
        )
        QuickModuleStyle.setText(maxLabel, R.string.quick_peak_btn_max)
        QuickModuleStyle.setText(nextLabel, R.string.quick_peak_btn_next)
        QuickModuleStyle.setText(ignoreLabel, R.string.quick_peak_btn_ignore)

        QuickModuleStyle.styleActionKey(sentinelButton, sentinelLabel, sentinelOn, isLightTheme)
        QuickModuleStyle.styleActionKey(autoJumpButton, autoJumpLabel, autoJumpOn, isLightTheme)
        QuickModuleStyle.styleActionKey(lockButton, lockLabel, supported && state.lockStrongest, isLightTheme)
        QuickModuleStyle.styleActionKey(maxButton, maxLabel, active = false, isLightTheme = isLightTheme)
        QuickModuleStyle.styleActionKey(nextButton, nextLabel, active = false, isLightTheme = isLightTheme)
        QuickModuleStyle.styleActionKey(ignoreButton, ignoreLabel, active = false, isLightTheme = isLightTheme)

        setKeyEnabled(supported, sentinelButton)
        setKeyEnabled(supported, autoJumpButton)
        setKeyEnabled(supported, lockButton)
        setKeyEnabled(supported, maxButton)
        setKeyEnabled(supported, nextButton)
        setKeyEnabled(supported, ignoreButton)
    }

    private fun setKeyEnabled(enabled: Boolean, view: View) {
        if (view.isEnabled != enabled) view.isEnabled = enabled
        val targetAlpha = if (enabled) 1f else DISABLED_ALPHA
        if (view.alpha != targetAlpha) view.alpha = targetAlpha
    }

    private companion object {
        const val DISABLED_ALPHA = 0.45f
    }
}
