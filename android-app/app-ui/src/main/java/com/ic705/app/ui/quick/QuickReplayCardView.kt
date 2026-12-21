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
 * 主界面「30s 瞬时语音回放 / 手动通联录音」子仪表条（IC-705 中性炭灰 + 仪器青色系，录音态亮红）。
 */
open class QuickReplayCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var onToggleReplay: (() -> Unit)? = null
    var onToggleRecord: (() -> Unit)? = null
    var onOpenReplayPage: (() -> Unit)? = null

    private val dividerView: View
    private val lcdSlot: View
    private val accentBar: View
    private val summaryText: TextView
    private val savedText: TextView
    private val trackBg: View
    private val trackFill: View
    private val trackRest: View

    private val replayButton: View
    private val replayLabel: TextView
    private val recordButton: View
    private val recordLabel: TextView
    private val listButton: View
    private val listLabel: TextView

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.ic705_display_black)
        layoutTransition = null
        layoutAnimation = null
        elevation = 0f
        val hPad = resources.getDimensionPixelSize(R.dimen.ic705_main_card_padding)
        val vPad = resources.getDimensionPixelSize(R.dimen.ic705_row_gap)
        setPadding(hPad, vPad, hPad, vPad)
        LayoutInflater.from(context).inflate(R.layout.view_quick_replay_card, this, true)

        dividerView = checkNotNull(findViewById(R.id.quickReplayDivider))
        lcdSlot = checkNotNull(findViewById(R.id.quickReplayLcdSlot))
        accentBar = checkNotNull(findViewById(R.id.quickReplayAccentBar))
        summaryText = checkNotNull(findViewById(R.id.quickReplaySummaryText))
        savedText = checkNotNull(findViewById(R.id.quickReplaySavedText))
        trackBg = checkNotNull(findViewById(R.id.quickReplayTrackBg))
        trackFill = checkNotNull(findViewById(R.id.quickReplayTrackFill))
        trackRest = checkNotNull(findViewById(R.id.quickReplayTrackRest))

        replayButton = checkNotNull(findViewById(R.id.quickReplayToggleButton))
        replayLabel = checkNotNull(findViewById(R.id.quickReplayToggleLabel))
        recordButton = checkNotNull(findViewById(R.id.quickReplayRecordButton))
        recordLabel = checkNotNull(findViewById(R.id.quickReplayRecordLabel))
        listButton = checkNotNull(findViewById(R.id.quickReplayListButton))
        listLabel = checkNotNull(findViewById(R.id.quickReplayListLabel))

        replayButton.setOnClickListener { onToggleReplay?.invoke() }
        recordButton.setOnClickListener { onToggleRecord?.invoke() }
        listButton.setOnClickListener { onOpenReplayPage?.invoke() }
    }

    fun render(state: QuickReplayUiState, isLightTheme: Boolean) {
        QuickModuleStyle.applyCardChrome(this, dividerView, isLightTheme)
        QuickModuleStyle.applyLcdSlotBackground(lcdSlot, isLightTheme)

        val supported = state.audioSupported
        val replaying = state.isReplaying
        val recording = state.isRecording

        val cyanColorRes = if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_tile_cyan
        val barColorRes = if (recording) R.color.ic705_danger else cyanColorRes
        ThemeHelper.applyBackgroundResourceIfChanged(accentBar, barColorRes)

        val summary = QuickModuleStyle.clean(state.statusSummary)
        if (!supported) QuickModuleStyle.setText(summaryText, R.string.quick_replay_unsupported)
        else if (summary.isNotEmpty()) QuickModuleStyle.setText(summaryText, summary)
        else QuickModuleStyle.setText(summaryText, R.string.quick_replay_summary_idle)

        QuickModuleStyle.setTextColorRes(
            summaryText,
            when {
                !supported && isLightTheme -> R.color.ic705_light_text_secondary
                !supported -> R.color.ic705_warn
                recording -> R.color.ic705_danger
                replaying && isLightTheme -> R.color.ic705_light_cyan_dark
                replaying -> R.color.ic705_tile_cyan
                isLightTheme -> R.color.ic705_light_text_primary
                else -> R.color.ic705_text_primary
            }
        )

        QuickModuleStyle.setText(savedText, R.string.quick_replay_saved_fmt, state.savedCount.coerceAtLeast(0))
        QuickModuleStyle.setTextColorRes(
            savedText,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )

        val progressPct = when {
            !supported -> 0
            replaying || recording -> state.bufferProgressPercent.coerceIn(10, 100)
            else -> state.bufferProgressPercent.coerceIn(0, 100)
        }
        QuickModuleStyle.setProgressTrack(
            trackBg = trackBg,
            fillView = trackFill,
            restView = trackRest,
            percent = progressPct,
            fillColorRes = barColorRes,
            isLightTheme = isLightTheme
        )

        QuickModuleStyle.setText(
            replayLabel,
            if (replaying) R.string.quick_replay_btn_play_stop else R.string.quick_replay_btn_play
        )
        QuickModuleStyle.setText(
            recordLabel,
            if (recording) R.string.quick_replay_btn_record_stop else R.string.quick_replay_btn_record
        )
        QuickModuleStyle.setText(listLabel, R.string.quick_replay_btn_list)

        QuickModuleStyle.styleActionKey(replayButton, replayLabel, replaying, isLightTheme)
        QuickModuleStyle.styleActionKey(
            container = recordButton,
            label = recordLabel,
            active = recording,
            isLightTheme = isLightTheme,
            recordAccent = true
        )
        QuickModuleStyle.styleActionKey(listButton, listLabel, active = false, isLightTheme = isLightTheme)

        setKeyEnabled(supported && !recording, replayButton)
        setKeyEnabled(supported && !replaying, recordButton)
        setKeyEnabled(true, listButton)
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
