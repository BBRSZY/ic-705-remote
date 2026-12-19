package com.ic705.app

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomKeyActionCategory

/**
 * 复用 5 大类手风琴折叠弹窗：供「连接设置」侧键与 R2 组合键配置共用。
 */
object CustomKeyActionPickerDialog {

    fun formatActionLabel(
        action: CustomKeyAction,
        txSlots: List<TxAudioSlotConfig>
    ): String {
        val slotIdx = action.txAudioSlotIndexOrNull() ?: return action.label
        val boundName = txSlots.firstOrNull { it.slotIndex == slotIdx }?.shortLabel() ?: "未设置"
        return "${action.label}（$boundName）"
    }

    fun show(
        context: Context,
        title: String,
        currentAction: CustomKeyAction,
        txAudioSlots: List<TxAudioSlotConfig>,
        isLightTheme: Boolean,
        onSelected: (CustomKeyAction) -> Unit
    ) {
        val defaultCategory = CustomKeyActionCategory.categoryOf(currentAction)
        var expandedCategory: CustomKeyActionCategory? = defaultCategory

        val res = context.resources
        val density = res.displayMetrics.density
        val padPx = (10 * density).toInt()
        val gapPx = (5 * density).toInt()
        val btnTextPx = res.getDimension(R.dimen.ic705_btn_text_size)
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val minBtnHeight = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)

        val scroll = ScrollView(context).apply {
            setPadding(padPx, padPx / 2, padPx, padPx / 2)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(root)

        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton("取消", null)
            .create()

        val noneButton = Button(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gapPx }
            minHeight = minBtnHeight
            minimumHeight = minBtnHeight
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            text = if (currentAction == CustomKeyAction.NONE) "✓ 无 / 禁用（清空绑定）" else "无 / 禁用（清空绑定）"
            ThemeHelper.styleToggleButton(this, currentAction == CustomKeyAction.NONE, isLightTheme)
            setOnClickListener {
                onSelected(CustomKeyAction.NONE)
                dialog.dismiss()
            }
        }
        root.addView(noneButton)

        val categorySections = mutableListOf<Triple<CustomKeyActionCategory, TextView, LinearLayout>>()

        fun refreshAccordion() {
            for ((cat, headerTv, childContainer) in categorySections) {
                val isExpanded = cat == expandedCategory
                childContainer.visibility = if (isExpanded) View.VISIBLE else View.GONE
                val arrow = if (isExpanded) "▲" else "▼"
                headerTv.text = "$arrow  ${cat.title}"
            }
        }

        for (category in CustomKeyActionCategory.entries) {
            val header = TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = gapPx }
                setPadding(padPx, (8 * density).toInt(), padPx, (8 * density).toInt())
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(
                    if (isLightTheme) R.color.ic705_light_bar_sub else R.color.ic705_bar_sub
                )
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_accent
                    )
                )
            }

            val childContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padPx / 2, gapPx / 2, padPx / 2, gapPx / 2)
            }

            for (action in category.actions) {
                val isSelected = action == currentAction
                val label = formatActionLabel(action, txAudioSlots)
                val itemBtn = Button(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = gapPx / 2 }
                    minHeight = minBtnHeight
                    minimumHeight = minBtnHeight
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                    text = if (isSelected) "✓ $label" else label
                    ThemeHelper.styleToggleButton(this, isSelected, isLightTheme)
                    setOnClickListener {
                        onSelected(action)
                        dialog.dismiss()
                    }
                }
                childContainer.addView(itemBtn)
            }

            header.setOnClickListener {
                expandedCategory = if (expandedCategory == category) null else category
                refreshAccordion()
            }

            categorySections += Triple(category, header, childContainer)
            root.addView(header)
            root.addView(childContainer)
        }

        refreshAccordion()
        dialog.show()
    }
}
