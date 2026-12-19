package com.ic705.app

import android.content.Context
import android.content.SharedPreferences
import com.ic705.audio.TxAudioSourceKind
import com.ic705.audio.TxPcmProcessor
import com.ic705.hardware.CustomKeyAction
import com.ic705.hardware.CustomSlotConfig
import com.ic705.hardware.HardwarePttDispatcher
import com.ic705.hardware.PrimaryPttConfig
import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.transport.TransportKind
import kotlin.math.roundToLong

/**
 * 极简键值存储抽象：Android 端由 [SharedPreferencesStorage] 实现，
 * JVM 单元测试可用内存 Map 直接验证持久化与恢复逻辑。
 */
interface KeyValueStorage {
    fun getString(key: String, defaultValue: String?): String?
    fun putString(key: String, value: String?)
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun contains(key: String): Boolean
    fun remove(key: String)
}

class SharedPreferencesStorage(
    private val prefs: SharedPreferences
) : KeyValueStorage {
    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

data class MainModuleVisibility(
    val showMeters: Boolean = false,
    val showScope: Boolean = true,
    val showFunctionsAndLevels: Boolean = true,
    val showTouchPtt: Boolean = true
)

data class TxMeterPrefs(
    val count: Int = 2,
    val selectedIds: List<MeterId> = listOf(MeterId.POWER, MeterId.SWR)
)

enum class ControlLevelItem(val id: String, val label: String) {
    AF("af", "AF"),
    RF("rf", "RF"),
    SQL("sql", "SQL"),
    PWR("pwr", "PWR")
}

data class ControlLevelPrefs(
    val count: Int = 4,
    val selectedItems: List<ControlLevelItem> = ControlLevelItem.entries
)

data class WifiConnectionPrefs(
    val host: String = "",
    val port: Int = 50001,
    val user: String = "",
    val password: String = "",
    val civAddressHex: String = "A4"
) {
    fun parsedCivAddressOrNull(): Int? {
        val cleaned = civAddressHex.trim()
            .removePrefix("0x")
            .removePrefix("0X")
        val value = cleaned.toIntOrNull(16) ?: return null
        return value.takeIf { it in 0x01..0xDF }
    }
}

data class LastConnectionPrefs(
    val kind: TransportKind = TransportKind.WIFI_UDP,
    val btAddress: String = "",
    val btName: String = ""
)

enum class WifiConnectionPreset(
    val label: String,
    val host: String,
    val port: Int = 50001
) {
    IC705_AP("机内热点", "192.168.59.1", 50001),
    LAN_DEFAULT("局域网", "", 50001)
}

enum class ScopeFpsOption(val fps: Int) {
    FPS_30(30),
    FPS_20(20),
    FPS_15(15),
    FPS_10(10),
    FPS_5(5);

    val intervalMs: Long
        get() = (1000.0 / fps).roundToLong().coerceAtLeast(1L)

    val label: String
        get() = "$fps fps"

    companion object {
        fun fromFps(fps: Int, fallback: Int = 20): ScopeFpsOption =
            entries.firstOrNull { it.fps == fps }
                ?: entries.firstOrNull { it.fps == fallback }
                ?: FPS_20
    }
}

enum class AppThemeMode(val id: String, val label: String) {
    DARK("dark", "深色"),
    LIGHT("light", "亮色");

    companion object {
        fun fromId(id: String?): AppThemeMode =
            entries.firstOrNull { it.id == id } ?: DARK
    }
}

data class TxAudioSlotConfig(
    val slotIndex: Int,
    val uri: String? = null,
    val displayName: String? = null
) {
    fun isBound(): Boolean = !uri.isNullOrBlank()

    fun shortLabel(): String = displayName?.takeIf { it.isNotBlank() } ?: "未设置"
}

/**
 * 阶段 6B/7A 统一配置仓库：收敛主界面 3 模块显隐、Wi-Fi/蓝牙连接配置与 1~3 号侧键持久化。
 */
class AppSettingsStore(private val storage: KeyValueStorage) {

    fun loadModuleVisibility(
        defaults: MainModuleVisibility = MainModuleVisibility()
    ): MainModuleVisibility = MainModuleVisibility(
        showMeters = storage.getBoolean(KEY_SHOW_METERS, defaults.showMeters),
        showScope = storage.getBoolean(KEY_SHOW_SCOPE, defaults.showScope),
        showFunctionsAndLevels = storage.getBoolean(KEY_SHOW_CONTROLS, defaults.showFunctionsAndLevels),
        showTouchPtt = storage.getBoolean(KEY_SHOW_TOUCH_PTT, defaults.showTouchPtt)
    )

    fun saveModuleVisibility(visibility: MainModuleVisibility) {
        storage.putBoolean(KEY_SHOW_METERS, visibility.showMeters)
        storage.putBoolean(KEY_SHOW_SCOPE, visibility.showScope)
        storage.putBoolean(KEY_SHOW_CONTROLS, visibility.showFunctionsAndLevels)
        storage.putBoolean(KEY_SHOW_TOUCH_PTT, visibility.showTouchPtt)
    }

    fun loadWifiPrefs(): WifiConnectionPrefs = WifiConnectionPrefs(
        host = storage.getString(KEY_HOST, "") ?: "",
        port = storage.getInt(KEY_PORT, 50001),
        user = storage.getString(KEY_USER, "") ?: "",
        password = storage.getString(KEY_PASSWORD, "") ?: "",
        civAddressHex = storage.getString(KEY_CIV_ADDR, "%02X".format(CivFrame.ADDRESS_IC705))
            ?: "%02X".format(CivFrame.ADDRESS_IC705)
    )

    fun saveWifiPrefs(prefs: WifiConnectionPrefs) {
        storage.putString(KEY_HOST, prefs.host)
        storage.putInt(KEY_PORT, prefs.port)
        storage.putString(KEY_USER, prefs.user)
        storage.putString(KEY_PASSWORD, prefs.password)
        storage.putString(KEY_CIV_ADDR, prefs.civAddressHex.trim().uppercase())
    }

    fun loadLastConnection(): LastConnectionPrefs {
        val kindName = storage.getString(KEY_LAST_KIND, TransportKind.WIFI_UDP.name)
        val kind = TransportKind.entries.firstOrNull { it.name == kindName } ?: TransportKind.WIFI_UDP
        return LastConnectionPrefs(
            kind = kind,
            btAddress = storage.getString(KEY_LAST_BT_ADDR, "") ?: "",
            btName = storage.getString(KEY_LAST_BT_NAME, "") ?: ""
        )
    }

    fun saveLastConnection(last: LastConnectionPrefs) {
        storage.putString(KEY_LAST_KIND, last.kind.name)
        storage.putString(KEY_LAST_BT_ADDR, last.btAddress)
        storage.putString(KEY_LAST_BT_NAME, last.btName)
    }

    fun loadTouchPttToggleMode(): Boolean =
        storage.getBoolean(KEY_TOUCH_PTT_TOGGLE_MODE, false)

    fun saveTouchPttToggleMode(enabled: Boolean) {
        storage.putBoolean(KEY_TOUCH_PTT_TOGGLE_MODE, enabled)
    }

    fun loadThemeMode(): AppThemeMode =
        AppThemeMode.fromId(storage.getString(KEY_THEME_MODE, AppThemeMode.DARK.id))

    fun saveThemeMode(mode: AppThemeMode) {
        storage.putString(KEY_THEME_MODE, mode.id)
    }

    fun loadMicPrewarmEnabled(): Boolean =
        storage.getBoolean(KEY_MIC_PREWARM, false)

    fun saveMicPrewarmEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_MIC_PREWARM, enabled)
    }

    fun loadTxMeterPrefs(): TxMeterPrefs {
        val count = if (storage.getInt(KEY_TX_METER_COUNT, 2) == 3) 3 else 2
        val raw = storage.getString(KEY_TX_METER_IDS, null).orEmpty()
        val parsed = raw.split(',')
            .mapNotNull { token -> ALLOWED_TX_METERS.firstOrNull { it.name == token.trim() } }
            .distinct()
            .toMutableList()
        for (fallback in ALLOWED_TX_METERS) {
            if (parsed.size >= count) break
            if (fallback !in parsed) parsed += fallback
        }
        return TxMeterPrefs(count = count, selectedIds = parsed.take(count))
    }

    fun saveTxMeterPrefs(prefs: TxMeterPrefs) {
        val count = if (prefs.count == 3) 3 else 2
        val normalized = prefs.selectedIds
            .filter { it in ALLOWED_TX_METERS }
            .distinct()
            .toMutableList()
        for (fallback in ALLOWED_TX_METERS) {
            if (normalized.size >= count) break
            if (fallback !in normalized) normalized += fallback
        }
        storage.putInt(KEY_TX_METER_COUNT, count)
        storage.putString(KEY_TX_METER_IDS, normalized.take(count).joinToString(",") { it.name })
    }

    fun loadControlLevelPrefs(): ControlLevelPrefs {
        val count = storage.getInt(KEY_CONTROL_LEVEL_COUNT, 4).coerceIn(1, ControlLevelItem.entries.size)
        val raw = storage.getString(KEY_CONTROL_LEVEL_IDS, null).orEmpty()
        val parsed = raw.split(',')
            .mapNotNull { token -> ControlLevelItem.entries.firstOrNull { it.name == token.trim() } }
            .distinct()
            .toMutableList()
        for (fallback in ControlLevelItem.entries) {
            if (parsed.size >= count) break
            if (fallback !in parsed) parsed += fallback
        }
        return ControlLevelPrefs(count = count, selectedItems = parsed.take(count))
    }

    fun saveControlLevelPrefs(prefs: ControlLevelPrefs) {
        val count = prefs.count.coerceIn(1, ControlLevelItem.entries.size)
        val normalized = prefs.selectedItems
            .distinct()
            .toMutableList()
        for (fallback in ControlLevelItem.entries) {
            if (normalized.size >= count) break
            if (fallback !in normalized) normalized += fallback
        }
        storage.putInt(KEY_CONTROL_LEVEL_COUNT, count)
        storage.putString(KEY_CONTROL_LEVEL_IDS, normalized.take(count).joinToString(",") { it.name })
    }

    fun loadShowMainStatusBar(): Boolean =
        storage.getBoolean(KEY_SHOW_MAIN_STATUS_BAR, true)

    fun saveShowMainStatusBar(enabled: Boolean) {
        storage.putBoolean(KEY_SHOW_MAIN_STATUS_BAR, enabled)
    }

    fun loadLowPerformanceMode(defaultValue: Boolean = false): Boolean =
        storage.getBoolean(KEY_LOW_PERF_MODE, defaultValue)

    fun saveLowPerformanceMode(enabled: Boolean) {
        storage.putBoolean(KEY_LOW_PERF_MODE, enabled)
    }

    fun loadScopeFps(defaultFps: Int = 20): ScopeFpsOption =
        ScopeFpsOption.fromFps(storage.getInt(KEY_SCOPE_FPS, defaultFps), fallback = defaultFps)

    fun saveScopeFps(option: ScopeFpsOption) {
        storage.putInt(KEY_SCOPE_FPS, option.fps)
    }

    fun loadTxAudioSourceMode(supportsPlaybackBridge: Boolean = true): TxAudioSourceKind {
        val loaded = TxAudioSourceKind.fromId(storage.getString(KEY_TX_AUDIO_SOURCE_MODE, TxAudioSourceKind.MIC.id))
        return if (!supportsPlaybackBridge && loaded == TxAudioSourceKind.APP_PLAYBACK_BRIDGE) {
            TxAudioSourceKind.MIC
        } else {
            loaded
        }
    }

    fun saveTxAudioSourceMode(mode: TxAudioSourceKind) {
        storage.putString(KEY_TX_AUDIO_SOURCE_MODE, mode.id)
    }

    fun loadTxBridgeGainDb(): Int =
        storage.getInt(KEY_TX_BRIDGE_GAIN_DB, 0)
            .coerceIn(TxPcmProcessor.MIN_GAIN_DB, TxPcmProcessor.MAX_GAIN_DB)

    fun saveTxBridgeGainDb(gainDb: Int) {
        storage.putInt(
            KEY_TX_BRIDGE_GAIN_DB,
            gainDb.coerceIn(TxPcmProcessor.MIN_GAIN_DB, TxPcmProcessor.MAX_GAIN_DB)
        )
    }

    fun loadLocalAudioFileUri(): String? =
        storage.getString(KEY_LOCAL_AUDIO_URI, null)?.takeIf { it.isNotBlank() }

    fun loadLocalAudioFileName(): String? =
        storage.getString(KEY_LOCAL_AUDIO_NAME, null)?.takeIf { it.isNotBlank() }

    fun saveLocalAudioFile(uri: String?, name: String?) {
        storage.putString(KEY_LOCAL_AUDIO_URI, uri?.takeIf { it.isNotBlank() })
        storage.putString(KEY_LOCAL_AUDIO_NAME, name?.takeIf { it.isNotBlank() })
    }

    fun loadLocalAudioLoopEnabled(): Boolean =
        storage.getBoolean(KEY_LOCAL_AUDIO_LOOP, false)

    fun saveLocalAudioLoopEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_LOCAL_AUDIO_LOOP, enabled)
    }

    fun loadSelectedTxAudioSlot(): Int =
        storage.getInt(KEY_SELECTED_TX_AUDIO_SLOT, 1).coerceIn(1, TX_AUDIO_SLOT_COUNT)

    fun saveSelectedTxAudioSlot(slotIndex: Int) {
        storage.putInt(KEY_SELECTED_TX_AUDIO_SLOT, slotIndex.coerceIn(1, TX_AUDIO_SLOT_COUNT))
    }

    fun loadScanSpeedPreset(): ScanSpeedPreset =
        ScanSpeedPreset.fromId(storage.getString(KEY_FAVORITE_SCAN_SPEED, null))

    fun saveScanSpeedPreset(preset: ScanSpeedPreset) {
        storage.putString(KEY_FAVORITE_SCAN_SPEED, preset.id)
    }

    fun loadTxAudioSlots(): List<TxAudioSlotConfig> {
        val slots = (1..TX_AUDIO_SLOT_COUNT).map { idx ->
            val uri = storage.getString("${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_uri", null)
                ?.takeIf { it.isNotBlank() }
            val name = storage.getString("${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_name", null)
                ?.takeIf { it.isNotBlank() }
            TxAudioSlotConfig(
                slotIndex = idx,
                uri = uri,
                displayName = name
            )
        }.toMutableList()

        // 平滑兼容迁移：仅在首次未迁移时，若旧版单文件配置有值且 T1 为空，自动迁入 T1
        if (!slots[0].isBound() && !storage.getBoolean(KEY_TX_AUDIO_SLOTS_MIGRATED, false)) {
            val legacyUri = loadLocalAudioFileUri()
            if (!legacyUri.isNullOrBlank()) {
                val legacyName = loadLocalAudioFileName()?.let { stripFileExtension(it) } ?: "音频 1"
                val migrated = TxAudioSlotConfig(slotIndex = 1, uri = legacyUri, displayName = legacyName)
                slots[0] = migrated
                saveTxAudioSlot(migrated)
                storage.putBoolean(KEY_TX_AUDIO_SLOTS_MIGRATED, true)
            }
        }
        return slots
    }

    fun saveTxAudioSlot(slot: TxAudioSlotConfig) {
        val idx = slot.slotIndex.coerceIn(1, TX_AUDIO_SLOT_COUNT)
        val uriKey = "${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_uri"
        val nameKey = "${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_name"
        val cleanUri = slot.uri?.takeIf { it.isNotBlank() }
        val cleanName = slot.displayName?.takeIf { it.isNotBlank() }?.let { stripFileExtension(it) }
        if (cleanUri != null) {
            storage.putString(uriKey, cleanUri)
            storage.putString(nameKey, cleanName)
        } else {
            storage.remove(uriKey)
            storage.remove(nameKey)
        }
    }

    fun clearTxAudioSlot(slotIndex: Int) {
        val idx = slotIndex.coerceIn(1, TX_AUDIO_SLOT_COUNT)
        storage.remove("${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_uri")
        storage.remove("${KEY_TX_AUDIO_SLOT_PREFIX}${idx}_name")
        if (idx == 1) {
            storage.putBoolean(KEY_TX_AUDIO_SLOTS_MIGRATED, true)
        }
    }

    fun loadPrimaryPttConfig(defaults: PrimaryPttConfig = PrimaryPttConfig()): PrimaryPttConfig {
        val hasSavedCode = storage.contains(KEY_PRIMARY_PTT_CODE)
        val keyCode = if (hasSavedCode) {
            storage.getInt(KEY_PRIMARY_PTT_CODE, -1).takeIf { it > 0 }
        } else {
            defaults.keyCode
        }
        val keyName = if (hasSavedCode) {
            if (keyCode != null) storage.getString(KEY_PRIMARY_PTT_NAME, null) else null
        } else {
            defaults.keyName
        }
        val locked = storage.getBoolean(KEY_PRIMARY_PTT_LOCKED, defaults.locked)
        return PrimaryPttConfig(
            keyCode = keyCode,
            keyName = keyName,
            locked = locked
        )
    }

    fun savePrimaryPttConfig(config: PrimaryPttConfig) {
        storage.putInt(KEY_PRIMARY_PTT_CODE, config.keyCode ?: -1)
        storage.putString(KEY_PRIMARY_PTT_NAME, if (config.keyCode != null) config.keyName else null)
        storage.putBoolean(KEY_PRIMARY_PTT_LOCKED, config.locked)
    }

    fun loadCustomSlots(): List<CustomSlotConfig> = (1..HardwarePttDispatcher.CUSTOM_SLOT_COUNT).map { idx ->
        val prefix = "slot_$idx"
        val code = if (storage.contains("${prefix}_code")) storage.getInt("${prefix}_code", -1) else -1
        val name = storage.getString("${prefix}_name", null)
        val action = CustomKeyAction.fromId(storage.getString("${prefix}_action", null))
        CustomSlotConfig(
            slotIndex = idx,
            keyCode = code.takeIf { it > 0 },
            keyName = name,
            action = action
        )
    }

    fun saveCustomSlots(slots: List<CustomSlotConfig>) {
        for (slot in slots) {
            val prefix = "slot_${slot.slotIndex}"
            if (slot.keyCode != null) {
                storage.putInt("${prefix}_code", slot.keyCode!!)
                storage.putString("${prefix}_name", slot.keyName)
            } else {
                storage.remove("${prefix}_code")
                storage.remove("${prefix}_name")
            }
            storage.putString("${prefix}_action", slot.action.id)
        }
    }

    companion object {
        const val PREFS_NAME = "ic705_prefs"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_USER = "user"
        private const val KEY_PASSWORD = "password"
        private const val KEY_CIV_ADDR = "civ_addr_hex"
        private const val KEY_LAST_KIND = "last_transport_kind"
        private const val KEY_LAST_BT_ADDR = "last_bt_addr"
        private const val KEY_LAST_BT_NAME = "last_bt_name"
        private const val KEY_SHOW_METERS = "show_module_meters"
        private const val KEY_SHOW_SCOPE = "show_module_scope"
        private const val KEY_SHOW_CONTROLS = "show_module_controls"
        private const val KEY_SHOW_TOUCH_PTT = "show_module_touch_ptt"
        private const val KEY_TOUCH_PTT_TOGGLE_MODE = "touch_ptt_toggle_mode"
        private const val KEY_TX_METER_COUNT = "tx_meter_count"
        private const val KEY_TX_METER_IDS = "tx_meter_ids"
        private const val KEY_THEME_MODE = "ui_theme_mode"
        private const val KEY_MIC_PREWARM = "mic_prewarm_enabled"
        private const val KEY_PRIMARY_PTT_CODE = "primary_ptt_code"
        private const val KEY_PRIMARY_PTT_NAME = "primary_ptt_name"
        private const val KEY_PRIMARY_PTT_LOCKED = "primary_ptt_locked"
        private const val KEY_CONTROL_LEVEL_COUNT = "control_level_count"
        private const val KEY_CONTROL_LEVEL_IDS = "control_level_ids"
        private const val KEY_SHOW_MAIN_STATUS_BAR = "show_main_status_bar"
        private const val KEY_LOW_PERF_MODE = "low_performance_mode"
        private const val KEY_SCOPE_FPS = "scope_fps"
        private const val KEY_TX_AUDIO_SOURCE_MODE = "tx_audio_source_mode"
        private const val KEY_TX_BRIDGE_GAIN_DB = "tx_bridge_gain_db"
        private const val KEY_LOCAL_AUDIO_URI = "local_audio_file_uri"
        private const val KEY_LOCAL_AUDIO_NAME = "local_audio_file_name"
        private const val KEY_LOCAL_AUDIO_LOOP = "local_audio_loop_enabled"
        private const val KEY_SELECTED_TX_AUDIO_SLOT = "selected_tx_audio_slot"
        private const val KEY_TX_AUDIO_SLOT_PREFIX = "tx_audio_slot_"
        private const val KEY_TX_AUDIO_SLOTS_MIGRATED = "tx_audio_slots_migrated"
        private const val KEY_FAVORITE_SCAN_SPEED = "favorite_scan_speed"
        const val TX_AUDIO_SLOT_COUNT = 6

        fun stripFileExtension(rawName: String): String {
            val trimmed = rawName.trim()
            val dot = trimmed.lastIndexOf('.')
            return if (dot > 0) trimmed.substring(0, dot) else trimmed
        }

        val ALLOWED_TX_METERS: List<MeterId> = listOf(
            MeterId.POWER,
            MeterId.SWR,
            MeterId.ALC,
            MeterId.ID,
            MeterId.VD,
            MeterId.COMP
        )

        fun fromContext(context: Context): AppSettingsStore {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return AppSettingsStore(SharedPreferencesStorage(prefs))
        }
    }
}
