package com.ic705.app.edition

import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwarePttDispatcher

/**
 * 通用版外接 PTT 快捷预设定义（基于 Android 标准 KeyCode）。
 */
enum class GenericPttPreset(
    val keyCode: Int,
    val keyName: String,
    val action: CustomKeyAction,
    val displayLabel: String
) {
    VOLUME_DOWN_HOLD(
        keyCode = 25,
        keyName = "KEYCODE_VOLUME_DOWN",
        action = CustomKeyAction.PTT_HOLD,
        displayLabel = "音量减 → 按住 PTT"
    ),
    HEADSET_HOOK_TOGGLE(
        keyCode = 79,
        keyName = "KEYCODE_HEADSETHOOK",
        action = CustomKeyAction.PTT_TOGGLE,
        displayLabel = "耳机线控 → 锁定 PTT"
    ),
    VOLUME_UP_HOLD(
        keyCode = 24,
        keyName = "KEYCODE_VOLUME_UP",
        action = CustomKeyAction.PTT_HOLD,
        displayLabel = "音量加 → 按住 PTT"
    )
}

/**
 * 通用版外接 PTT 槽位预设合并辅助器（纯函数，便于单测）。
 */
object GenericPttPresetHelper {

    fun applyPresetToSlot(
        existingSlots: List<CustomSlotConfig>,
        slotIndex: Int = 1,
        preset: GenericPttPreset
    ): List<CustomSlotConfig> {
        require(slotIndex in 1..HardwarePttDispatcher.CUSTOM_SLOT_COUNT) {
            "slotIndex must be 1..${HardwarePttDispatcher.CUSTOM_SLOT_COUNT}, got $slotIndex"
        }
        val byIndex = existingSlots.associateBy { it.slotIndex }
        return (1..HardwarePttDispatcher.CUSTOM_SLOT_COUNT).map { idx ->
            val current = byIndex[idx] ?: CustomSlotConfig(idx)
            when {
                idx == slotIndex -> CustomSlotConfig(
                    slotIndex = idx,
                    keyCode = preset.keyCode,
                    keyName = preset.keyName,
                    action = preset.action
                )
                current.keyCode == preset.keyCode -> current.copy(
                    keyCode = null,
                    keyName = null
                )
                else -> current
            }
        }
    }
}
