package com.ic705.app.edition

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.CustomKeyActionPickerDialog
import com.ic705.app.R
import com.ic705.app.RadioSessionCoordinator
import com.ic705.app.ThemeHelper
import kotlinx.coroutines.launch

/**
 * 「功能设置」页面中的执法仪全局物理按键与 Fn 组合键扩展卡片（默认折叠）。
 * （LED 盲操反馈、异常震动、CPU 省电限频及蓝牙 HFP 语音已迁至连接设置页）。
 */
object BodycamFeatureQuickActions {

    private data class ComboSlotRowHolder(
        val slotIndex: Int,
        val summaryText: TextView,
        val learnButton: Button,
        val actionButton: Button,
        val clearButton: Button
    )

    fun bind(
        activity: Activity,
        container: ViewGroup,
        coordinator: RadioSessionCoordinator,
        globalKeyControllerProvider: () -> BodycamGlobalKeyController?
    ) {
        container.removeAllViews()
        val root = LayoutInflater.from(activity)
            .inflate(R.layout.view_bodycam_feature_root, container, false)
        val isLight = ThemeHelper.isLightTheme(activity)

        val checkGlobalKeys = root.findViewById<CheckBox>(R.id.checkBodycamGlobalKernelKeys)
        val fnSummaryText = root.findViewById<TextView>(R.id.bodycamFnKeySummaryText)
        val fnLearnButton = root.findViewById<Button>(R.id.bodycamFnKeyLearnButton)
        val fnClearButton = root.findViewById<Button>(R.id.bodycamFnKeyClearButton)
        val comboListContainer = root.findViewById<LinearLayout>(R.id.bodycamComboListContainer)

        val keyPrefs = BodycamKeyInputPrefs.fromContext(activity)
        var suppressGlobalKeyCheck = false

        val rowHolders = buildComboSlotRows(activity, comboListContainer, isLight, globalKeyControllerProvider, coordinator)

        fun renderR2State(r2: BodycamR2UiState) {
            suppressGlobalKeyCheck = true
            checkGlobalKeys.isChecked = r2.globalKernelKeysEnabled
            suppressGlobalKeyCheck = false

            val fnLabel = r2.fnKey.keyDisplayLabel()
            fnSummaryText.text = if (r2.learningFnKey) {
                "Fn 修饰键：正在录键…请按任意侧键"
            } else {
                "Fn 修饰键：$fnLabel"
            }
            fnLearnButton.text = if (r2.learningFnKey) "取消录键" else "录 Fn 键"
            ThemeHelper.styleToggleButton(fnLearnButton, r2.learningFnKey, isLight)
            fnClearButton.isEnabled = r2.fnKey.keyCode != null

            val txSlots = coordinator.uiState.value.txAudioSlots
            for (holder in rowHolders) {
                val slot = r2.comboSlots.firstOrNull { it.slotIndex == holder.slotIndex }
                    ?: BodycamComboSlotConfig(holder.slotIndex)
                val learningThis = r2.learningComboSlot == holder.slotIndex
                val actionLabel = CustomKeyActionPickerDialog.formatActionLabel(slot.action, txSlots)
                holder.summaryText.text = if (learningThis) {
                    "组合 ${holder.slotIndex}：正在录键…请按任意目标侧键（当前：$actionLabel）"
                } else {
                    "组合 ${holder.slotIndex}：Fn + ${slot.keyDisplayLabel()} → $actionLabel"
                }
                holder.learnButton.text = if (learningThis) "取消" else "录目标键"
                ThemeHelper.styleToggleButton(holder.learnButton, learningThis, isLight)
                holder.actionButton.text = "功能：${slot.action.label}"
                holder.clearButton.isEnabled = slot.keyCode != null
            }
        }

        checkGlobalKeys.isChecked = keyPrefs.loadGlobalKernelKeysEnabled()

        checkGlobalKeys.setOnCheckedChangeListener { _, isChecked ->
            if (suppressGlobalKeyCheck) return@setOnCheckedChangeListener
            globalKeyControllerProvider()?.setGlobalEnabled(isChecked)
        }

        fnLearnButton.setOnClickListener {
            globalKeyControllerProvider()?.toggleLearnFnKey()
        }
        fnClearButton.setOnClickListener {
            globalKeyControllerProvider()?.clearFnKey()
            Toast.makeText(activity, "已清空 Fn 修饰键", Toast.LENGTH_SHORT).show()
        }

        container.addView(root)
        container.visibility = View.VISIBLE

        val initialState = globalKeyControllerProvider()?.uiState?.value ?: BodycamR2UiState(
            globalKernelKeysEnabled = keyPrefs.loadGlobalKernelKeysEnabled(),
            fnKey = keyPrefs.loadFnKeyConfig(),
            comboSlots = keyPrefs.loadComboSlots()
        )
        root.post {
            renderR2State(initialState)
        }

        val compActivity = activity as? ComponentActivity
        val gkCtrl = globalKeyControllerProvider()
        if (compActivity != null && gkCtrl != null) {
            compActivity.lifecycleScope.launch {
                compActivity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch {
                        gkCtrl.uiState.collect { r2State ->
                            renderR2State(r2State)
                        }
                    }
                    launch {
                        gkCtrl.feedback.collect { msg ->
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun buildComboSlotRows(
        activity: Activity,
        container: LinearLayout,
        isLight: Boolean,
        globalKeyControllerProvider: () -> BodycamGlobalKeyController?,
        coordinator: RadioSessionCoordinator
    ): List<ComboSlotRowHolder> {
        container.removeAllViews()
        val res = activity.resources
        val density = res.displayMetrics.density
        val gapPx = (4 * density).toInt()
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val btnTextPx = res.getDimension(R.dimen.ic705_btn_text_size)
        val minBtnHeight = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
        val textColor = ContextCompat.getColor(
            activity,
            if (isLight) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )

        val holders = mutableListOf<ComboSlotRowHolder>()
        for (idx in 1..BodycamKeyInputPrefs.COMBO_SLOT_COUNT) {
            val summaryText = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = gapPx }
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                setTextColor(textColor)
            }

            val btnRow = LinearLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = gapPx / 2 }
                orientation = LinearLayout.HORIZONTAL
            }

            fun makeCompactBtn(weight: Float, endMargin: Int, label: String): Button = Button(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    weight
                ).apply { marginEnd = endMargin }
                minHeight = minBtnHeight
                minimumHeight = minBtnHeight
                minWidth = 0
                minimumWidth = 0
                setSingleLine(true)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, btnTextPx)
                text = label
                ThemeHelper.styleToggleButton(this, active = false, isLight = isLight)
            }

            val learnBtn = makeCompactBtn(1.1f, gapPx, "录目标键")
            val actionBtn = makeCompactBtn(1.6f, gapPx, "功能：无功能")
            val clearBtn = makeCompactBtn(0.8f, 0, "清空")

            learnBtn.setOnClickListener {
                globalKeyControllerProvider()?.toggleLearnComboSlot(idx)
            }
            actionBtn.setOnClickListener {
                val gkCtrl = globalKeyControllerProvider() ?: return@setOnClickListener
                val current = gkCtrl.uiState.value.comboSlots.firstOrNull { it.slotIndex == idx }?.action
                    ?: com.ic705.hardware.CustomKeyAction.NONE
                CustomKeyActionPickerDialog.show(
                    context = activity,
                    title = "选择组合 $idx 功能",
                    currentAction = current,
                    txAudioSlots = coordinator.uiState.value.txAudioSlots,
                    isLightTheme = isLight,
                    onSelected = { selected ->
                        gkCtrl.setComboSlotAction(idx, selected)
                    }
                )
            }
            clearBtn.setOnClickListener {
                globalKeyControllerProvider()?.clearComboSlotKey(idx)
                Toast.makeText(activity, "已清空组合 $idx 目标键", Toast.LENGTH_SHORT).show()
            }

            btnRow.addView(learnBtn)
            btnRow.addView(actionBtn)
            btnRow.addView(clearBtn)

            container.addView(summaryText)
            container.addView(btnRow)
            holders += ComboSlotRowHolder(idx, summaryText, learnBtn, actionBtn, clearBtn)
        }
        return holders
    }
}
