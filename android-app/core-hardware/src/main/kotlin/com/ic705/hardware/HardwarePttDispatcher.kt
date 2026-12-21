package com.ic705.hardware

import com.ic705.protocol.state.PttSource

enum class PttKeyPath(val label: String) {
    NONE("未触发"),
    BROADCAST("厂商广播"),
    FOREGROUND_KEY("前台按键")
}

enum class CustomKeyAction(
    val id: String,
    val label: String,
    val supportsHoldRepeat: Boolean = false,
    val requiresAudio: Boolean = false
) {
    NONE("none", "无功能"),
    FREQ_UP("freq_up", "频率 +1 步进", supportsHoldRepeat = true),
    FREQ_DOWN("freq_down", "频率 -1 步进", supportsHoldRepeat = true),
    CYCLE_MODE("cycle_mode", "模式循环切换"),
    TOGGLE_RX_MUTE("rx_mute", "本地接收静音", requiresAudio = true),
    TOGGLE_PREAMP("preamp", "PRE 前置放大"),
    TOGGLE_NR("nr", "NR 降噪"),
    TOGGLE_NB("nb", "NB 噪声抑制"),
    TOGGLE_ANF("anf", "ANF 自动陷波"),
    CYCLE_ATT("att", "ATT 衰减切换"),
    CYCLE_STEP("step", "步进档位切换"),
    TOGGLE_VFO("vfo", "VFO A/B 切换"),
    TOGGLE_SPLIT("split", "SPLIT 异频开关"),
    PTT_HOLD("ptt_hold", "按住发射 PTT"),
    PTT_TOGGLE("ptt_toggle", "点按锁定发射 PTT"),
    MEMORY_CH_UP("memory_ch_up", "切换上信道"),
    MEMORY_CH_DOWN("memory_ch_down", "切换下信道"),
    TOGGLE_VFO_MEMORY("toggle_vfo_memory", "切换 VFO/MEMO"),
    TX_AUDIO_SLOT_1("tx_audio_slot_1", "语音发射 T1", requiresAudio = true),
    TX_AUDIO_SLOT_2("tx_audio_slot_2", "语音发射 T2", requiresAudio = true),
    TX_AUDIO_SLOT_3("tx_audio_slot_3", "语音发射 T3", requiresAudio = true),
    TX_AUDIO_SLOT_4("tx_audio_slot_4", "语音发射 T4", requiresAudio = true),
    TX_AUDIO_SLOT_5("tx_audio_slot_5", "语音发射 T5", requiresAudio = true),
    TX_AUDIO_SLOT_6("tx_audio_slot_6", "语音发射 T6", requiresAudio = true),
    OPEN_FAVORITES("open_favorites", "打开收藏夹"),
    TOGGLE_FAVORITE_SCAN("toggle_favorite_scan", "启停收藏扫频"),
    NEXT_FAVORITE_CHANNEL("next_favorite_channel", "切换下一收藏频点"),
    REPLAY_RECENT_15S("replay_recent_15s", "回放近 15 秒", requiresAudio = true),
    TOGGLE_QSO_RECORDING("toggle_qso_recording", "启停通联录音", requiresAudio = true),
    PEAK_JUMP_MAX("peak_jump_max", "跳至频谱最强峰"),
    PEAK_NEXT("peak_next", "切换下一频谱峰"),
    IGNORE_CURRENT_PEAK("ignore_current_peak", "忽略当前峰(60s)"),
    TOGGLE_SENTINEL("toggle_sentinel", "启停抓台哨兵"),
    TOGGLE_DF_SCAN("toggle_df_scan", "启停 ∂F 周边快扫");

    fun txAudioSlotIndexOrNull(): Int? = when (this) {
        TX_AUDIO_SLOT_1 -> 1
        TX_AUDIO_SLOT_2 -> 2
        TX_AUDIO_SLOT_3 -> 3
        TX_AUDIO_SLOT_4 -> 4
        TX_AUDIO_SLOT_5 -> 5
        TX_AUDIO_SLOT_6 -> 6
        else -> null
    }

    companion object {
        fun fromId(id: String?): CustomKeyAction =
            entries.firstOrNull { it.id == id } ?: NONE

        fun fromTxAudioSlotIndex(index: Int): CustomKeyAction? = when (index) {
            1 -> TX_AUDIO_SLOT_1
            2 -> TX_AUDIO_SLOT_2
            3 -> TX_AUDIO_SLOT_3
            4 -> TX_AUDIO_SLOT_4
            5 -> TX_AUDIO_SLOT_5
            6 -> TX_AUDIO_SLOT_6
            else -> null
        }
    }
}

enum class CustomKeyActionCategory(val title: String, val actions: List<CustomKeyAction>) {
    PTT_CONTROL(
        title = "PTT 与发射控制",
        actions = listOf(
            CustomKeyAction.PTT_HOLD,
            CustomKeyAction.PTT_TOGGLE
        )
    ),
    VOICE_TX_SLOTS(
        title = "语音发射槽位（T1–T6）",
        actions = listOf(
            CustomKeyAction.TX_AUDIO_SLOT_1,
            CustomKeyAction.TX_AUDIO_SLOT_2,
            CustomKeyAction.TX_AUDIO_SLOT_3,
            CustomKeyAction.TX_AUDIO_SLOT_4,
            CustomKeyAction.TX_AUDIO_SLOT_5,
            CustomKeyAction.TX_AUDIO_SLOT_6
        )
    ),
    FREQ_AND_CHANNEL(
        title = "频率与信道控制",
        actions = listOf(
            CustomKeyAction.FREQ_UP,
            CustomKeyAction.FREQ_DOWN,
            CustomKeyAction.CYCLE_STEP,
            CustomKeyAction.TOGGLE_VFO,
            CustomKeyAction.TOGGLE_SPLIT,
            CustomKeyAction.MEMORY_CH_UP,
            CustomKeyAction.MEMORY_CH_DOWN,
            CustomKeyAction.TOGGLE_VFO_MEMORY,
            CustomKeyAction.OPEN_FAVORITES,
            CustomKeyAction.TOGGLE_FAVORITE_SCAN,
            CustomKeyAction.NEXT_FAVORITE_CHANNEL,
            CustomKeyAction.PEAK_JUMP_MAX,
            CustomKeyAction.PEAK_NEXT,
            CustomKeyAction.IGNORE_CURRENT_PEAK,
            CustomKeyAction.TOGGLE_SENTINEL,
            CustomKeyAction.TOGGLE_DF_SCAN
        )
    ),
    LEVEL_AND_AUDIO(
        title = "电平与音量调节",
        actions = listOf(
            CustomKeyAction.TOGGLE_RX_MUTE,
            CustomKeyAction.REPLAY_RECENT_15S,
            CustomKeyAction.TOGGLE_QSO_RECORDING
        )
    ),
    MODE_AND_SYSTEM(
        title = "模式与系统快捷操作",
        actions = listOf(
            CustomKeyAction.CYCLE_MODE,
            CustomKeyAction.TOGGLE_PREAMP,
            CustomKeyAction.TOGGLE_NR,
            CustomKeyAction.TOGGLE_NB,
            CustomKeyAction.TOGGLE_ANF,
            CustomKeyAction.CYCLE_ATT
        )
    );

    companion object {
        fun categoryOf(action: CustomKeyAction): CustomKeyActionCategory? =
            entries.firstOrNull { action in it.actions }
    }
}

data class PrimaryPttConfig(
    val keyCode: Int? = null,
    val keyName: String? = null,
    val locked: Boolean = true
) {
    fun keyDisplayLabel(): String = when {
        keyCode == null -> "未绑定"
        keyName.isNullOrBlank() -> "KEY($keyCode)"
        else -> "$keyName($keyCode)"
    }
}

data class CustomSlotConfig(
    val slotIndex: Int,
    val keyCode: Int? = null,
    val keyName: String? = null,
    val action: CustomKeyAction = CustomKeyAction.NONE
) {
    init {
        require(slotIndex in 1..HardwarePttDispatcher.CUSTOM_SLOT_COUNT) {
            "slotIndex must be 1..${HardwarePttDispatcher.CUSTOM_SLOT_COUNT}, got $slotIndex"
        }
    }

    fun keyDisplayLabel(): String = when {
        keyCode == null -> "未录键"
        keyName.isNullOrBlank() -> "KEY($keyCode)"
        else -> "$keyName($keyCode)"
    }
}

data class PttKeyEvent(
    val keyCode: Int,
    val keyName: String,
    val isDown: Boolean,
    val repeatCount: Int,
    val path: PttKeyPath
)

sealed interface PttDispatchOutcome {
    data object Ignored : PttDispatchOutcome
    data object ConsumedNoAction : PttDispatchOutcome

    data class TriggerPressed(
        val source: PttSource,
        val keyCode: Int,
        val keyName: String,
        val path: PttKeyPath
    ) : PttDispatchOutcome

    data class TriggerReleased(
        val keyCode: Int,
        val keyName: String,
        val path: PttKeyPath
    ) : PttDispatchOutcome

    data class SlotLearned(
        val config: CustomSlotConfig,
        val path: PttKeyPath
    ) : PttDispatchOutcome

    data class SlotLearnRejected(
        val slotIndex: Int,
        val reason: String
    ) : PttDispatchOutcome

    data class PrimaryPttLearned(
        val config: PrimaryPttConfig,
        val path: PttKeyPath,
        val clearedSlotIndices: List<Int> = emptyList()
    ) : PttDispatchOutcome

    data class PrimaryPttLearnRejected(
        val reason: String
    ) : PttDispatchOutcome

    data class CustomActionTriggered(
        val slotIndex: Int,
        val action: CustomKeyAction,
        val keyCode: Int,
        val keyName: String,
        val path: PttKeyPath,
        val isRepeat: Boolean
    ) : PttDispatchOutcome
}

data class HardwareKeyPolicy(
    val lockPrimaryPttKey: Boolean = true,
    val primaryPttKeyCode: Int? = HardwarePttDispatcher.PRIMARY_PTT_KNOWN_CODE,
    val primaryPttKeyName: String? = HardwarePttDispatcher.PRIMARY_PTT_KEY_NAME,
    val vendorBroadcastEnabled: Boolean = true
) {
    fun defaultPrimaryPttConfig(): PrimaryPttConfig = PrimaryPttConfig(
        keyCode = primaryPttKeyCode,
        keyName = primaryPttKeyName,
        locked = lockPrimaryPttKey
    )

    fun matchesPrimaryPttKey(keyCode: Int, keyName: String): Boolean {
        val boundCode = primaryPttKeyCode ?: return false
        return keyCode == boundCode
    }

    companion object {
        val BODYCAM_DSJ_HECH1A1 = HardwareKeyPolicy(
            lockPrimaryPttKey = true,
            primaryPttKeyCode = HardwarePttDispatcher.PRIMARY_PTT_KNOWN_CODE,
            primaryPttKeyName = HardwarePttDispatcher.PRIMARY_PTT_KEY_NAME,
            vendorBroadcastEnabled = true
        )

        val GENERIC_ANDROID = HardwareKeyPolicy(
            lockPrimaryPttKey = true,
            primaryPttKeyCode = null,
            primaryPttKeyName = null,
            vendorBroadcastEnabled = false
        )
    }
}

/**
 * 阶段 6A/7A 四通道实体按键调度器（纯 JVM 可单测）：
 * - 按 [keyPolicy] 区分执法记录仪版（锁定主 PTT 286 + 启用厂商广播）与通用安卓版（不锁定 286、不启用厂商广播）；
 * - 通道 1~3 支持运行时录键绑定与清空，禁止录入保留系统键、已锁定主 PTT 键及已被其他槽位占用的键；
 * - 广播与前台 Window 双路径并发到达时做幂等去重；
 * - 点按型功能严格过滤按住重复，频率 ±1 步进支持按住连发并按 [repeatIntervalMs] 节流。
 */
class HardwarePttDispatcher(
    private val clock: () -> Long = System::currentTimeMillis,
    private val repeatIntervalMs: Long = DEFAULT_REPEAT_INTERVAL_MS,
    private val holdStartDelayMs: Long = DEFAULT_HOLD_START_DELAY_MS,
    val keyPolicy: HardwareKeyPolicy = HardwareKeyPolicy.BODYCAM_DSJ_HECH1A1
) {
    private val lock = Any()

    @Volatile
    var lastActivePath: PttKeyPath = PttKeyPath.NONE
        private set

    @Volatile
    var learningSlot: Int? = null
        private set

    @Volatile
    var learningPrimaryPtt: Boolean = false
        private set

    private var primaryPttKeyCode: Int? = keyPolicy.primaryPttKeyCode
    private var primaryPttKeyName: String? = keyPolicy.primaryPttKeyName
    private var primaryPttLocked: Boolean = keyPolicy.lockPrimaryPttKey

    private var primaryPttPressed: Boolean = false
    private var activeCustomPttSlot: Int? = null
    private var activeCustomPttIsToggle: Boolean = false

    private val slots: MutableMap<Int, CustomSlotConfig> = linkedMapOf(
        1 to CustomSlotConfig(1),
        2 to CustomSlotConfig(2),
        3 to CustomSlotConfig(3),
        4 to CustomSlotConfig(4)
    )
    private val slotPressed = mutableMapOf<Int, Boolean>()
    private val slotLastPath = mutableMapOf<Int, PttKeyPath>()
    private val pressStartedAtMs = mutableMapOf<Int, Long>()
    private val lastRepeatFiredAtMs = mutableMapOf<Int, Long>()

    val isHardwarePressed: Boolean
        get() = synchronized(lock) { primaryPttPressed || activeCustomPttSlot != null }

    /**
     * 当前是否有支持长按连发的功能侧键（如 FREQ_UP / FREQ_DOWN）处于按住状态。
     * 供上层协调器按需启停短生命周期连发协程，保持常态零空转。
     */
    fun hasActiveHoldRepeat(): Boolean = synchronized(lock) {
        slotPressed.any { (idx, isDown) ->
            isDown && slots[idx]?.action?.supportsHoldRepeat == true && slots[idx]?.keyCode != null
        }
    }

    fun getPrimaryPttConfig(): PrimaryPttConfig = synchronized(lock) {
        PrimaryPttConfig(
            keyCode = primaryPttKeyCode,
            keyName = primaryPttKeyName,
            locked = primaryPttLocked
        )
    }

    fun restorePrimaryPtt(config: PrimaryPttConfig): List<Int> = synchronized(lock) {
        primaryPttKeyCode = config.keyCode?.takeIf { it > 0 }
        primaryPttKeyName = if (primaryPttKeyCode != null) config.keyName else null
        primaryPttLocked = config.locked
        primaryPttPressed = false
        if (primaryPttLocked) {
            learningPrimaryPtt = false
        }
        val code = primaryPttKeyCode ?: return@synchronized emptyList()
        clearConflictingSlotsLocked(code)
    }

    fun setPrimaryPttLocked(locked: Boolean): PrimaryPttConfig = synchronized(lock) {
        primaryPttLocked = locked
        if (locked) {
            learningPrimaryPtt = false
        }
        PrimaryPttConfig(primaryPttKeyCode, primaryPttKeyName, primaryPttLocked)
    }

    fun startLearningPrimaryPtt(): Boolean = synchronized(lock) {
        if (primaryPttLocked) return@synchronized false
        learningSlot = null
        learningPrimaryPtt = true
        true
    }

    fun clearPrimaryPtt(): PrimaryPttConfig? = synchronized(lock) {
        if (primaryPttLocked) return@synchronized null
        learningPrimaryPtt = false
        primaryPttPressed = false
        primaryPttKeyCode = null
        primaryPttKeyName = null
        PrimaryPttConfig(null, null, primaryPttLocked)
    }

    fun getSlotConfigs(): List<CustomSlotConfig> = synchronized(lock) {
        (1..CUSTOM_SLOT_COUNT).map { slots.getValue(it) }
    }

    fun restoreSlots(configs: List<CustomSlotConfig>) {
        synchronized(lock) {
            for (cfg in configs) {
                if (cfg.slotIndex in 1..CUSTOM_SLOT_COUNT) {
                    val safe = if (cfg.keyCode != null && matchesCurrentPrimaryPttLocked(cfg.keyCode, cfg.keyName.orEmpty())) {
                        CustomSlotConfig(cfg.slotIndex, null, null, cfg.action)
                    } else {
                        cfg
                    }
                    slots[cfg.slotIndex] = safe
                }
            }
        }
    }

    fun startLearningSlot(slotIndex: Int) {
        require(slotIndex in 1..CUSTOM_SLOT_COUNT) { "slotIndex must be 1..$CUSTOM_SLOT_COUNT" }
        synchronized(lock) {
            learningPrimaryPtt = false
            learningSlot = slotIndex
        }
    }

    fun cancelLearning() {
        synchronized(lock) {
            learningSlot = null
            learningPrimaryPtt = false
        }
    }

    fun clearSlot(slotIndex: Int): CustomSlotConfig {
        require(slotIndex in 1..CUSTOM_SLOT_COUNT) { "slotIndex must be 1..$CUSTOM_SLOT_COUNT" }
        return synchronized(lock) {
            if (learningSlot == slotIndex) {
                learningSlot = null
            }
            slotPressed.remove(slotIndex)
            slotLastPath.remove(slotIndex)
            pressStartedAtMs.remove(slotIndex)
            lastRepeatFiredAtMs.remove(slotIndex)
            if (activeCustomPttSlot == slotIndex) {
                activeCustomPttSlot = null
                activeCustomPttIsToggle = false
            }
            val cleared = CustomSlotConfig(slotIndex = slotIndex, keyCode = null, keyName = null, action = CustomKeyAction.NONE)
            slots[slotIndex] = cleared
            cleared
        }
    }

    fun setSlotAction(slotIndex: Int, action: CustomKeyAction): CustomSlotConfig {
        require(slotIndex in 1..CUSTOM_SLOT_COUNT) { "slotIndex must be 1..$CUSTOM_SLOT_COUNT" }
        return synchronized(lock) {
            val cur = slots.getValue(slotIndex)
            val updated = cur.copy(action = action)
            slots[slotIndex] = updated
            if (action == CustomKeyAction.NONE ||
                (activeCustomPttSlot == slotIndex && action != CustomKeyAction.PTT_HOLD && action != CustomKeyAction.PTT_TOGGLE)
            ) {
                slotPressed.remove(slotIndex)
                pressStartedAtMs.remove(slotIndex)
                lastRepeatFiredAtMs.remove(slotIndex)
                if (activeCustomPttSlot == slotIndex) {
                    activeCustomPttSlot = null
                    activeCustomPttIsToggle = false
                }
            }
            updated
        }
    }

    fun resetPressedState() {
        synchronized(lock) {
            primaryPttPressed = false
            activeCustomPttSlot = null
            activeCustomPttIsToggle = false
            slotPressed.clear()
            slotLastPath.clear()
            pressStartedAtMs.clear()
            lastRepeatFiredAtMs.clear()
        }
    }

    fun onKeyEvent(event: PttKeyEvent, nowMs: Long = clock()): PttDispatchOutcome = synchronized(lock) {
        if (!keyPolicy.vendorBroadcastEnabled && event.path == PttKeyPath.BROADCAST) {
            return@synchronized PttDispatchOutcome.Ignored
        }
        if (learningPrimaryPtt) {
            if (!event.isDown || event.repeatCount > 0 || event.keyCode <= 0) {
                return@synchronized PttDispatchOutcome.Ignored
            }
            if (primaryPttLocked) {
                learningPrimaryPtt = false
                return@synchronized PttDispatchOutcome.PrimaryPttLearnRejected("主 PTT 已锁定，请先解锁再检测绑定")
            }
            if (event.keyCode in RESERVED_SYSTEM_KEYCODES) {
                return@synchronized PttDispatchOutcome.PrimaryPttLearnRejected(
                    "系统键(${event.keyName})不可绑定为主 PTT"
                )
            }
            primaryPttKeyCode = event.keyCode
            primaryPttKeyName = event.keyName
            primaryPttPressed = false
            learningPrimaryPtt = false
            val clearedSlots = clearConflictingSlotsLocked(event.keyCode)
            return@synchronized PttDispatchOutcome.PrimaryPttLearned(
                config = PrimaryPttConfig(primaryPttKeyCode, primaryPttKeyName, primaryPttLocked),
                path = event.path,
                clearedSlotIndices = clearedSlots
            )
        }
        val targetLearnSlot = learningSlot
        if (targetLearnSlot != null) {
            if (!event.isDown || event.repeatCount > 0 || event.keyCode <= 0) {
                return@synchronized PttDispatchOutcome.Ignored
            }
            if (event.keyCode in RESERVED_SYSTEM_KEYCODES) {
                return@synchronized PttDispatchOutcome.SlotLearnRejected(
                    targetLearnSlot,
                    "系统键(${event.keyName})不可绑定为功能通道"
                )
            }
            if (matchesCurrentPrimaryPttLocked(event.keyCode, event.keyName)) {
                val reason = if (primaryPttLocked) {
                    "主 PTT 键已锁定，不可改作通道 $targetLearnSlot"
                } else {
                    "该按键已绑定为主 PTT，请先清除或改绑主 PTT"
                }
                return@synchronized PttDispatchOutcome.SlotLearnRejected(targetLearnSlot, reason)
            }
            val conflict = slots.values.firstOrNull {
                it.slotIndex != targetLearnSlot && it.keyCode == event.keyCode
            }
            if (conflict != null) {
                return@synchronized PttDispatchOutcome.SlotLearnRejected(
                    targetLearnSlot,
                    "该按键已被通道 ${conflict.slotIndex} 占用，请先清空"
                )
            }
            val current = slots.getValue(targetLearnSlot)
            val updated = current.copy(keyCode = event.keyCode, keyName = event.keyName)
            slots[targetLearnSlot] = updated
            learningSlot = null
            return@synchronized PttDispatchOutcome.SlotLearned(updated, event.path)
        }

        if (matchesCurrentPrimaryPttLocked(event.keyCode, event.keyName)) {
            if (event.repeatCount > 0) {
                return@synchronized PttDispatchOutcome.ConsumedNoAction
            }
            if (event.isDown) {
                if (primaryPttPressed) {
                    return@synchronized PttDispatchOutcome.ConsumedNoAction
                }
                primaryPttPressed = true
                lastActivePath = event.path
                val source = if (event.path == PttKeyPath.BROADCAST) {
                    PttSource.BROADCAST
                } else {
                    PttSource.HARDWARE_KEY
                }
                return@synchronized PttDispatchOutcome.TriggerPressed(
                    source = source,
                    keyCode = event.keyCode,
                    keyName = event.keyName,
                    path = event.path
                )
            } else {
                if (!primaryPttPressed) {
                    return@synchronized PttDispatchOutcome.Ignored
                }
                primaryPttPressed = false
                return@synchronized PttDispatchOutcome.TriggerReleased(
                    keyCode = event.keyCode,
                    keyName = event.keyName,
                    path = event.path
                )
            }
        }

        val slot = slots.values.firstOrNull {
            it.keyCode != null && it.keyCode == event.keyCode && it.action != CustomKeyAction.NONE
        } ?: return@synchronized PttDispatchOutcome.Ignored

        val idx = slot.slotIndex
        if (slot.action == CustomKeyAction.PTT_HOLD || slot.action == CustomKeyAction.PTT_TOGGLE) {
            return@synchronized handleCustomPttSlotEvent(slot, event)
        }
        if (event.isDown) {
            if (event.repeatCount == 0) {
                if (slotPressed[idx] == true) {
                    return@synchronized PttDispatchOutcome.ConsumedNoAction
                }
                slotPressed[idx] = true
                slotLastPath[idx] = event.path
                pressStartedAtMs[idx] = nowMs
                lastRepeatFiredAtMs[idx] = nowMs
                return@synchronized PttDispatchOutcome.CustomActionTriggered(
                    slotIndex = idx,
                    action = slot.action,
                    keyCode = event.keyCode,
                    keyName = event.keyName,
                    path = event.path,
                    isRepeat = false
                )
            } else {
                if (!slot.action.supportsHoldRepeat) {
                    return@synchronized PttDispatchOutcome.ConsumedNoAction
                }
                val last = lastRepeatFiredAtMs[idx] ?: 0L
                if (nowMs - last < repeatIntervalMs) {
                    return@synchronized PttDispatchOutcome.ConsumedNoAction
                }
                lastRepeatFiredAtMs[idx] = nowMs
                return@synchronized PttDispatchOutcome.CustomActionTriggered(
                    slotIndex = idx,
                    action = slot.action,
                    keyCode = event.keyCode,
                    keyName = event.keyName,
                    path = event.path,
                    isRepeat = true
                )
            }
        } else {
            val wasPressed = slotPressed.remove(idx) == true
            slotLastPath.remove(idx)
            pressStartedAtMs.remove(idx)
            lastRepeatFiredAtMs.remove(idx)
            return@synchronized if (wasPressed) {
                PttDispatchOutcome.ConsumedNoAction
            } else {
                PttDispatchOutcome.Ignored
            }
        }
    }

    /**
     * 针对只发一次 DOWN/UP 而不发系统 repeatCount>0 的厂家侧键，由周期 ticker 驱动长按连发。
     */
    fun tickRepeats(nowMs: Long = clock()): List<PttDispatchOutcome.CustomActionTriggered> = synchronized(lock) {
        if (slotPressed.isEmpty()) return@synchronized emptyList()
        val out = ArrayList<PttDispatchOutcome.CustomActionTriggered>()
        for ((idx, isDown) in slotPressed) {
            if (!isDown) continue
            val slot = slots[idx] ?: continue
            if (!slot.action.supportsHoldRepeat) continue
            val keyCode = slot.keyCode ?: continue
            val startAt = pressStartedAtMs[idx] ?: continue
            val lastAt = lastRepeatFiredAtMs[idx] ?: startAt
            if (nowMs - startAt >= holdStartDelayMs && nowMs - lastAt >= repeatIntervalMs) {
                lastRepeatFiredAtMs[idx] = nowMs
                out += PttDispatchOutcome.CustomActionTriggered(
                    slotIndex = idx,
                    action = slot.action,
                    keyCode = keyCode,
                    keyName = slot.keyName ?: "KEY($keyCode)",
                    path = slotLastPath[idx] ?: PttKeyPath.FOREGROUND_KEY,
                    isRepeat = true
                )
            }
        }
        out
    }

    private fun handleCustomPttSlotEvent(slot: CustomSlotConfig, event: PttKeyEvent): PttDispatchOutcome {
        val idx = slot.slotIndex
        val isToggle = slot.action == CustomKeyAction.PTT_TOGGLE
        if (event.isDown) {
            if (event.repeatCount > 0 || slotPressed[idx] == true) {
                return PttDispatchOutcome.ConsumedNoAction
            }
            slotPressed[idx] = true
            slotLastPath[idx] = event.path
            return if (isToggle && activeCustomPttSlot == idx && activeCustomPttIsToggle) {
                activeCustomPttSlot = null
                activeCustomPttIsToggle = false
                if (!primaryPttPressed) {
                    PttDispatchOutcome.TriggerReleased(
                        keyCode = event.keyCode,
                        keyName = event.keyName,
                        path = event.path
                    )
                } else {
                    PttDispatchOutcome.ConsumedNoAction
                }
            } else if (!primaryPttPressed && activeCustomPttSlot == null) {
                activeCustomPttSlot = idx
                activeCustomPttIsToggle = isToggle
                lastActivePath = event.path
                val source = if (event.path == PttKeyPath.BROADCAST) {
                    PttSource.BROADCAST
                } else {
                    PttSource.HARDWARE_KEY
                }
                PttDispatchOutcome.TriggerPressed(
                    source = source,
                    keyCode = event.keyCode,
                    keyName = event.keyName,
                    path = event.path
                )
            } else {
                PttDispatchOutcome.ConsumedNoAction
            }
        } else {
            val wasPressed = slotPressed.remove(idx) == true
            slotLastPath.remove(idx)
            pressStartedAtMs.remove(idx)
            lastRepeatFiredAtMs.remove(idx)
            if (!wasPressed) {
                return PttDispatchOutcome.Ignored
            }
            if (!isToggle && activeCustomPttSlot == idx && !activeCustomPttIsToggle) {
                activeCustomPttSlot = null
                if (!primaryPttPressed) {
                    return PttDispatchOutcome.TriggerReleased(
                        keyCode = event.keyCode,
                        keyName = event.keyName,
                        path = event.path
                    )
                }
            }
            return PttDispatchOutcome.ConsumedNoAction
        }
    }

    private fun matchesCurrentPrimaryPttLocked(keyCode: Int, keyName: String): Boolean {
        val boundCode = primaryPttKeyCode ?: return false
        if (keyCode == boundCode) return true
        return primaryPttKeyName == PRIMARY_PTT_KEY_NAME && keyName == PRIMARY_PTT_KEY_NAME
    }

    private fun clearConflictingSlotsLocked(keyCode: Int): List<Int> {
        val cleared = mutableListOf<Int>()
        for (idx in 1..CUSTOM_SLOT_COUNT) {
            val cur = slots[idx] ?: continue
            if (cur.keyCode == keyCode) {
                slots[idx] = cur.copy(keyCode = null, keyName = null)
                slotPressed.remove(idx)
                slotLastPath.remove(idx)
                pressStartedAtMs.remove(idx)
                lastRepeatFiredAtMs.remove(idx)
                if (activeCustomPttSlot == idx) {
                    activeCustomPttSlot = null
                    activeCustomPttIsToggle = false
                }
                cleared += idx
            }
        }
        return cleared
    }

    companion object {
        const val CUSTOM_SLOT_COUNT = 4
        const val PRIMARY_PTT_KEY_NAME = "KEYCODE_PTT"
        const val PRIMARY_PTT_KNOWN_CODE = 286
        const val DEFAULT_REPEAT_INTERVAL_MS = 200L
        const val DEFAULT_HOLD_START_DELAY_MS = 350L
        private val RESERVED_SYSTEM_KEYCODES = setOf(3, 4, 26)

        fun isPrimaryPttKey(keyCode: Int, keyName: String): Boolean =
            keyName == PRIMARY_PTT_KEY_NAME || keyCode == PRIMARY_PTT_KNOWN_CODE
    }
}
