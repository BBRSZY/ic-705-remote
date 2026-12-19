package com.ic705.app.edition

import android.content.Context
import android.content.SharedPreferences
import com.ic705.hardware.CustomKeyAction

data class BodycamFnKeyConfig(
    val keyCode: Int? = null,
    val keyName: String? = null
) {
    fun keyDisplayLabel(): String = when {
        keyCode == null -> "未录键"
        keyName.isNullOrBlank() -> "KEY($keyCode)"
        else -> "$keyName($keyCode)"
    }
}

data class BodycamComboSlotConfig(
    val slotIndex: Int,
    val keyCode: Int? = null,
    val keyName: String? = null,
    val action: CustomKeyAction = CustomKeyAction.NONE
) {
    fun keyDisplayLabel(): String = when {
        keyCode == null -> "未录键"
        keyName.isNullOrBlank() -> "KEY($keyCode)"
        else -> "$keyName($keyCode)"
    }
}

data class LearnedKernelMapping(
    val devicePath: String,
    val linuxCode: Int,
    val androidKeyCode: Int,
    val androidKeyName: String
)

/**
 * 执法仪 R2 底层全局按键、Fn 修饰键、4 通道组合键及动态内核映射持久化存储。
 */
class BodycamKeyInputPrefs(private val prefs: SharedPreferences) {

    fun loadGlobalKernelKeysEnabled(): Boolean =
        prefs.getBoolean(KEY_GLOBAL_KERNEL_KEYS_ENABLED, true)

    fun saveGlobalKernelKeysEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLOBAL_KERNEL_KEYS_ENABLED, enabled).apply()
    }

    fun loadFnKeyConfig(): BodycamFnKeyConfig {
        val code = if (prefs.contains(KEY_FN_KEY_CODE)) prefs.getInt(KEY_FN_KEY_CODE, -1) else -1
        if (code <= 0) return BodycamFnKeyConfig()
        val name = prefs.getString(KEY_FN_KEY_NAME, null)
        return BodycamFnKeyConfig(keyCode = code, keyName = name)
    }

    fun saveFnKeyConfig(config: BodycamFnKeyConfig) {
        prefs.edit().apply {
            if (config.keyCode != null) {
                putInt(KEY_FN_KEY_CODE, config.keyCode)
                putString(KEY_FN_KEY_NAME, config.keyName ?: "KEY(${config.keyCode})")
            } else {
                remove(KEY_FN_KEY_CODE)
                remove(KEY_FN_KEY_NAME)
            }
        }.apply()
    }

    fun loadComboSlots(): List<BodycamComboSlotConfig> =
        (1..COMBO_SLOT_COUNT).map { idx ->
            val code = if (prefs.contains(comboCodeKey(idx))) prefs.getInt(comboCodeKey(idx), -1) else -1
            val validCode = if (code > 0) code else null
            val name = if (validCode != null) prefs.getString(comboNameKey(idx), null) else null
            val action = CustomKeyAction.fromId(prefs.getString(comboActionKey(idx), null))
            BodycamComboSlotConfig(
                slotIndex = idx,
                keyCode = validCode,
                keyName = name,
                action = action
            )
        }

    fun saveComboSlots(slots: List<BodycamComboSlotConfig>) {
        prefs.edit().apply {
            for (slot in slots) {
                if (slot.keyCode != null) {
                    putInt(comboCodeKey(slot.slotIndex), slot.keyCode)
                    putString(comboNameKey(slot.slotIndex), slot.keyName ?: "KEY(${slot.keyCode})")
                } else {
                    remove(comboCodeKey(slot.slotIndex))
                    remove(comboNameKey(slot.slotIndex))
                }
                putString(comboActionKey(slot.slotIndex), slot.action.id)
            }
        }.apply()
    }

    fun saveKernelMapping(mapping: LearnedKernelMapping) {
        val mapKey = "$KEY_KERNEL_MAP_PREFIX${mapping.devicePath}|${mapping.linuxCode}"
        prefs.edit()
            .putString(mapKey, "${mapping.androidKeyCode}|${mapping.androidKeyName}")
            .apply()
    }

    fun loadKernelMappings(): List<LearnedKernelMapping> {
        val out = mutableListOf<LearnedKernelMapping>()
        for ((k, v) in prefs.all) {
            if (!k.startsWith(KEY_KERNEL_MAP_PREFIX)) continue
            val rawVal = v as? String ?: continue
            val keyParts = k.removePrefix(KEY_KERNEL_MAP_PREFIX).split('|')
            val valParts = rawVal.split('|', limit = 2)
            if (keyParts.size == 2 && valParts.size == 2) {
                val linuxCode = keyParts[1].toIntOrNull() ?: continue
                val androidCode = valParts[0].toIntOrNull() ?: continue
                out += LearnedKernelMapping(
                    devicePath = keyParts[0],
                    linuxCode = linuxCode,
                    androidKeyCode = androidCode,
                    androidKeyName = valParts[1]
                )
            }
        }
        return out
    }

    private fun comboCodeKey(idx: Int) = "${KEY_COMBO_PREFIX}${idx}_code"
    private fun comboNameKey(idx: Int) = "${KEY_COMBO_PREFIX}${idx}_name"
    private fun comboActionKey(idx: Int) = "${KEY_COMBO_PREFIX}${idx}_action"

    companion object {
        const val COMBO_SLOT_COUNT = 4
        private const val PREFS_NAME = "ic705_bodycam_r2_prefs"
        private const val KEY_GLOBAL_KERNEL_KEYS_ENABLED = "global_kernel_keys_enabled"
        private const val KEY_FN_KEY_CODE = "fn_key_code"
        private const val KEY_FN_KEY_NAME = "fn_key_name"
        private const val KEY_COMBO_PREFIX = "combo_slot_"
        private const val KEY_KERNEL_MAP_PREFIX = "kernel_map_"

        fun fromContext(context: Context): BodycamKeyInputPrefs =
            BodycamKeyInputPrefs(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
    }
}
