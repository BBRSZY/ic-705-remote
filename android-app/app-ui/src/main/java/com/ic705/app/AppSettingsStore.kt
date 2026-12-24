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
import com.ic705.protocol.favorites.ChannelScanScope
import com.ic705.protocol.meter.MeterId
import com.ic705.protocol.scanner.ScanSpeedPreset
import com.ic705.protocol.scope.SpectrumPeakDetector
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
    val showMeters: Boolean = true,
    val showScope: Boolean = true,
    val showFunctionsAndLevels: Boolean = true,
    val showTouchPtt: Boolean = true,
    val showQuickScan: Boolean = true,
    val showQuickPeak: Boolean = true,
    val showQuickReplay: Boolean = true,
    val showQuickVoiceSlots: Boolean = true
)

/**
 * App 信道模式下主屏「信道名 / 接收频率」主次显示模式。
 */
enum class AppChannelPrimaryDisplay(val id: String, val label: String) {
    CHANNEL_NAME("channel_name", "信道名"),
    FREQUENCY("frequency", "接收频率");

    companion object {
        fun fromId(raw: String?): AppChannelPrimaryDisplay =
            entries.firstOrNull { it.id == raw } ?: CHANNEL_NAME

        /**
         * 纯 JVM 格式化 App 信道主屏大字与上方小字横幅。
         * 返回 `primaryText to bannerText`。
         */
        fun formatDisplay(
            groupName: String,
            channelName: String,
            formattedFreq: String,
            extraTag: String,
            mode: AppChannelPrimaryDisplay
        ): Pair<String, String> = when (mode) {
            CHANNEL_NAME -> channelName to "$groupName · $formattedFreq$extraTag"
            FREQUENCY -> formattedFreq to "$groupName · $channelName$extraTag"
        }

        /**
         * 纯 JVM 格式化 App 信道主屏大字与可选副显示栏横幅。
         * 当 [showSubline] 为 false（如 bodycam 单项显示）时，副显示栏文案返回 null，
         * 主屏大字仍按 [mode] 在信道名与接收频率间切换。
         */
        fun formatMainDisplay(
            groupName: String,
            channelName: String,
            formattedFreq: String,
            extraTag: String,
            mode: AppChannelPrimaryDisplay,
            showSubline: Boolean = true
        ): Pair<String, String?> {
            val (primary, banner) = formatDisplay(groupName, channelName, formattedFreq, extraTag, mode)
            return primary to if (showSubline) banner else null
        }
    }
}

/**
 * 主界面 5 个独立可排序模块（零动画上移/下移，兼容 bodycam 与 generic）。
 */
enum class MainPanelModule(val id: String, val label: String) {
    METERS("meters", "多用表"),
    SCOPE("scope", "频谱瀑布图"),
    CONTROLS("controls", "功能与电平"),
    QUICK_SCAN_PEAK("quick_scan_peak", "快捷扫频 / 寻峰"),
    QUICK_AUDIO_VOICE("quick_audio_voice", "快捷录音 / 语音槽");

    companion object {
        val DEFAULT_ORDER: List<MainPanelModule> = listOf(
            METERS,
            SCOPE,
            CONTROLS,
            QUICK_SCAN_PEAK,
            QUICK_AUDIO_VOICE
        )

        fun fromId(raw: String?): MainPanelModule? =
            entries.firstOrNull { it.id == raw?.trim() }

        /** 归一化模块顺序：去重、忽略未知 ID、补齐缺失模块。 */
        fun normalizeOrder(rawIds: List<String>): List<MainPanelModule> {
            val result = mutableListOf<MainPanelModule>()
            for (raw in rawIds) {
                val mod = fromId(raw) ?: continue
                if (mod !in result) result.add(mod)
            }
            for (def in DEFAULT_ORDER) {
                if (def !in result) result.add(def)
            }
            return result
        }

        fun encodeOrder(order: List<MainPanelModule>): String =
            normalizeOrder(order.map { it.id }).joinToString(",") { it.id }

        fun decodeOrder(raw: String?): List<MainPanelModule> {
            if (raw.isNullOrBlank()) return DEFAULT_ORDER
            return normalizeOrder(raw.split(","))
        }

        fun moveUp(order: List<MainPanelModule>, module: MainPanelModule): List<MainPanelModule> {
            val list = normalizeOrder(order.map { it.id }).toMutableList()
            val idx = list.indexOf(module)
            if (idx <= 0) return list
            val tmp = list[idx - 1]
            list[idx - 1] = list[idx]
            list[idx] = tmp
            return list
        }

        fun moveDown(order: List<MainPanelModule>, module: MainPanelModule): List<MainPanelModule> {
            val list = normalizeOrder(order.map { it.id }).toMutableList()
            val idx = list.indexOf(module)
            if (idx < 0 || idx >= list.lastIndex) return list
            val tmp = list[idx + 1]
            list[idx + 1] = list[idx]
            list[idx] = tmp
            return list
        }
    }
}

data class ControlsItemVisibility(
    val showPre: Boolean = true,
    val showNb: Boolean = true,
    val showNr: Boolean = true,
    val showAnf: Boolean = true,
    val showComp: Boolean = true,
    val showAtt: Boolean = true,
    val showAgc: Boolean = true,
    val showVox: Boolean = true,
    val showMoni: Boolean = true,
    val showLock: Boolean = true,
    val showAf: Boolean = true,
    val showRf: Boolean = true,
    val showSql: Boolean = true,
    val showPwr: Boolean = true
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

sealed interface WifiSettingsValidationResult {
    data class Valid(val prefs: WifiConnectionPrefs) : WifiSettingsValidationResult
    data class Invalid(val message: String) : WifiSettingsValidationResult
}

object WifiSettingsValidator {
    fun validate(
        hostRaw: String,
        portRaw: String,
        userRaw: String,
        passwordRaw: String,
        civAddressRaw: String
    ): WifiSettingsValidationResult {
        val host = hostRaw.trim()
        if (host.isEmpty()) {
            return WifiSettingsValidationResult.Invalid("请填写电台 IP")
        }
        val port = portRaw.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            return WifiSettingsValidationResult.Invalid("UDP 端口无效")
        }
        val user = userRaw.trim()
        if (user.isEmpty()) {
            return WifiSettingsValidationResult.Invalid("请填写 Wi-Fi 用户名（不可为空）")
        }
        val civHex = civAddressRaw.trim().ifEmpty { "A4" }.uppercase()
        val prefs = WifiConnectionPrefs(
            host = host,
            port = port,
            user = user,
            password = passwordRaw,
            civAddressHex = civHex
        )
        if (prefs.parsedCivAddressOrNull() == null) {
            return WifiSettingsValidationResult.Invalid("CI-V 地址格式无效（需 01~DF 十六进制）")
        }
        return WifiSettingsValidationResult.Valid(prefs)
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

data class TxTailPrefs(
    val enabled: Boolean = false,
    val modeId: String = "mdc1200",
    val timingId: String = "post",
    val signalingStandardId: String = "mdc1200",
    val mdcUnitIdHex: String = "1234",
    val mdcDurationMs: Int = 210,
    val pretimeMs: Int = 40,
    val preambleBytes: Int = 8,
    val packetCount: Int = 1,
    val postHoldMs: Int = 80,
    val dtmfCode: String = "1234",
    val fiveToneCode: String = "12345",
    val classicToneId: String = "roger",
    val callsign: String = "73",
    val cwWpm: Int = 28,
    val levelPercent: Int = 55,
    val localFileUri: String? = null,
    val localFileName: String? = null,
    val rxDecodeEnabled: Boolean = true
)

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
        showTouchPtt = storage.getBoolean(KEY_SHOW_TOUCH_PTT, defaults.showTouchPtt),
        showQuickScan = storage.getBoolean(KEY_SHOW_QUICK_SCAN, defaults.showQuickScan),
        showQuickPeak = storage.getBoolean(KEY_SHOW_QUICK_PEAK, defaults.showQuickPeak),
        showQuickReplay = storage.getBoolean(KEY_SHOW_QUICK_REPLAY, defaults.showQuickReplay),
        showQuickVoiceSlots = storage.getBoolean(KEY_SHOW_QUICK_VOICE_SLOTS, defaults.showQuickVoiceSlots)
    )

    fun saveModuleVisibility(visibility: MainModuleVisibility) {
        storage.putBoolean(KEY_SHOW_METERS, visibility.showMeters)
        storage.putBoolean(KEY_SHOW_SCOPE, visibility.showScope)
        storage.putBoolean(KEY_SHOW_CONTROLS, visibility.showFunctionsAndLevels)
        storage.putBoolean(KEY_SHOW_TOUCH_PTT, visibility.showTouchPtt)
        storage.putBoolean(KEY_SHOW_QUICK_SCAN, visibility.showQuickScan)
        storage.putBoolean(KEY_SHOW_QUICK_PEAK, visibility.showQuickPeak)
        storage.putBoolean(KEY_SHOW_QUICK_REPLAY, visibility.showQuickReplay)
        storage.putBoolean(KEY_SHOW_QUICK_VOICE_SLOTS, visibility.showQuickVoiceSlots)
    }

    fun loadMainModuleOrder(): List<MainPanelModule> =
        MainPanelModule.decodeOrder(storage.getString(KEY_MAIN_MODULE_ORDER, null))

    fun saveMainModuleOrder(order: List<MainPanelModule>) {
        storage.putString(KEY_MAIN_MODULE_ORDER, MainPanelModule.encodeOrder(order))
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
        storage.putString(KEY_HOST, prefs.host.trim())
        storage.putInt(KEY_PORT, prefs.port)
        storage.putString(KEY_USER, prefs.user.trim())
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
        storage.getBoolean(KEY_MIC_PREWARM, true)

    fun saveMicPrewarmEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_MIC_PREWARM, enabled)
    }

    fun loadPeakThresholdDelta(): Int =
        storage.getInt(KEY_PEAK_THRESHOLD_DELTA, SpectrumPeakDetector.DEFAULT_THRESHOLD_DELTA)
            .coerceIn(SpectrumPeakDetector.MIN_THRESHOLD_DELTA, SpectrumPeakDetector.MAX_THRESHOLD_DELTA)

    fun savePeakThresholdDelta(delta: Int) {
        val clamped = delta.coerceIn(
            SpectrumPeakDetector.MIN_THRESHOLD_DELTA,
            SpectrumPeakDetector.MAX_THRESHOLD_DELTA
        )
        storage.putInt(KEY_PEAK_THRESHOLD_DELTA, clamped)
    }

    fun loadSentinelAutoJumpEnabled(): Boolean =
        storage.getBoolean(KEY_SENTINEL_AUTO_JUMP, false)

    fun saveSentinelAutoJumpEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_SENTINEL_AUTO_JUMP, enabled)
    }

    fun loadSentinelAutoRecordEnabled(): Boolean =
        storage.getBoolean(KEY_SENTINEL_AUTO_RECORD, false)

    fun saveSentinelAutoRecordEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_SENTINEL_AUTO_RECORD, enabled)
    }

    fun loadAppChannelPrimaryDisplay(): AppChannelPrimaryDisplay =
        AppChannelPrimaryDisplay.fromId(storage.getString(KEY_APP_CHANNEL_PRIMARY_DISPLAY, null))

    fun saveAppChannelPrimaryDisplay(mode: AppChannelPrimaryDisplay) {
        storage.putString(KEY_APP_CHANNEL_PRIMARY_DISPLAY, mode.id)
    }

    fun loadPeakWindowStrategy(): PeakWindowStrategy =
        PeakWindowStrategy.fromId(storage.getString(KEY_PEAK_WINDOW_STRATEGY, null))

    fun savePeakWindowStrategy(strategy: PeakWindowStrategy) {
        storage.putString(KEY_PEAK_WINDOW_STRATEGY, strategy.id)
    }

    fun loadPeakDwellSeconds(): Int =
        storage.getInt(KEY_PEAK_DWELL_SECONDS, DEFAULT_PEAK_DWELL_SECONDS)
            .coerceIn(MIN_PEAK_DWELL_SECONDS, MAX_PEAK_DWELL_SECONDS)

    fun savePeakDwellSeconds(seconds: Int) {
        storage.putInt(
            KEY_PEAK_DWELL_SECONDS,
            seconds.coerceIn(MIN_PEAK_DWELL_SECONDS, MAX_PEAK_DWELL_SECONDS)
        )
    }

    fun loadTxMeterPrefs(minCount: Int = 2, maxCount: Int = 3): TxMeterPrefs {
        val lo = minCount.coerceAtLeast(1)
        val hi = maxCount.coerceIn(lo, ALLOWED_TX_METERS.size)
        val count = storage.getInt(KEY_TX_METER_COUNT, hi).coerceIn(lo, hi)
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

    fun saveTxMeterPrefs(prefs: TxMeterPrefs, minCount: Int = 2, maxCount: Int = 3) {
        val lo = minCount.coerceAtLeast(1)
        val hi = maxCount.coerceIn(lo, ALLOWED_TX_METERS.size)
        val count = prefs.count.coerceIn(lo, hi)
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
        storage.getBoolean(KEY_SHOW_MAIN_STATUS_BAR, false)

    fun saveShowMainStatusBar(enabled: Boolean) {
        storage.putBoolean(KEY_SHOW_MAIN_STATUS_BAR, enabled)
    }

    fun loadShowExpPerfMonitor(): Boolean =
        storage.getBoolean(KEY_SHOW_EXP_PERF_MONITOR, false)

    fun saveShowExpPerfMonitor(enabled: Boolean) {
        storage.putBoolean(KEY_SHOW_EXP_PERF_MONITOR, enabled)
    }

    fun loadStickyFreqBar(): Boolean =
        storage.getBoolean(KEY_STICKY_FREQ_BAR, false)

    fun saveStickyFreqBar(enabled: Boolean) {
        storage.putBoolean(KEY_STICKY_FREQ_BAR, enabled)
    }

    fun isBatteryWhitelistPromptedOnFirstLaunch(): Boolean =
        storage.getBoolean(KEY_BATTERY_WHITELIST_PROMPTED_ON_FIRST_LAUNCH, false)

    fun markBatteryWhitelistPromptedOnFirstLaunch() {
        storage.putBoolean(KEY_BATTERY_WHITELIST_PROMPTED_ON_FIRST_LAUNCH, true)
    }

    /**
     * 首次安装启动时原子判定并置位：
     * - 已触发过则返回 false；
     * - 未触发过则立即持久化置为 true（确保后续启动绝不重复弹窗），
     *   若已在省电白名单内则直接跳过返回 false，否则返回 true。
     */
    fun consumeFirstLaunchBatteryWhitelistPrompt(isAlreadyIgnored: Boolean): Boolean {
        if (isBatteryWhitelistPromptedOnFirstLaunch()) return false
        markBatteryWhitelistPromptedOnFirstLaunch()
        return !isAlreadyIgnored
    }

    fun loadAutoReconnectEnabled(): Boolean =
        storage.getBoolean(KEY_AUTO_RECONNECT_ENABLED, true)

    fun saveAutoReconnectEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_AUTO_RECONNECT_ENABLED, enabled)
    }

    fun loadControlsItemVisibility(): ControlsItemVisibility = ControlsItemVisibility(
        showPre = storage.getBoolean(KEY_CTRL_PRE, true),
        showNb = storage.getBoolean(KEY_CTRL_NB, true),
        showNr = storage.getBoolean(KEY_CTRL_NR, true),
        showAnf = storage.getBoolean(KEY_CTRL_ANF, true),
        showComp = storage.getBoolean(KEY_CTRL_COMP, true),
        showAtt = storage.getBoolean(KEY_CTRL_ATT, true),
        showAgc = storage.getBoolean(KEY_CTRL_AGC, true),
        showVox = storage.getBoolean(KEY_CTRL_VOX, true),
        showMoni = storage.getBoolean(KEY_CTRL_MONI, true),
        showLock = storage.getBoolean(KEY_CTRL_LOCK, true),
        showAf = storage.getBoolean(KEY_CTRL_AF, true),
        showRf = storage.getBoolean(KEY_CTRL_RF, true),
        showSql = storage.getBoolean(KEY_CTRL_SQL, true),
        showPwr = storage.getBoolean(KEY_CTRL_PWR, true)
    )

    fun saveControlsItemVisibility(vis: ControlsItemVisibility) {
        storage.putBoolean(KEY_CTRL_PRE, vis.showPre)
        storage.putBoolean(KEY_CTRL_NB, vis.showNb)
        storage.putBoolean(KEY_CTRL_NR, vis.showNr)
        storage.putBoolean(KEY_CTRL_ANF, vis.showAnf)
        storage.putBoolean(KEY_CTRL_COMP, vis.showComp)
        storage.putBoolean(KEY_CTRL_ATT, vis.showAtt)
        storage.putBoolean(KEY_CTRL_AGC, vis.showAgc)
        storage.putBoolean(KEY_CTRL_VOX, vis.showVox)
        storage.putBoolean(KEY_CTRL_MONI, vis.showMoni)
        storage.putBoolean(KEY_CTRL_LOCK, vis.showLock)
        storage.putBoolean(KEY_CTRL_AF, vis.showAf)
        storage.putBoolean(KEY_CTRL_RF, vis.showRf)
        storage.putBoolean(KEY_CTRL_SQL, vis.showSql)
        storage.putBoolean(KEY_CTRL_PWR, vis.showPwr)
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

    fun loadChannelScanScope(): ChannelScanScope =
        ChannelScanScope.fromId(storage.getString(KEY_CHANNEL_SCAN_SCOPE, null))

    fun saveChannelScanScope(scope: ChannelScanScope) {
        storage.putString(KEY_CHANNEL_SCAN_SCOPE, scope.id)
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

    fun loadSwrBaselineRaw(): String? =
        storage.getString(KEY_SWR_BASELINE_RAW, null)?.takeIf { it.isNotBlank() }

    fun saveSwrBaselineRaw(raw: String) {
        storage.putString(KEY_SWR_BASELINE_RAW, raw)
    }

    fun clearSwrBaseline() {
        storage.remove(KEY_SWR_BASELINE_RAW)
    }

    fun loadTxTailPrefs(): TxTailPrefs = TxTailPrefs(
        enabled = storage.getBoolean(KEY_TX_TAIL_ENABLED, false),
        modeId = storage.getString(KEY_TX_TAIL_MODE, "mdc1200") ?: "mdc1200",
        timingId = storage.getString(KEY_TX_TAIL_TIMING, "post") ?: "post",
        signalingStandardId = storage.getString(KEY_TX_TAIL_SIGNALING_STD, "mdc1200") ?: "mdc1200",
        mdcUnitIdHex = storage.getString(KEY_TX_TAIL_MDC_ID, "1234") ?: "1234",
        mdcDurationMs = storage.getInt(KEY_TX_TAIL_MDC_DURATION_MS, 210).coerceIn(170, 450),
        pretimeMs = storage.getInt(KEY_TX_TAIL_PRETIME_MS, 40).coerceIn(0, 500),
        preambleBytes = storage.getInt(KEY_TX_TAIL_PREAMBLE_BYTES, 8).coerceIn(0, 40),
        packetCount = storage.getInt(KEY_TX_TAIL_PACKET_COUNT, 1).coerceIn(1, 2),
        postHoldMs = storage.getInt(KEY_TX_TAIL_POST_HOLD_MS, 80).coerceIn(40, 200),
        dtmfCode = storage.getString(KEY_TX_TAIL_DTMF_CODE, "1234") ?: "1234",
        fiveToneCode = storage.getString(KEY_TX_TAIL_FIVE_TONE_CODE, "12345") ?: "12345",
        classicToneId = storage.getString(KEY_TX_TAIL_CLASSIC_TONE, "roger") ?: "roger",
        callsign = storage.getString(KEY_TX_TAIL_CALLSIGN, "73") ?: "73",
        cwWpm = storage.getInt(KEY_TX_TAIL_CW_WPM, 28).coerceIn(22, 32),
        levelPercent = storage.getInt(KEY_TX_TAIL_LEVEL_PERCENT, 55).coerceIn(20, 90),
        localFileUri = storage.getString(KEY_TX_TAIL_LOCAL_URI, null)?.takeIf { it.isNotBlank() },
        localFileName = storage.getString(KEY_TX_TAIL_LOCAL_NAME, null)?.takeIf { it.isNotBlank() },
        rxDecodeEnabled = storage.getBoolean(KEY_TX_TAIL_RX_DECODE, true)
    )

    fun saveTxTailPrefs(prefs: TxTailPrefs) {
        storage.putBoolean(KEY_TX_TAIL_ENABLED, prefs.enabled)
        storage.putString(KEY_TX_TAIL_MODE, prefs.modeId)
        storage.putString(KEY_TX_TAIL_TIMING, prefs.timingId)
        storage.putString(KEY_TX_TAIL_SIGNALING_STD, prefs.signalingStandardId)
        storage.putString(KEY_TX_TAIL_MDC_ID, prefs.mdcUnitIdHex.trim().uppercase())
        storage.putInt(KEY_TX_TAIL_MDC_DURATION_MS, prefs.mdcDurationMs.coerceIn(170, 450))
        storage.putInt(KEY_TX_TAIL_PRETIME_MS, prefs.pretimeMs.coerceIn(0, 500))
        storage.putInt(KEY_TX_TAIL_PREAMBLE_BYTES, prefs.preambleBytes.coerceIn(0, 40))
        storage.putInt(KEY_TX_TAIL_PACKET_COUNT, prefs.packetCount.coerceIn(1, 2))
        storage.putInt(KEY_TX_TAIL_POST_HOLD_MS, prefs.postHoldMs.coerceIn(40, 200))
        storage.putString(KEY_TX_TAIL_DTMF_CODE, prefs.dtmfCode.trim().uppercase())
        storage.putString(KEY_TX_TAIL_FIVE_TONE_CODE, prefs.fiveToneCode.trim())
        storage.putString(KEY_TX_TAIL_CLASSIC_TONE, prefs.classicToneId)
        storage.putString(KEY_TX_TAIL_CALLSIGN, prefs.callsign.trim().uppercase())
        storage.putInt(KEY_TX_TAIL_CW_WPM, prefs.cwWpm.coerceIn(22, 32))
        storage.putInt(KEY_TX_TAIL_LEVEL_PERCENT, prefs.levelPercent.coerceIn(20, 90))
        if (prefs.localFileUri.isNullOrBlank()) {
            storage.remove(KEY_TX_TAIL_LOCAL_URI)
            storage.remove(KEY_TX_TAIL_LOCAL_NAME)
        } else {
            storage.putString(KEY_TX_TAIL_LOCAL_URI, prefs.localFileUri)
            storage.putString(KEY_TX_TAIL_LOCAL_NAME, prefs.localFileName ?: "")
        }
        storage.putBoolean(KEY_TX_TAIL_RX_DECODE, prefs.rxDecodeEnabled)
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
        private const val KEY_SHOW_QUICK_SCAN = "show_module_quick_scan"
        private const val KEY_SHOW_QUICK_PEAK = "show_module_quick_peak"
        private const val KEY_SHOW_QUICK_REPLAY = "show_module_quick_replay"
        private const val KEY_SHOW_QUICK_VOICE_SLOTS = "show_module_quick_voice_slots"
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
        private const val KEY_SHOW_EXP_PERF_MONITOR = "show_exp_perf_monitor"
        private const val KEY_STICKY_FREQ_BAR = "sticky_freq_bar"
        private const val KEY_BATTERY_WHITELIST_PROMPTED_ON_FIRST_LAUNCH = "battery_whitelist_prompted_on_first_launch"
        private const val KEY_AUTO_RECONNECT_ENABLED = "auto_reconnect_enabled"
        private const val KEY_CTRL_PRE = "ctrl_vis_pre"
        private const val KEY_CTRL_NB = "ctrl_vis_nb"
        private const val KEY_CTRL_NR = "ctrl_vis_nr"
        private const val KEY_CTRL_ANF = "ctrl_vis_anf"
        private const val KEY_CTRL_COMP = "ctrl_vis_comp"
        private const val KEY_CTRL_ATT = "ctrl_vis_att"
        private const val KEY_CTRL_AGC = "ctrl_vis_agc"
        private const val KEY_CTRL_VOX = "ctrl_vis_vox"
        private const val KEY_CTRL_MONI = "ctrl_vis_moni"
        private const val KEY_CTRL_LOCK = "ctrl_vis_lock"
        private const val KEY_CTRL_AF = "ctrl_vis_af"
        private const val KEY_CTRL_RF = "ctrl_vis_rf"
        private const val KEY_CTRL_SQL = "ctrl_vis_sql"
        private const val KEY_CTRL_PWR = "ctrl_vis_pwr"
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
        private const val KEY_CHANNEL_SCAN_SCOPE = "channel_scan_scope"
        private const val KEY_PEAK_THRESHOLD_DELTA = "peak_threshold_delta"
        private const val KEY_SENTINEL_AUTO_JUMP = "sentinel_auto_jump_enabled"
        private const val KEY_SENTINEL_AUTO_RECORD = "sentinel_auto_record_enabled"
        private const val KEY_APP_CHANNEL_PRIMARY_DISPLAY = "app_channel_primary_display"
        private const val KEY_PEAK_WINDOW_STRATEGY = "peak_window_strategy"
        private const val KEY_PEAK_DWELL_SECONDS = "peak_dwell_seconds"
        const val DEFAULT_PEAK_DWELL_SECONDS = 0
        const val MIN_PEAK_DWELL_SECONDS = 0
        const val MAX_PEAK_DWELL_SECONDS = 60
        val PEAK_DWELL_PRESET_SECONDS: List<Int> = listOf(0, 3, 5, 10, 15, 30)
        private const val KEY_SWR_BASELINE_RAW = "swr_baseline_curve_raw"
        private const val KEY_TX_TAIL_ENABLED = "tx_tail_enabled"
        private const val KEY_TX_TAIL_MODE = "tx_tail_mode"
        private const val KEY_TX_TAIL_TIMING = "tx_tail_timing"
        private const val KEY_TX_TAIL_SIGNALING_STD = "tx_tail_signaling_std"
        private const val KEY_TX_TAIL_MDC_ID = "tx_tail_mdc_id"
        private const val KEY_TX_TAIL_MDC_DURATION_MS = "tx_tail_mdc_duration_ms"
        private const val KEY_TX_TAIL_PRETIME_MS = "tx_tail_pretime_ms"
        private const val KEY_TX_TAIL_PREAMBLE_BYTES = "tx_tail_preamble_bytes"
        private const val KEY_TX_TAIL_PACKET_COUNT = "tx_tail_packet_count"
        private const val KEY_TX_TAIL_POST_HOLD_MS = "tx_tail_post_hold_ms"
        private const val KEY_TX_TAIL_DTMF_CODE = "tx_tail_dtmf_code"
        private const val KEY_TX_TAIL_FIVE_TONE_CODE = "tx_tail_five_tone_code"
        private const val KEY_TX_TAIL_CLASSIC_TONE = "tx_tail_classic_tone"
        private const val KEY_TX_TAIL_CALLSIGN = "tx_tail_callsign"
        private const val KEY_TX_TAIL_CW_WPM = "tx_tail_cw_wpm"
        private const val KEY_TX_TAIL_LEVEL_PERCENT = "tx_tail_level_percent"
        private const val KEY_TX_TAIL_LOCAL_URI = "tx_tail_local_uri"
        private const val KEY_TX_TAIL_LOCAL_NAME = "tx_tail_local_name"
        private const val KEY_TX_TAIL_RX_DECODE = "tx_tail_rx_decode_enabled"
        private const val KEY_MAIN_MODULE_ORDER = "main_module_order"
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
