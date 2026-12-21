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
 * 主界面「∂F 硬件周边快扫 / 收藏夹自动扫频」子仪表条（IC-705 中性炭灰 + 仪器青色系）。
 */
open class QuickScanCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var onToggleDfScan: (() -> Unit)? = null
    var onToggleFavScan: (() -> Unit)? = null
    var onOpenSettings: (() -> Unit)? = null

    private val dividerView: View
    private val lcdSlot: View
    private val accentBar: View
    private val summaryText: TextView
    private val favCountText: TextView
    private val trackBg: View
    private val trackFill: View
    private val trackRest: View

    private val dfButton: View
    private val dfLabel: TextView
    private val favButton: View
    private val favLabel: TextView
    private val settingsButton: View
    private val settingsLabel: TextView

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.ic705_display_black)
        layoutTransition = null
        layoutAnimation = null
        elevation = 0f
        val hPad = resources.getDimensionPixelSize(R.dimen.ic705_main_card_padding)
        val vPad = resources.getDimensionPixelSize(R.dimen.ic705_row_gap)
        setPadding(hPad, vPad, hPad, vPad)
        LayoutInflater.from(context).inflate(R.layout.view_quick_scan_card, this, true)

        dividerView = checkNotNull(findViewById(R.id.quickScanDivider))
        lcdSlot = checkNotNull(findViewById(R.id.quickScanLcdSlot))
        accentBar = checkNotNull(findViewById(R.id.quickScanAccentBar))
        summaryText = checkNotNull(findViewById(R.id.quickScanSummaryText))
        favCountText = checkNotNull(findViewById(R.id.quickScanFavCountText))
        trackBg = checkNotNull(findViewById(R.id.quickScanTrackBg))
        trackFill = checkNotNull(findViewById(R.id.quickScanTrackFill))
        trackRest = checkNotNull(findViewById(R.id.quickScanTrackRest))

        dfButton = checkNotNull(findViewById(R.id.quickScanDfButton))
        dfLabel = checkNotNull(findViewById(R.id.quickScanDfLabel))
        favButton = checkNotNull(findViewById(R.id.quickScanFavButton))
        favLabel = checkNotNull(findViewById(R.id.quickScanFavLabel))
        settingsButton = checkNotNull(findViewById(R.id.quickScanSettingsButton))
        settingsLabel = checkNotNull(findViewById(R.id.quickScanSettingsLabel))

        dfButton.setOnClickListener { onToggleDfScan?.invoke() }
        favButton.setOnClickListener { onToggleFavScan?.invoke() }
        settingsButton.setOnClickListener { onOpenSettings?.invoke() }
    }

    fun render(state: QuickScanUiState, isLightTheme: Boolean) {
        QuickModuleStyle.applyCardChrome(this, dividerView, isLightTheme)
        QuickModuleStyle.applyLcdSlotBackground(lcdSlot, isLightTheme)

        val cyanColorRes = if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_tile_cyan
        ThemeHelper.applyBackgroundResourceIfChanged(accentBar, cyanColorRes)

        val running = state.dfRunning || state.favScanRunning
        val summary = QuickModuleStyle.clean(state.statusSummary)
        if (summary.isNotEmpty()) QuickModuleStyle.setText(summaryText, summary)
        else QuickModuleStyle.setText(summaryText, R.string.quick_scan_summary_idle)

        QuickModuleStyle.setTextColorRes(
            summaryText,
            when {
                running && isLightTheme -> R.color.ic705_light_cyan_dark
                running -> R.color.ic705_tile_cyan
                isLightTheme -> R.color.ic705_light_text_primary
                else -> R.color.ic705_text_primary
            }
        )

        QuickModuleStyle.setText(favCountText, R.string.quick_scan_fav_count_fmt, state.favoriteCount.coerceAtLeast(0))
        QuickModuleStyle.setTextColorRes(
            favCountText,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )

        QuickModuleStyle.setProgressTrack(
            trackBg = trackBg,
            fillView = trackFill,
            restView = trackRest,
            percent = if (running) 100 else 0,
            fillColorRes = cyanColorRes,
            isLightTheme = isLightTheme
        )

        QuickModuleStyle.setText(
            dfLabel,
            if (state.dfRunning) R.string.quick_scan_btn_df_running else R.string.quick_scan_btn_df
        )
        QuickModuleStyle.setText(
            favLabel,
            if (state.favScanRunning) R.string.quick_scan_btn_fav_running else R.string.quick_scan_btn_fav
        )
        QuickModuleStyle.setText(settingsLabel, R.string.quick_scan_btn_settings)

        QuickModuleStyle.styleActionKey(dfButton, dfLabel, state.dfRunning, isLightTheme)
        QuickModuleStyle.styleActionKey(favButton, favLabel, state.favScanRunning, isLightTheme)
        QuickModuleStyle.styleActionKey(settingsButton, settingsLabel, active = false, isLightTheme = isLightTheme)
    }
}
