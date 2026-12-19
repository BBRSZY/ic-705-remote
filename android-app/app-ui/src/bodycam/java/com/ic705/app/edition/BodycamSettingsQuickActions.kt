package com.ic705.app.edition

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ic705.app.R
import com.ic705.app.ThemeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 连接设置页执法仪专属绑定器：
 * 1. 连接模块内蓝牙 HFP 双向语音（精简 2 开关 + 默认折叠手动控制小行）；
 * 2. 「显示_反馈_省电」模块内盲操 LED、异常 3 次震动告警与户外 CPU 省电限频。
 */
object BodycamSettingsQuickActions {

    fun bind(
        activity: Activity,
        hfpContainer: ViewGroup,
        feedbackPowerContainer: ViewGroup,
        scope: CoroutineScope,
        feedbackControllerProvider: () -> BodycamHardwareFeedbackController?,
        cpuControllerProvider: () -> BodycamCpuPowerController?,
        hfpControllerProvider: () -> BodycamBluetoothHfpController?
    ) {
        val isLight = ThemeHelper.isLightTheme(activity)
        val prefs = BodycamRootPrefs.fromContext(activity)

        bindHfpSection(
            activity = activity,
            container = hfpContainer,
            isLight = isLight,
            prefs = prefs,
            hfpControllerProvider = hfpControllerProvider
        )
        bindFeedbackPowerSection(
            activity = activity,
            container = feedbackPowerContainer,
            isLight = isLight,
            prefs = prefs,
            scope = scope,
            feedbackControllerProvider = feedbackControllerProvider,
            cpuControllerProvider = cpuControllerProvider
        )
    }

    private fun bindHfpSection(
        activity: Activity,
        container: ViewGroup,
        isLight: Boolean,
        prefs: BodycamRootPrefs,
        hfpControllerProvider: () -> BodycamBluetoothHfpController?
    ) {
        container.removeAllViews()
        val root = LayoutInflater.from(activity)
            .inflate(R.layout.view_bodycam_hfp_settings, container, false)

        val checkHfpAutoAudio = root.findViewById<CheckBox>(R.id.checkBodycamHfpAutoAudio)
        val checkAutoSyncModInput = root.findViewById<CheckBox>(R.id.checkBodycamAutoSyncModInput)
        val manualHeaderRow = root.findViewById<View>(R.id.bodycamHfpManualHeaderRow)
        val manualTitleText = root.findViewById<TextView>(R.id.bodycamHfpManualTitleText)
        val manualArrowText = root.findViewById<TextView>(R.id.bodycamHfpManualArrowText)
        val manualContainer = root.findViewById<View>(R.id.bodycamHfpManualContainer)
        val hfpStatusText = root.findViewById<TextView>(R.id.bodycamHfpStatusText)
        val hfpConnectBtn = root.findViewById<Button>(R.id.bodycamHfpConnectAudioButton)
        val hfpDisconnectBtn = root.findViewById<Button>(R.id.bodycamHfpDisconnectAudioButton)
        val hfpRefreshBtn = root.findViewById<Button>(R.id.bodycamHfpRefreshButton)

        var manualExpanded = false
        var suppressHfpAutoCheck = false

        fun renderManualExpandState() {
            manualContainer.visibility = if (manualExpanded) View.VISIBLE else View.GONE
            manualArrowText.text = if (manualExpanded) "▲" else "▼"
        }

        fun applyManualHeaderTheme() {
            manualHeaderRow.setBackgroundResource(
                if (isLight) R.color.ic705_light_bar_sub else R.color.ic705_bar_sub
            )
            manualTitleText.setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (isLight) R.color.ic705_light_text_primary else R.color.ic705_text_primary
                )
            )
            manualArrowText.setTextColor(
                ContextCompat.getColor(activity, R.color.ic705_accent)
            )
        }

        fun renderHfpState(hfp: BodycamHfpUiState) {
            suppressHfpAutoCheck = true
            checkHfpAutoAudio.isChecked = hfp.autoConnectAudio
            checkAutoSyncModInput.isChecked = hfp.autoSyncDataOffMod
            suppressHfpAutoCheck = false
            hfpStatusText.text = hfp.formatSummary()
            val connectedAudio = hfp.audioState == BodycamBluetoothHfpController.STATE_AUDIO_CONNECTED
            ThemeHelper.styleToggleButton(hfpConnectBtn, connectedAudio, isLight)
            ThemeHelper.styleToggleButton(hfpDisconnectBtn, !connectedAudio, isLight)
            ThemeHelper.styleToggleButton(hfpRefreshBtn, false, isLight)
        }

        checkHfpAutoAudio.isChecked = prefs.loadHfpAutoConnectAudio()
        checkAutoSyncModInput.isChecked = prefs.loadAutoSyncDataOffMod()
        renderManualExpandState()

        manualHeaderRow.setOnClickListener {
            manualExpanded = !manualExpanded
            renderManualExpandState()
        }
        checkHfpAutoAudio.setOnCheckedChangeListener { _, isChecked ->
            if (suppressHfpAutoCheck) return@setOnCheckedChangeListener
            prefs.saveHfpAutoConnectAudio(isChecked)
            hfpControllerProvider()?.setAutoConnectAudio(isChecked)
        }
        checkAutoSyncModInput.setOnCheckedChangeListener { _, isChecked ->
            if (suppressHfpAutoCheck) return@setOnCheckedChangeListener
            prefs.saveAutoSyncDataOffMod(isChecked)
            hfpControllerProvider()?.setAutoSyncDataOffMod(isChecked)
        }
        hfpConnectBtn.setOnClickListener {
            hfpControllerProvider()?.connectAudioManual()
        }
        hfpDisconnectBtn.setOnClickListener {
            hfpControllerProvider()?.disconnectAudioManual()
        }
        hfpRefreshBtn.setOnClickListener {
            hfpControllerProvider()?.refreshState()
        }

        container.addView(root)
        container.visibility = View.VISIBLE

        val initialHfpState = hfpControllerProvider()?.uiState?.value ?: BodycamHfpUiState(
            autoConnectAudio = prefs.loadHfpAutoConnectAudio(),
            autoSyncDataOffMod = prefs.loadAutoSyncDataOffMod()
        )
        root.post {
            applyManualHeaderTheme()
            renderHfpState(initialHfpState)
        }

        val compActivity = activity as? ComponentActivity
        val hfpCtrl = hfpControllerProvider()
        if (compActivity != null && hfpCtrl != null) {
            compActivity.lifecycleScope.launch {
                compActivity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch {
                        hfpCtrl.uiState.collect { hfpState ->
                            renderHfpState(hfpState)
                        }
                    }
                    launch {
                        hfpCtrl.feedback.collect { msg ->
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun bindFeedbackPowerSection(
        activity: Activity,
        container: ViewGroup,
        isLight: Boolean,
        prefs: BodycamRootPrefs,
        scope: CoroutineScope,
        feedbackControllerProvider: () -> BodycamHardwareFeedbackController?,
        cpuControllerProvider: () -> BodycamCpuPowerController?
    ) {
        container.removeAllViews()
        val root = LayoutInflater.from(activity)
            .inflate(R.layout.view_bodycam_feedback_power, container, false)

        val checkLed = root.findViewById<CheckBox>(R.id.checkBodycamLedFeedback)
        val checkVib = root.findViewById<CheckBox>(R.id.checkBodycamAlarmVibrate)
        val testButton = root.findViewById<Button>(R.id.bodycamTestFeedbackButton)
        val btnStd = root.findViewById<Button>(R.id.bodycamCpuStandardButton)
        val btnBal = root.findViewById<Button>(R.id.bodycamCpuBalancedButton)
        val btnExt = root.findViewById<Button>(R.id.bodycamCpuExtremeButton)
        val cpuStatusText = root.findViewById<TextView>(R.id.bodycamCpuStatusText)

        var selectedProfile = prefs.loadCpuPowerProfile()

        fun renderCpuButtons(activeProfile: BodycamCpuPowerProfile) {
            ThemeHelper.styleToggleButton(btnStd, activeProfile == BodycamCpuPowerProfile.STANDARD, isLight)
            ThemeHelper.styleToggleButton(btnBal, activeProfile == BodycamCpuPowerProfile.BALANCED, isLight)
            ThemeHelper.styleToggleButton(btnExt, activeProfile == BodycamCpuPowerProfile.EXTREME, isLight)
        }

        checkLed.isChecked = prefs.loadLedFeedbackEnabled()
        checkVib.isChecked = prefs.loadAlarmVibrateEnabled()

        checkLed.setOnCheckedChangeListener { _, isChecked ->
            prefs.saveLedFeedbackEnabled(isChecked)
            feedbackControllerProvider()?.setOptions(
                ledFeedbackEnabled = isChecked,
                alarmVibrateEnabled = checkVib.isChecked
            )
        }

        checkVib.setOnCheckedChangeListener { _, isChecked ->
            prefs.saveAlarmVibrateEnabled(isChecked)
            feedbackControllerProvider()?.setOptions(
                ledFeedbackEnabled = checkLed.isChecked,
                alarmVibrateEnabled = isChecked
            )
        }

        testButton.setOnClickListener {
            val ctrl = feedbackControllerProvider()
            if (ctrl == null) {
                Toast.makeText(activity, "硬件反馈尚未初始化", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ctrl.runSelfTest()
            Toast.makeText(activity, "演示：蓝(待机)→绿(收信)→红(发射)→红闪3次+3震", Toast.LENGTH_SHORT).show()
        }

        fun onSelectCpuProfile(target: BodycamCpuPowerProfile) {
            selectedProfile = target
            prefs.saveCpuPowerProfile(target)
            renderCpuButtons(target)
            cpuStatusText.text = "正在切换至 ${target.shortLabel} ..."
            scope.launch {
                val status = withContext(Dispatchers.IO) {
                    cpuControllerProvider()?.applyProfile(target)
                }
                if (status != null) {
                    cpuStatusText.text = status.detailMessage
                    Toast.makeText(
                        activity,
                        if (status.applied) "CPU 档位已切换：${target.shortLabel}" else status.detailMessage,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        btnStd.setOnClickListener { onSelectCpuProfile(BodycamCpuPowerProfile.STANDARD) }
        btnBal.setOnClickListener { onSelectCpuProfile(BodycamCpuPowerProfile.BALANCED) }
        btnExt.setOnClickListener { onSelectCpuProfile(BodycamCpuPowerProfile.EXTREME) }

        container.addView(root)
        container.visibility = View.VISIBLE

        root.post {
            renderCpuButtons(selectedProfile)
        }
        scope.launch {
            val status = withContext(Dispatchers.IO) {
                cpuControllerProvider()?.readCurrentStatus(selectedProfile)
            }
            if (status != null) {
                cpuStatusText.text = status.detailMessage
            }
        }
    }
}
