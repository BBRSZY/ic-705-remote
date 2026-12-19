package com.ic705.app.edition

import android.content.Context
import android.content.SharedPreferences

/**
 * DSJ-HECH1A1 (msm8953) 实测可用 CPU 频率与调频档位。
 * 频率列表来自 /sys/devices/system/cpu/cpu0/cpufreq/scaling_available_frequencies：
 * 652800 1036800 1401600 1689600 1804800 1958400 2016000 2150400 2208000
 */
enum class BodycamCpuPowerProfile(
    val id: String,
    val maxFreqKhz: Int,
    val governor: String,
    val displayLabel: String,
    val shortLabel: String
) {
    STANDARD("standard", 2_208_000, "interactive", "标准 2.21 GHz（原厂）", "标准 2.21G"),
    BALANCED("balanced", 1_401_600, "interactive", "均衡省电 1.40 GHz（推荐）", "均衡 1.40G"),
    EXTREME("extreme", 1_036_800, "conservative", "极致省电 1.04 GHz（长待机）", "极致 1.04G");

    companion object {
        fun fromId(id: String?): BodycamCpuPowerProfile =
            entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

/**
 * 执法仪版 R1 硬件反馈与省电持久化存储（独立于主设置，不污染 generic）。
 */
class BodycamRootPrefs(private val prefs: SharedPreferences) {

    fun loadLedFeedbackEnabled(): Boolean =
        prefs.getBoolean(KEY_LED_FEEDBACK_ENABLED, true)

    fun saveLedFeedbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LED_FEEDBACK_ENABLED, enabled).apply()
    }

    fun loadAlarmVibrateEnabled(): Boolean =
        prefs.getBoolean(KEY_ALARM_VIBRATE_ENABLED, true)

    fun saveAlarmVibrateEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ALARM_VIBRATE_ENABLED, enabled).apply()
    }

    fun loadCpuPowerProfile(): BodycamCpuPowerProfile =
        BodycamCpuPowerProfile.fromId(prefs.getString(KEY_CPU_POWER_PROFILE, null))

    fun saveCpuPowerProfile(profile: BodycamCpuPowerProfile) {
        prefs.edit().putString(KEY_CPU_POWER_PROFILE, profile.id).apply()
    }

    fun loadHfpAutoConnectAudio(): Boolean =
        prefs.getBoolean(KEY_HFP_AUTO_CONNECT_AUDIO, true)

    fun saveHfpAutoConnectAudio(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HFP_AUTO_CONNECT_AUDIO, enabled).apply()
    }

    fun loadAutoSyncDataOffMod(): Boolean =
        prefs.getBoolean(KEY_AUTO_SYNC_DATA_OFF_MOD, true)

    fun saveAutoSyncDataOffMod(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SYNC_DATA_OFF_MOD, enabled).apply()
    }

    companion object {
        private const val PREFS_NAME = "ic705_bodycam_root_prefs"
        private const val KEY_LED_FEEDBACK_ENABLED = "led_feedback_enabled"
        private const val KEY_ALARM_VIBRATE_ENABLED = "alarm_vibrate_enabled"
        private const val KEY_CPU_POWER_PROFILE = "cpu_power_profile"
        private const val KEY_HFP_AUTO_CONNECT_AUDIO = "hfp_auto_connect_audio"
        private const val KEY_AUTO_SYNC_DATA_OFF_MOD = "auto_sync_data_off_mod"

        fun fromContext(context: Context): BodycamRootPrefs =
            BodycamRootPrefs(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
    }
}
