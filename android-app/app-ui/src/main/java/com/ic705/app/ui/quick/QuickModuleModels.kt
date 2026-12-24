package com.ic705.app.ui.quick

/**
 * 主界面 4 个独立快捷模块（∂F 快扫 / 频谱寻峰 / 语音回放 / T1–T6 语音槽位）的不可变 UI 状态模型。
 *
 * 设计约束（DSJ-HECH1A1 640x960 + bodycam 1.4x 字体 + 纯软件渲染）：
 * - 模型只承载展示所需的最小数据，不持有 Context / View / 回调，便于在单元测试中零依赖构造；
 * - [statusSummary] / [topPeakSummary] / [statusHint] 由业务层预先格式化好，View 层只负责排版，
 *   避免在 onDraw/measure 期间做字符串拼接；
 * - 默认值全部为“空闲/未就绪”语义，便于组合初始状态与预览。
 */
data class QuickScanUiState(
    val dfRunning: Boolean = false,
    val favScanRunning: Boolean = false,
    val statusSummary: String = "",
    val favoriteCount: Int = 0
)

/**
 * [autoJumpEnabled] 仅在 [scopeSupported] 为 true（Wi-Fi 频谱可用）时生效；
 * 蓝牙模式下 View 层忽略该值并强制显示「自动跳频 OFF」，不留可点的假入口。
 */
data class QuickPeakUiState(
    val scopeSupported: Boolean = true,
    val sentinelEnabled: Boolean = false,
    val topPeakSummary: String = "",
    val ignoredCount: Int = 0,
    val autoJumpEnabled: Boolean = false,
    val lockStrongest: Boolean = false,
    val thresholdDelta: Int = 30
)

data class QuickReplayUiState(
    val audioSupported: Boolean = true,
    val isReplaying: Boolean = false,
    val isRecording: Boolean = false,
    val statusSummary: String = "",
    val savedCount: Int = 0,
    val bufferProgressPercent: Int = 0
)

data class QuickVoiceSlotItem(
    val slotIndex: Int,
    val label: String,
    val isBound: Boolean,
    val isTransmitting: Boolean
)

data class QuickVoiceSlotsUiState(
    val slots: List<QuickVoiceSlotItem> = emptyList(),
    val btLocalFileBlocked: Boolean = false,
    val statusHint: String = ""
)
