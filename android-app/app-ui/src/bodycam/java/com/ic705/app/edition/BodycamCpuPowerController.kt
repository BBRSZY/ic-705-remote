package com.ic705.app.edition

/**
 * CPU 省电档位执行与回读校验结果。
 * [applied] 仅当写回 sysfs 后实际回读的频率和策略均与目标一致时才为 true。
 */
data class CpuPowerStatus(
    val profile: BodycamCpuPowerProfile,
    val applied: Boolean,
    val actualMaxFreqKhz: Int?,
    val actualGovernor: String?,
    val detailMessage: String
)

/**
 * DSJ-HECH1A1 (msm8953) CPU 户外省电限频控制器。
 */
class BodycamCpuPowerController(
    private val shell: RootShellExecutor
) {

    fun applyProfile(profile: BodycamCpuPowerProfile): CpuPowerStatus {
        val wrote = shell.writeMultiple(
            listOf(
                PATH_GOVERNOR to profile.governor,
                PATH_MAX_FREQ to profile.maxFreqKhz.toString()
            )
        )
        val actualMaxFreq = shell.readSysfs(PATH_MAX_FREQ)?.toIntOrNull()
        val actualGov = shell.readSysfs(PATH_GOVERNOR)?.trim()?.takeIf { it.isNotEmpty() }

        val freqMatches = actualMaxFreq == profile.maxFreqKhz
        val govMatches = actualGov == profile.governor
        val applied = wrote && freqMatches && govMatches

        val detail = when {
            applied -> "已生效：${formatFreqGhz(actualMaxFreq)} / $actualGov"
            !wrote -> "Root 写入失败（请检查 Magisk 是否已对本应用授权）"
            actualMaxFreq == null && actualGov == null -> "未读取到 CPU 状态（未授 Root 权限或节点不可读）"
            else -> "目标 ${formatFreqGhz(profile.maxFreqKhz)}/${profile.governor}，实际读回 ${formatFreqGhz(actualMaxFreq)}/${actualGov ?: "未知"}"
        }

        return CpuPowerStatus(
            profile = profile,
            applied = applied,
            actualMaxFreqKhz = actualMaxFreq,
            actualGovernor = actualGov,
            detailMessage = detail
        )
    }

    fun readCurrentStatus(expectedProfile: BodycamCpuPowerProfile): CpuPowerStatus {
        val actualMaxFreq = shell.readSysfs(PATH_MAX_FREQ)?.toIntOrNull()
        val actualGov = shell.readSysfs(PATH_GOVERNOR)?.trim()?.takeIf { it.isNotEmpty() }
        val matches = actualMaxFreq == expectedProfile.maxFreqKhz && actualGov == expectedProfile.governor
        val detail = if (actualMaxFreq != null || actualGov != null) {
            "当前实际：${formatFreqGhz(actualMaxFreq)} / ${actualGov ?: "未知"}"
        } else {
            "未读取到 CPU 状态（需 Root 权限）"
        }
        return CpuPowerStatus(
            profile = expectedProfile,
            applied = matches,
            actualMaxFreqKhz = actualMaxFreq,
            actualGovernor = actualGov,
            detailMessage = detail
        )
    }

    private fun formatFreqGhz(khz: Int?): String {
        if (khz == null) return "未知"
        val ghz = khz / 1_000_000.0
        return String.format(java.util.Locale.US, "%.2f GHz", ghz)
    }

    companion object {
        const val PATH_GOVERNOR = "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor"
        const val PATH_MAX_FREQ = "/sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq"
    }
}
