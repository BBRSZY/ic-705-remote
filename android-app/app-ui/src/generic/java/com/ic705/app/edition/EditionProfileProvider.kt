package com.ic705.app.edition

import android.app.Activity
import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Toast
import com.ic705.app.MainModuleVisibility
import com.ic705.app.R
import com.ic705.app.RadioSessionCoordinator
import com.ic705.app.RadioSessionHost
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.PrimaryPttConfig

/**
 * 通用安卓版（generic）风味提供者。
 * 全面屏安全边距、触屏 PTT 锁定模式、外接 PTT 快捷绑定与通用音频输出路由收敛在 src/generic/ 内实现。
 */
object EditionProfileProvider {
    fun create(): AppEditionProfile = GenericEditionProfile
}

internal object GenericEditionProfile : AppEditionProfile {
    override val editionId: String = "generic"
    override val displayName: String = "通用版"
    override val showAppChannelSubline: Boolean = true
    override val menuGridColumns: Int = 3
    override val menuGridRows: Int = 3

    override val layoutPolicy: EditionLayoutPolicy = object : EditionLayoutPolicy {
        override val defaultModuleVisibility: MainModuleVisibility = MainModuleVisibility(
            showMeters = true,
            showScope = true,
            showFunctionsAndLevels = true
        )
        override val defaultLowPerformanceMode: Boolean = false
        override val defaultScopeFps: Int = 20
        override val twoRowSideBySideQuickModules: Boolean = true
        override val compactCenteredMenuGrid: Boolean = false
        override val txMeterMinCount: Int = 1
        override val txMeterMaxCount: Int = 6
        override val useTwoColumnTxMeterGrid: Boolean = true

        override fun applyWindowInsets(activity: Activity, rootView: View) {
            GenericWindowInsetsHelper.apply(activity, rootView)
        }

        override fun applyDialogWindowInsets(dialog: Dialog, rootView: View, isLightTheme: Boolean) {
            GenericWindowInsetsHelper.applyDialog(dialog, rootView, isLightTheme)
        }
    }

    override val pttKeyPolicy: EditionPttKeyPolicy = object : EditionPttKeyPolicy {
        override val hardwareKeyPolicy: HardwareKeyPolicy = HardwareKeyPolicy.GENERIC_ANDROID
        override val supportsTouchPttToggleMode: Boolean = true

        override fun formatMainHardwareStatus(
            activePathLabel: String,
            rxMuted: Boolean,
            wakeLockHeld: Boolean,
            primaryPtt: PrimaryPttConfig
        ): String {
            val mutePart = if (rxMuted) " | 静音" else ""
            val lockPart = if (wakeLockHeld) "开" else "关"
            val pttPart = if (primaryPtt.keyCode != null) primaryPtt.keyDisplayLabel() else "触屏/自定义键"
            return "PTT:$pttPart$mutePart | 锁:$lockPart"
        }

        override fun formatSettingsPrimaryPttSummary(primaryPtt: PrimaryPttConfig): String {
            val lockTag = if (primaryPtt.locked) "已锁定" else "已解锁"
            return "主实体 PTT：${primaryPtt.keyDisplayLabel()}（$lockTag）"
        }
    }

    override val quickActionPolicy: EditionQuickActionPolicy = object : EditionQuickActionPolicy {
        override val showDeviceMicHint: Boolean = false
        override val deviceMicHintResId: Int? = null
        override val micProbeFailureDetail: String =
            "[试麦] 未检测到有效语音（请检查系统麦克风权限、外接耳机状态或是否被其他通话应用占用）"

        override fun bindSettingsQuickActions(
            activity: Activity,
            hfpContainer: ViewGroup,
            feedbackPowerContainer: ViewGroup,
            coordinator: RadioSessionCoordinator
        ) {
            hfpContainer.removeAllViews()
            hfpContainer.visibility = View.GONE
            feedbackPowerContainer.removeAllViews()
            feedbackPowerContainer.visibility = View.GONE
        }

        override fun bindFeatureQuickActions(
            activity: Activity,
            container: ViewGroup,
            globalKeysContainer: ViewGroup,
            coordinator: RadioSessionCoordinator
        ) {
            globalKeysContainer.removeAllViews()
            globalKeysContainer.visibility = View.GONE
            container.removeAllViews()
            val panel = LayoutInflater.from(activity)
                .inflate(R.layout.view_generic_quick_actions, container, false)
            container.addView(panel)
            container.visibility = View.VISIBLE

            bindTouchPttModeSection(activity, panel, coordinator)
            bindExternalPttPresetSection(activity, panel, coordinator)
            bindAudioRouteSection(activity, panel)
        }
    }

    private fun bindTouchPttModeSection(
        activity: Activity,
        panel: View,
        coordinator: RadioSessionCoordinator
    ) {
        val holdBtn = panel.findViewById<Button>(R.id.genericTouchPttHoldButton)
        val toggleBtn = panel.findViewById<Button>(R.id.genericTouchPttToggleButton)

        fun renderTouchMode(toggleMode: Boolean) {
            styleToggleButton(holdBtn, !toggleMode)
            styleToggleButton(toggleBtn, toggleMode)
        }

        fun selectTouchMode(toggleMode: Boolean) {
            coordinator.setTouchPttToggleMode(toggleMode)
            renderTouchMode(toggleMode)
            val label = if (toggleMode) "点按锁定发射（再按停止）" else "按住发射（松开停止）"
            RadioSessionHost.appendLog("[通用版] 触屏 PTT 模式已切换为：$label")
            Toast.makeText(activity, "触屏 PTT：$label", Toast.LENGTH_SHORT).show()
        }

        renderTouchMode(coordinator.uiState.value.touchPttToggleMode)
        holdBtn.setOnClickListener { selectTouchMode(false) }
        toggleBtn.setOnClickListener { selectTouchMode(true) }
    }

    private fun bindExternalPttPresetSection(
        activity: Activity,
        panel: View,
        coordinator: RadioSessionCoordinator
    ) {
        val volDownBtn = panel.findViewById<Button>(R.id.genericPresetVolDownButton)
        val headsetBtn = panel.findViewById<Button>(R.id.genericPresetHeadsetButton)
        val volUpBtn = panel.findViewById<Button>(R.id.genericPresetVolUpButton)

        fun applyPreset(preset: GenericPttPreset) {
            val updated = GenericPttPresetHelper.applyPresetToSlot(
                existingSlots = coordinator.uiState.value.customSlots,
                slotIndex = 1,
                preset = preset
            )
            coordinator.restoreCustomSlots(updated)
            coordinator.setCustomSlotAction(1, preset.action)
            val msg = "已绑定通道 1：${preset.displayLabel}"
            RadioSessionHost.appendLog("[通用版] $msg")
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        }

        volDownBtn.setOnClickListener { applyPreset(GenericPttPreset.VOLUME_DOWN_HOLD) }
        headsetBtn.setOnClickListener { applyPreset(GenericPttPreset.HEADSET_HOOK_TOGGLE) }
        volUpBtn.setOnClickListener { applyPreset(GenericPttPreset.VOLUME_UP_HOLD) }
    }

    private fun bindAudioRouteSection(activity: Activity, panel: View) {
        val defaultBtn = panel.findViewById<Button>(R.id.genericRouteDefaultButton)
        val speakerBtn = panel.findViewById<Button>(R.id.genericRouteSpeakerButton)
        val earpieceBtn = panel.findViewById<Button>(R.id.genericRouteEarpieceButton)

        fun renderSelected(selected: AudioOutputRoute) {
            styleToggleButton(defaultBtn, selected == AudioOutputRoute.DEFAULT)
            styleToggleButton(speakerBtn, selected == AudioOutputRoute.SPEAKER)
            styleToggleButton(earpieceBtn, selected == AudioOutputRoute.EARPIECE)
        }

        fun selectRoute(route: AudioOutputRoute) {
            GenericAudioRouteController.saveRoute(activity, route)
            val summary = GenericAudioRouteController.applyRoute(activity, route)
            renderSelected(route)
            RadioSessionHost.appendLog("[通用版] $summary")
            Toast.makeText(activity, summary, Toast.LENGTH_SHORT).show()
        }

        val savedRoute = GenericAudioRouteController.loadSavedRoute(activity)
        renderSelected(savedRoute)
        if (savedRoute != AudioOutputRoute.DEFAULT) {
            GenericAudioRouteController.applyRoute(activity, savedRoute)
        }

        defaultBtn.setOnClickListener { selectRoute(AudioOutputRoute.DEFAULT) }
        speakerBtn.setOnClickListener { selectRoute(AudioOutputRoute.SPEAKER) }
        earpieceBtn.setOnClickListener { selectRoute(AudioOutputRoute.EARPIECE) }
    }

    private fun styleToggleButton(button: Button, active: Boolean) {
        com.ic705.app.ThemeHelper.styleToggleButton(
            button,
            active,
            com.ic705.app.ThemeHelper.isLightTheme(button.context)
        )
    }
}
