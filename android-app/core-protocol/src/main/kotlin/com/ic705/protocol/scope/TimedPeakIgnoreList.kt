package com.ic705.protocol.scope

import kotlin.math.abs

/**
 * 单条“定时忽略频点”记录。
 *
 * @property frequencyHz 被忽略频点中心（Hz，**已按 1 kHz 量化**，见 [TimedPeakIgnoreList.quantizeHz]）。
 * @property toleranceHz 容差带半宽（Hz，对称）：`abs(f - frequencyHz) <= toleranceHz` 视为命中。
 * @property expiresAtMs 过期时刻（epoch 毫秒，含边界：`nowMs >= expiresAtMs` 即视为过期）。
 */
data class IgnoredPeakEntry(
    val frequencyHz: Long,
    val toleranceHz: Long,
    val expiresAtMs: Long,
)

/** 供 UI 弹窗展示的单条忽略频点快照（含剩余秒数）。 */
data class IgnoredPeakSnapshot(
    val frequencyHz: Long,
    val remainingSec: Int,
)

/**
 * 定时忽略列表（纯 JVM，无 `android.*` 依赖）。
 *
 * 用于频谱寻峰场景：用户对某个持续出现的峰值选择“忽略 N 秒”，在过期前该频点
 * （容差带内）不再触发提示/自动抓台。
 *
 * 约定：
 *  - 所有读写方法都会先清理过期项（惰性清理）；
 *  - 内部按插入顺序保存，`activeEntries` 按 `expiresAtMs` 升序（同值保持插入顺序）；
 *  - **1 kHz 量化**：`ignore()` 与 `isIgnored()` 都会先用 [quantizeHz] 把传入频点四舍五入到
 *    1 kHz（`0.001 MHz`）栅格再存储/比对，消除扫频频点亚千赫兹抖动导致的“同一峰反复漏判”；
 *    容量带判断仍在**量化后**的频点上进行（即先在 1 kHz 栅格上聚类，再套容差带）；
 *  - [ignore] 的 `toleranceHz` 为模式感知的容差**半宽**（如 FM 12_500、AM 6_000、SSB/CW/DV 3_000），
 *    由调用方每次传入；缺省为 [DEFAULT_TOLERANCE_HZ]；
 *  - 非线程安全：请在单一线程（如主线程）上使用。
 */
class TimedPeakIgnoreList(
    val defaultDurationMs: Long = DEFAULT_DURATION_MS,
    val defaultToleranceHz: Long = DEFAULT_TOLERANCE_HZ,
) {

    private val entries = mutableListOf<IgnoredPeakEntry>()

    /**
     * 忽略 [frequencyHz]（先按 [quantizeHz] 量化到 1 kHz）。
     *
     * 先清理过期项；若已有未过期项覆盖该频点（量化后的容差带内命中），则把命中条目的
     * `expiresAtMs` 刷新为 `max(原过期时刻, nowMs + durationMs)` 并更新其容差；
     * 否则追加新条目。多条命中时刷新最早过期的一条；若刷新后的过期时刻超出
     * 其他命中条目，则合并（移除）这些被覆盖的条目以避免重复。
     *
     * @param toleranceHz 容差半宽（Hz），支持按模式传入（FM 12_500 / AM 6_000 / SSB·CW·DV 3_000）。
     * @return 实际生效（新增或刷新后）的条目；其 `frequencyHz` 为量化后的值。
     */
    fun ignore(
        frequencyHz: Long,
        nowMs: Long,
        durationMs: Long = defaultDurationMs,
        toleranceHz: Long = defaultToleranceHz,
    ): IgnoredPeakEntry {
        pruneExpired(nowMs)

        val qFreq = quantizeHz(frequencyHz)
        val tolerated = toleranceHz.coerceAtLeast(0L)
        val targetExpiresAt = saturatingAdd(nowMs, durationMs.coerceAtLeast(0L))

        var hits = entries.filter { covers(it, qFreq) }
        if (hits.isEmpty()) {
            val entry = IgnoredPeakEntry(qFreq, tolerated, targetExpiresAt)
            entries.add(entry)
            return entry
        }

        if (hits.size > 1) {
            hits = hits.sortedBy { it.expiresAtMs }
        }
        val primary = hits.first()
        val refreshed = IgnoredPeakEntry(
            frequencyHz = primary.frequencyHz,
            toleranceHz = tolerated,
            expiresAtMs = maxOf(primary.expiresAtMs, targetExpiresAt),
        )
        val absorbed = hits.filter { it !== primary && it.expiresAtMs <= refreshed.expiresAtMs }
        if (absorbed.isNotEmpty()) {
            entries.removeAll { existing -> absorbed.any { it === existing } }
        }
        val index = entries.indexOfFirst { it === primary }
        if (index >= 0) entries[index] = refreshed else entries.add(refreshed)
        return refreshed
    }

    /** 先清理过期项；[frequencyHz] 按 1 kHz 量化后落在某条目的容差带内则返回 true。 */
    fun isIgnored(frequencyHz: Long, nowMs: Long): Boolean {
        pruneExpired(nowMs)
        val qFreq = quantizeHz(frequencyHz)
        return entries.any { covers(it, qFreq) }
    }

    /** 先清理过期项；按 `expiresAtMs` 升序返回当前有效条目（副本）。 */
    fun activeEntries(nowMs: Long): List<IgnoredPeakEntry> {
        pruneExpired(nowMs)
        return entries.sortedBy { it.expiresAtMs }.toList()
    }

    /** 先清理过期项；返回当前有效条目数量。 */
    fun activeCount(nowMs: Long): Int {
        pruneExpired(nowMs)
        return entries.size
    }

    /**
     * 距离最晚一条有效项过期还剩多少秒（向上取整，最小 0）；无有效项返回 0。
     */
    fun maxRemainingSec(nowMs: Long): Int {
        pruneExpired(nowMs)
        if (entries.isEmpty()) return 0
        val maxExpiresAtMs = entries.maxOf { it.expiresAtMs }
        return ((maxExpiresAtMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(0)
    }

    /** 清空全部条目（无论是否过期）。 */
    fun clear() {
        entries.clear()
    }

    /** 解除指定频点（按 1 kHz 量化匹配中心频点或容差覆盖项）；返回是否有条目被移除。 */
    fun unignore(frequencyHz: Long, nowMs: Long): Boolean {
        pruneExpired(nowMs)
        val qFreq = quantizeHz(frequencyHz)
        return entries.removeAll { it.frequencyHz == qFreq || covers(it, qFreq) }
    }

    /** 返回当前有效忽略频点快照列表（按过期时间升序，附带向上取整剩余秒数）。 */
    fun snapshot(nowMs: Long): List<IgnoredPeakSnapshot> {
        pruneExpired(nowMs)
        return entries.sortedBy { it.expiresAtMs }.map { entry ->
            val remSec = ((entry.expiresAtMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            IgnoredPeakSnapshot(frequencyHz = entry.frequencyHz, remainingSec = remSec)
        }
    }

    /** 入参须已量化，避免重复运算。 */
    private fun covers(entry: IgnoredPeakEntry, quantizedHz: Long): Boolean =
        abs(quantizedHz - entry.frequencyHz) <= entry.toleranceHz

    /** 移除 `nowMs >= expiresAtMs` 的条目。 */
    private fun pruneExpired(nowMs: Long) {
        entries.removeAll { nowMs >= it.expiresAtMs }
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (b > 0 && sum < a) Long.MAX_VALUE else sum
    }

    companion object {
        const val DEFAULT_DURATION_MS = 60_000L
        const val DEFAULT_TOLERANCE_HZ = 5_000L
        /** 频点量化栅格：1 kHz（0.001 MHz）。 */
        const val FREQ_QUANTUM_HZ = 1_000L

        /** 将频点按 1 kHz 四舍五入量化，消除亚千赫兹抖动（负频点向零舍入）。 */
        @JvmStatic
        fun quantizeHz(freqHz: Long): Long = if (freqHz >= 0L) {
            ((freqHz + FREQ_QUANTUM_HZ / 2L) / FREQ_QUANTUM_HZ) * FREQ_QUANTUM_HZ
        } else {
            -(((-freqHz + FREQ_QUANTUM_HZ / 2L) / FREQ_QUANTUM_HZ) * FREQ_QUANTUM_HZ)
        }
    }
}
