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
 * 主界面「T1–T6 本地语音文件一键发射」记忆键子仪表条（IC-705 中性炭灰 + 仪器青色系）。
 */
open class QuickVoiceSlotsCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var onSlotClick: ((Int) -> Unit)? = null

    private data class SlotViews(
        val container: View,
        val bar: View,
        val codeText: TextView,
        val nameText: TextView
    )

    private val dividerView: View
    private val titleText: TextView
    private val statusHintText: TextView
    private val loadedCountText: TextView
    private val btBlockedText: TextView
    private val slotViews: List<SlotViews>

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.ic705_display_black)
        layoutTransition = null
        layoutAnimation = null
        elevation = 0f
        val hPad = resources.getDimensionPixelSize(R.dimen.ic705_main_card_padding)
        val vPad = resources.getDimensionPixelSize(R.dimen.ic705_row_gap)
        setPadding(hPad, vPad, hPad, vPad)
        LayoutInflater.from(context).inflate(R.layout.view_quick_voice_slots_card, this, true)

        dividerView = checkNotNull(findViewById(R.id.quickVoiceDivider))
        titleText = checkNotNull(findViewById(R.id.quickVoiceTitleText))
        statusHintText = checkNotNull(findViewById(R.id.quickVoiceStatusHintText))
        loadedCountText = checkNotNull(findViewById(R.id.quickVoiceLoadedCountText))
        btBlockedText = checkNotNull(findViewById(R.id.quickVoiceBtBlockedText))

        slotViews = (0 until SLOT_COUNT).map { idx ->
            val container = checkNotNull(findViewById<View>(slotIds[idx]))
            val bar = checkNotNull(findViewById<View>(slotBarIds[idx]))
            val code = checkNotNull(findViewById<TextView>(slotCodeIds[idx]))
            val name = checkNotNull(findViewById<TextView>(slotNameIds[idx]))
            container.setOnClickListener { onSlotClick?.invoke(idx + 1) }
            SlotViews(container, bar, code, name)
        }
    }

    fun render(state: QuickVoiceSlotsUiState, isLightTheme: Boolean) {
        QuickModuleStyle.applyCardChrome(this, dividerView, isLightTheme)

        val blocked = state.btLocalFileBlocked
        val byIndex = HashMap<Int, QuickVoiceSlotItem>(state.slots.size.coerceAtMost(SLOT_COUNT))
        for (item in state.slots) {
            if (item.slotIndex !in 1..SLOT_COUNT) continue
            byIndex.putIfAbsent(item.slotIndex, item)
        }

        val loadedCount = byIndex.values.count { it.isBound }
        val cyanColorRes = if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_tile_cyan
        val primaryTextRes = if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        val secondaryTextRes = if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        val mutedTextRes = if (isLightTheme) R.color.ic705_light_text_muted else R.color.ic705_text_muted
        val emptyBarRes = if (isLightTheme) R.color.ic705_light_quick_slot_empty_bar else R.color.ic705_quick_slot_empty_bar

        QuickModuleStyle.setTextColorRes(titleText, primaryTextRes)
        QuickModuleStyle.setText(loadedCountText, R.string.quick_voice_loaded_fmt, loadedCount)
        QuickModuleStyle.setTextColorRes(loadedCountText, secondaryTextRes)

        val hint = QuickModuleStyle.clean(state.statusHint)
        if (hint.isNotEmpty()) {
            QuickModuleStyle.setText(statusHintText, "$hint · ")
            QuickModuleStyle.setVisibility(statusHintText, true)
            QuickModuleStyle.setTextColorRes(statusHintText, cyanColorRes)
        } else {
            QuickModuleStyle.setVisibility(statusHintText, false)
        }

        for (i in 0 until SLOT_COUNT) {
            val slotIndex = i + 1
            val views = slotViews[i]
            val item = byIndex[slotIndex]
            val displayLabel = item?.let { QuickModuleStyle.clean(it.label) }.orEmpty()
            val bound = item?.isBound == true && displayLabel.isNotEmpty()
            val transmitting = !blocked && item?.isTransmitting == true

            QuickModuleStyle.setText(views.codeText, "T$slotIndex")
            if (bound) {
                QuickModuleStyle.setText(views.nameText, displayLabel)
            } else {
                QuickModuleStyle.setText(views.nameText, R.string.quick_voice_empty)
            }

            when {
                transmitting -> {
                    ThemeHelper.applyBackgroundResourceIfChanged(
                        views.container,
                        if (isLightTheme) R.drawable.bg_light_tile_active else R.drawable.bg_tile_cyan_active
                    )
                    ThemeHelper.applyBackgroundResourceIfChanged(views.bar, cyanColorRes)
                    val txTextColor = if (isLightTheme) R.color.ic705_text_primary else R.color.ic705_tile_cyan
                    QuickModuleStyle.setTextColorRes(views.codeText, txTextColor)
                    QuickModuleStyle.setTextColorRes(views.nameText, txTextColor)
                }
                bound -> {
                    ThemeHelper.applyBackgroundResourceIfChanged(
                        views.container,
                        if (isLightTheme) R.drawable.bg_light_tile_glass else R.drawable.bg_tile_glass
                    )
                    ThemeHelper.applyBackgroundResourceIfChanged(views.bar, cyanColorRes)
                    QuickModuleStyle.setTextColorRes(views.codeText, cyanColorRes)
                    QuickModuleStyle.setTextColorRes(views.nameText, primaryTextRes)
                }
                else -> {
                    ThemeHelper.applyBackgroundResourceIfChanged(
                        views.container,
                        if (isLightTheme) R.drawable.bg_light_quick_slot_empty else R.drawable.bg_quick_slot_empty
                    )
                    ThemeHelper.applyBackgroundResourceIfChanged(views.bar, emptyBarRes)
                    QuickModuleStyle.setTextColorRes(views.codeText, mutedTextRes)
                    QuickModuleStyle.setTextColorRes(views.nameText, mutedTextRes)
                }
            }

            setKeyEnabled(!blocked, views.container)
        }

        QuickModuleStyle.setVisibility(btBlockedText, blocked)
        if (blocked) {
            QuickModuleStyle.setText(btBlockedText, R.string.quick_voice_bt_blocked)
            QuickModuleStyle.setTextColorRes(
                btBlockedText,
                if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_warn
            )
        }
    }

    private fun setKeyEnabled(enabled: Boolean, view: View) {
        if (view.isEnabled != enabled) view.isEnabled = enabled
        val targetAlpha = if (enabled) 1f else DISABLED_ALPHA
        if (view.alpha != targetAlpha) view.alpha = targetAlpha
    }

    companion object {
        const val SLOT_COUNT = 6

        private val slotIds = intArrayOf(
            R.id.quickVoiceSlot1,
            R.id.quickVoiceSlot2,
            R.id.quickVoiceSlot3,
            R.id.quickVoiceSlot4,
            R.id.quickVoiceSlot5,
            R.id.quickVoiceSlot6
        )

        private val slotBarIds = intArrayOf(
            R.id.quickVoiceSlotBar1,
            R.id.quickVoiceSlotBar2,
            R.id.quickVoiceSlotBar3,
            R.id.quickVoiceSlotBar4,
            R.id.quickVoiceSlotBar5,
            R.id.quickVoiceSlotBar6
        )

        private val slotCodeIds = intArrayOf(
            R.id.quickVoiceSlotCode1,
            R.id.quickVoiceSlotCode2,
            R.id.quickVoiceSlotCode3,
            R.id.quickVoiceSlotCode4,
            R.id.quickVoiceSlotCode5,
            R.id.quickVoiceSlotCode6
        )

        private val slotNameIds = intArrayOf(
            R.id.quickVoiceSlotName1,
            R.id.quickVoiceSlotName2,
            R.id.quickVoiceSlotName3,
            R.id.quickVoiceSlotName4,
            R.id.quickVoiceSlotName5,
            R.id.quickVoiceSlotName6
        )

        private const val DISABLED_ALPHA = 0.45f

        @JvmStatic
        fun slotButtonId(slotIndex: Int): Int = slotIds.getOrNull(slotIndex - 1) ?: 0
    }
}
