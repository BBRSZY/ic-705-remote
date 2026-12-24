package com.ic705.app.edition

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.ic705.app.MainModuleVisibility
import com.ic705.app.RadioSessionCoordinator
import com.ic705.hardware.HardwareKeyPolicy
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.hardware.PttKeyEvent
import kotlinx.coroutines.CoroutineScope

/**
 * 阶段 7A 版本差异抽象：屏幕方向、默认模块显隐与全面屏安全边距策略。
 * 由各 productFlavor 目录下同名 [EditionProfileProvider] 提供实现，禁止在 main 源码里做 FLAVOR 分支判断。
 */
interface EditionLayoutPolicy {
    val defaultModuleVisibility: MainModuleVisibility
    val defaultLowPerformanceMode: Boolean
    val defaultScopeFps: Int

    /**
     * 主界面 4 组快捷模块是否按功能语义两行并列（频率搜索行 SCAN+PEAK / 音频语音行 REC+T1-T6，38%:62%）：
     * - bodycam 保持 false（两容器均为 VERTICAL，维持 SCAN → PEAK → REC → T1–T6 原序）；
     * - generic 设为 true（两容器均为 HORIZONTAL，中缝上下笔直对齐）。
     */
    val twoRowSideBySideQuickModules: Boolean
        get() = false

    /** MENU 网格是否按紧凑方正比例约束行高并垂直居中（bodycam 保持 false；generic 20:9 3×3 设为 true）。 */
    val compactCenteredMenuGrid: Boolean
        get() = false

    /** 发射多用表可选指标数量下限（bodycam 维持 2；generic 放宽为 1）。 */
    val txMeterMinCount: Int
        get() = 2

    /** 发射多用表可选指标数量上限（bodycam 维持 3；generic 放宽为 6，覆盖全部 6 项指标）。 */
    val txMeterMaxCount: Int
        get() = 3

    /** 发射多用表是否启用分段多列网格（1–3 项单列；4 项 2×2；5–6 项 3×2；bodycam 维持 false 单列原序）。 */
    val useTwoColumnTxMeterGrid: Boolean
        get() = false

    /**
     * 为全面屏/挖孔屏/底部手势条注入安全边距（7A 默认空实现，7C 在 generic 风味中独立落地）。
     */
    fun applyWindowInsets(activity: Activity, rootView: View)

    /**
     * 为全屏弹窗（4 个 IcomFullScreenPage 页面）注入全面屏/挖孔屏/底部手势条安全边距。
     * bodycam 保持默认空实现零影响；generic 委托 GenericWindowInsetsHelper.applyDialog 落地。
     */
    fun applyDialogWindowInsets(dialog: Dialog, rootView: View, isLightTheme: Boolean) {}
}

/**
 * 阶段 7A 版本差异抽象：实体 PTT、厂商广播与触屏 PTT 交互策略。
 */
interface EditionPttKeyPolicy {
    val hardwareKeyPolicy: HardwareKeyPolicy
    val supportsTouchPttToggleMode: Boolean

    fun formatMainHardwareStatus(
        activePathLabel: String,
        rxMuted: Boolean,
        wakeLockHeld: Boolean,
        primaryPtt: PrimaryPttConfig = hardwareKeyPolicy.defaultPrimaryPttConfig()
    ): String

    fun formatSettingsPrimaryPttSummary(
        primaryPtt: PrimaryPttConfig = hardwareKeyPolicy.defaultPrimaryPttConfig()
    ): String
}

fun EditionPttKeyPolicy.formatTouchPttIdleText(toggleMode: Boolean): String =
    if (supportsTouchPttToggleMode && toggleMode) "点按锁定发射 PTT" else "按住发射 PTT"

fun EditionPttKeyPolicy.formatTouchPttTransmittingText(toggleMode: Boolean, totRemainingSec: Int): String =
    if (supportsTouchPttToggleMode && toggleMode) {
        "发射中（再按停止） TOT ${totRemainingSec}s"
    } else {
        "发射中（松开停止） TOT ${totRemainingSec}s"
    }

/**
 * 阶段 7A 版本差异抽象：设备专属提示与设置页快捷扩展槽位。
 * 7B（bodycam）与 7C（generic）可各自在独立 flavor 目录向 [bindSettingsQuickActions] 注入专属控件。
 */
interface EditionQuickActionPolicy {
    val showDeviceMicHint: Boolean
    val deviceMicHintResId: Int?
    val micProbeFailureDetail: String

    fun bindSettingsQuickActions(
        activity: Activity,
        hfpContainer: ViewGroup,
        feedbackPowerContainer: ViewGroup,
        coordinator: RadioSessionCoordinator
    )

    fun bindFeatureQuickActions(
        activity: Activity,
        container: ViewGroup,
        globalKeysContainer: ViewGroup,
        coordinator: RadioSessionCoordinator
    )
}

/**
 * 单仓双风味（bodycam / generic）的统一能力画像接口。
 */
interface AppEditionProfile {
    val editionId: String
    val displayName: String
    val layoutPolicy: EditionLayoutPolicy
    val pttKeyPolicy: EditionPttKeyPolicy
    val quickActionPolicy: EditionQuickActionPolicy

    /** 蓝牙 SPP 模式下是否允许蓝牙语音（如 bodycam 的 HFP SCO 双通道语音；generic 固定 false）。 */
    val supportsBluetoothVoice: Boolean
        get() = false

    /** 蓝牙模式下是否已验证支持将本地音频文件 PCM 注入蓝牙 HFP 上行（需实测 tinymix/HAL 依据）。 */
    val supportsBluetoothLocalFileTx: Boolean
        get() = false

    /**
     * 使用 App 内置信道库时，主屏大字区上方是否显示青色副显示栏。
     * - bodycam 设为 false（主屏改为单项显示，副显示栏设为 View.GONE 回收纵向空间）；
     * - generic 设为 true（保持现有主副双行显示）。
     */
    val showAppChannelSubline: Boolean
        get() = true

    /** IC-705 MENU 磁贴网格列数（bodycam 固定 2 列，generic 默认 3 列）。 */
    val menuGridColumns: Int
        get() = 2

    /** IC-705 MENU 磁贴网格每页行数（bodycam 3 行即每页 6 格，generic 3 行即每页 9 格）。 */
    val menuGridRows: Int
        get() = 3

    fun onSessionHostInitialized(
        appContext: Context,
        coordinator: RadioSessionCoordinator,
        scope: CoroutineScope
    ) {}

    fun onSessionHostShutdown() {}

    fun interceptHardwareKeyEvent(event: PttKeyEvent): Boolean = false

    fun onKeyLearningCancelled() {}
}
