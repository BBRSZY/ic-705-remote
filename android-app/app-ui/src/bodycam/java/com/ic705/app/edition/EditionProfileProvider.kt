package com.ic705.app.edition

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.ic705.app.MainModuleVisibility
import com.ic705.app.R
import com.ic705.app.RadioSessionCoordinator
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.hardware.PttKeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 执法记录仪高度适配版（bodycam）风味提供者。
 * 后续阶段 7B 的专属快捷入口（一键唤起出厂记录仪、一键载入 173/27/89 侧键）完全收敛在 src/bodycam/ 内实现。
 */
object EditionProfileProvider {
    fun create(): AppEditionProfile = BodycamEditionProfile
}

internal object BodycamEditionProfile : AppEditionProfile {
    override val editionId: String = "bodycam"
    override val displayName: String = "执法仪版"
    override val supportsBluetoothVoice: Boolean = true
    // 蓝牙 HFP 本地音频槽位注入（AudioTrack + tinymix）已实现但暂未完成真机放行，先保持关闭门禁
    override val supportsBluetoothLocalFileTx: Boolean = false
    override val showAppChannelSubline: Boolean = false
    override val menuGridColumns: Int = 2
    override val menuGridRows: Int = 3

    private val profileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var rootShell: RootShellExecutor? = null

    @Volatile
    private var feedbackController: BodycamHardwareFeedbackController? = null

    @Volatile
    private var cpuPowerController: BodycamCpuPowerController? = null

    @Volatile
    private var globalKeyController: BodycamGlobalKeyController? = null

    @Volatile
    private var hfpController: BodycamBluetoothHfpController? = null

    @Volatile
    private var btLocalTxInjector: BodycamBluetoothLocalTxInjector? = null

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    override fun onSessionHostInitialized(
        appContext: Context,
        coordinator: RadioSessionCoordinator,
        scope: CoroutineScope
    ) {
        val prefs = BodycamRootPrefs.fromContext(appContext)
        val shell = rootShell ?: PersistentSuRootShellExecutor().also { rootShell = it }
        val cpuCtrl = cpuPowerController ?: BodycamCpuPowerController(shell).also { cpuPowerController = it }
        val fbCtrl = feedbackController ?: BodycamHardwareFeedbackController(
            shell = shell,
            vibrator = AndroidAlarmVibrator(appContext),
            scope = scope
        ).also { feedbackController = it }

        fbCtrl.setOptions(
            ledFeedbackEnabled = prefs.loadLedFeedbackEnabled(),
            alarmVibrateEnabled = prefs.loadAlarmVibrateEnabled()
        )
        fbCtrl.start(coordinator)

        val savedProfile = prefs.loadCpuPowerProfile()
        if (savedProfile != BodycamCpuPowerProfile.STANDARD) {
            scope.launch(Dispatchers.IO) {
                cpuCtrl.applyProfile(savedProfile)
            }
        }

        val keyPrefs = BodycamKeyInputPrefs.fromContext(appContext)
        val gkCtrl = globalKeyController ?: BodycamGlobalKeyController(
            coordinator = coordinator,
            dispatchMain = { block -> mainHandler.post(block) },
            dispatchMainDelayed = { delayMs, block -> mainHandler.postDelayed(block, delayMs) },
            onConfigChanged = { enabled, fnCfg, slots ->
                keyPrefs.saveGlobalKernelKeysEnabled(enabled)
                keyPrefs.saveFnKeyConfig(fnCfg)
                keyPrefs.saveComboSlots(slots)
            },
            onKernelMappingLearned = { mapping ->
                keyPrefs.saveKernelMapping(mapping)
            }
        ).also { globalKeyController = it }
        gkCtrl.restore(
            enabled = keyPrefs.loadGlobalKernelKeysEnabled(),
            fnConfig = keyPrefs.loadFnKeyConfig(),
            slots = keyPrefs.loadComboSlots(),
            learnedMappings = keyPrefs.loadKernelMappings()
        )

        val hfpCtrl = hfpController ?: BodycamBluetoothHfpController(
            coordinator = coordinator,
            shell = shell,
            scope = scope,
            initialAutoConnectAudio = prefs.loadHfpAutoConnectAudio(),
            initialAutoSyncDataOffMod = prefs.loadAutoSyncDataOffMod()
        ).also { hfpController = it }
        hfpCtrl.start(appContext)

        val injector = btLocalTxInjector ?: BodycamBluetoothLocalTxInjector(
            appContext = appContext.applicationContext,
            coordinator = coordinator,
            scope = scope,
            shell = shell
        ).also { btLocalTxInjector = it }
        coordinator.onStartBluetoothLocalFileTx = { uri, gainDb, onPreparedToTransmit, onCompleted ->
            injector.start(uri, gainDb, onPreparedToTransmit, onCompleted)
        }
        coordinator.onStopBluetoothLocalFileTx = {
            injector.stop()
        }
    }

    override fun onSessionHostShutdown() {
        btLocalTxInjector?.stop()
        btLocalTxInjector = null
        hfpController?.shutdown()
        hfpController = null
        globalKeyController?.stopReaders()
        globalKeyController = null
        feedbackController?.shutdown()
        feedbackController = null
        cpuPowerController = null
        rootShell?.close()
        rootShell = null
    }

    override fun interceptHardwareKeyEvent(event: PttKeyEvent): Boolean =
        globalKeyController?.interceptAndroidKeyEvent(event) == true

    override fun onKeyLearningCancelled() {
        globalKeyController?.cancelLearning()
    }

    override val layoutPolicy: EditionLayoutPolicy = object : EditionLayoutPolicy {
        override val defaultModuleVisibility: MainModuleVisibility = MainModuleVisibility(
            showMeters = true,
            showScope = true,
            showFunctionsAndLevels = true
        )
        override val defaultLowPerformanceMode: Boolean = true
        override val defaultScopeFps: Int = 10
        override val twoRowSideBySideQuickModules: Boolean = false
        override val compactCenteredMenuGrid: Boolean = false

        override fun applyWindowInsets(activity: Activity, rootView: View) {
            // DSJ-HECH1A1（640x960 / Android 7.1.2）使用实体/传统导航，无需额外全面屏手势安全边距
        }

        override fun applyDialogWindowInsets(
            dialog: android.app.Dialog,
            rootView: View,
            isLightTheme: Boolean
        ) {
            // DSJ-HECH1A1 保持原样全屏弹窗，不注入额外手势安全边距
        }
    }

    override val pttKeyPolicy: EditionPttKeyPolicy = object : EditionPttKeyPolicy {
        override val hardwareKeyPolicy: HardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1
        override val supportsTouchPttToggleMode: Boolean = false

        override fun formatMainHardwareStatus(
            activePathLabel: String,
            rxMuted: Boolean,
            wakeLockHeld: Boolean,
            primaryPtt: PrimaryPttConfig
        ): String {
            val mutePart = if (rxMuted) " | 静音" else ""
            val lockPart = if (wakeLockHeld) "开" else "关"
            val pttLabel = if (primaryPtt.keyCode != null) {
                val lockTag = if (primaryPtt.locked) "锁定" else "未锁"
                "${primaryPtt.keyDisplayLabel()}$lockTag"
            } else {
                "未绑定"
            }
            return "PTT:$pttLabel/$activePathLabel$mutePart | 锁:$lockPart"
        }

        override fun formatSettingsPrimaryPttSummary(primaryPtt: PrimaryPttConfig): String {
            val lockTag = if (primaryPtt.locked) "已锁定" else "已解锁"
            return "主实体 PTT：${primaryPtt.keyDisplayLabel()}（$lockTag）"
        }
    }

    override val quickActionPolicy: EditionQuickActionPolicy = object : EditionQuickActionPolicy {
        override val showDeviceMicHint: Boolean = true
        override val deviceMicHintResId: Int = R.string.fm2018_hint
        override val micProbeFailureDetail: String =
            "[试麦] 未检测到有效语音（可能仅电路底噪或静音）；若为 DSJ-HECH1A1 请先开一次出厂记录仪激活机身麦后再退出"

        override fun bindSettingsQuickActions(
            activity: Activity,
            hfpContainer: ViewGroup,
            feedbackPowerContainer: ViewGroup,
            coordinator: RadioSessionCoordinator
        ) {
            BodycamSettingsQuickActions.bind(
                activity = activity,
                hfpContainer = hfpContainer,
                feedbackPowerContainer = feedbackPowerContainer,
                scope = profileScope,
                feedbackControllerProvider = { feedbackController },
                cpuControllerProvider = { cpuPowerController },
                hfpControllerProvider = { hfpController }
            )
        }

        override fun bindFeatureQuickActions(
            activity: Activity,
            container: ViewGroup,
            globalKeysContainer: ViewGroup,
            coordinator: RadioSessionCoordinator
        ) {
            container.removeAllViews()
            container.visibility = View.GONE
            BodycamFeatureQuickActions.bind(
                activity = activity,
                container = globalKeysContainer,
                coordinator = coordinator,
                globalKeyControllerProvider = { globalKeyController }
            )
        }
    }
}
