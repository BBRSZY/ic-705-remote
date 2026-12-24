package com.ic705.protocol.scope

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TimedPeakIgnoreListTest {

    @Test
    fun defaultsAreSixtySecondsAndFiveKilohertz() {
        val list = TimedPeakIgnoreList()
        assertEquals(60_000L, list.defaultDurationMs)
        assertEquals(5_000L, list.defaultToleranceHz)
        assertEquals(60_000L, TimedPeakIgnoreList.DEFAULT_DURATION_MS)
        assertEquals(5_000L, TimedPeakIgnoreList.DEFAULT_TOLERANCE_HZ)
    }

    @Test
    fun toleranceBandMatchesInclusiveBoundaries() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 1_000L, durationMs = 60_000L, toleranceHz = 5_000L)

        assertTrue(list.isIgnored(14_074_000L, 1_000L))
        assertTrue(list.isIgnored(14_079_000L, 1_000L), "上边界含等号")
        assertTrue(list.isIgnored(14_069_000L, 1_000L), "下边界含等号")

        assertFalse(list.isIgnored(14_080_000L, 1_000L))
        assertFalse(list.isIgnored(14_068_000L, 1_000L))
    }

    @Test
    fun noEntryMeansNotIgnored() {
        val list = TimedPeakIgnoreList()
        assertFalse(list.isIgnored(14_074_000L, nowMs = 0L))
        assertEquals(0, list.activeCount(0L))
        assertTrue(list.activeEntries(0L).isEmpty())
        assertEquals(0, list.maxRemainingSec(0L))
    }

    @Test
    fun ignoreReportsActiveEntry() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 1_000L)
        val entries = list.activeEntries(1_000L)
        assertEquals(1, entries.size)
        assertEquals(14_074_000L, entries[0].frequencyHz)
        assertEquals(5_000L, entries[0].toleranceHz)
        assertEquals(61_000L, entries[0].expiresAtMs)
        assertEquals(1, list.activeCount(1_000L))
    }

    @Test
    fun entryExpiresAutomaticallyAfterSixtySeconds() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 1_000L)

        // 60s 内的最后一刻仍然有效
        assertTrue(list.isIgnored(14_074_000L, 60_999L))
        assertEquals(1, list.activeCount(60_999L))

        // nowMs == expiresAtMs 视为过期
        assertFalse(list.isIgnored(14_074_000L, 61_000L))
        assertEquals(0, list.activeCount(61_000L))
        assertTrue(list.activeEntries(61_000L).isEmpty())
        assertEquals(0, list.maxRemainingSec(61_000L))
    }

    @Test
    fun reIgnoreRefreshesExpiryKeepsMaximum() {
        val list = TimedPeakIgnoreList()
        val first = list.ignore(14_074_000L, nowMs = 0L) // 过期 60_000
        assertEquals(60_000L, first.expiresAtMs)

        // 40s 后再次忽略 → 续期到 100_000
        list.ignore(14_074_100L, nowMs = 40_000L)
        val entries = list.activeEntries(40_000L)
        assertEquals(1, entries.size, "刷新而不是新增")
        assertEquals(100_000L, entries[0].expiresAtMs)
        assertTrue(list.isIgnored(14_074_000L, 99_999L))
        assertFalse(list.isIgnored(14_074_000L, 100_000L))
    }

    @Test
    fun refreshNeverShortensExpiry() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 60_000L) // 过期 60_000

        // 更短时长、更晚的 now：now + duration = 51_000 < 60_000，应取较大值
        val refreshed = list.ignore(14_074_000L, nowMs = 50_000L, durationMs = 1_000L)
        assertEquals(60_000L, refreshed.expiresAtMs)
        assertEquals(1, list.activeCount(50_000L))
    }

    @Test
    fun refreshUpdatesTolerance() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, toleranceHz = 5_000L)
        list.ignore(14_075_000L, nowMs = 1_000L, toleranceHz = 1_000L)

        val entries = list.activeEntries(1_000L)
        assertEquals(1, entries.size)
        assertEquals(1_000L, entries[0].toleranceHz)
        // 新容差带：中心仍为首次忽略的频点 14_074_000，±1k 为 14_073_000..14_075_000
        assertTrue(list.isIgnored(14_075_000L, 1_000L))
        assertFalse(list.isIgnored(14_076_000L, 1_000L))
    }

    @Test
    fun expiredEntryIsNotRefreshedButReplaced() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 1_000L)

        list.ignore(14_074_000L, nowMs = 2_000L, durationMs = 5_000L)
        val entries = list.activeEntries(2_000L)
        assertEquals(1, entries.size)
        assertEquals(7_000L, entries[0].expiresAtMs)
    }

    @Test
    fun distinctFrequenciesCoexistAndAreSortedByExpiry() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 90_000L) // 90_000
        list.ignore(145_500_000L, nowMs = 0L, durationMs = 30_000L) // 30_000
        list.ignore(435_000_000L, nowMs = 0L, durationMs = 60_000L) // 60_000

        assertEquals(3, list.activeCount(0L))
        val sorted = list.activeEntries(0L)
        assertEquals(
            listOf(30_000L, 60_000L, 90_000L),
            sorted.map { it.expiresAtMs },
        )
        assertEquals(
            listOf(145_500_000L, 435_000_000L, 14_074_000L),
            sorted.map { it.frequencyHz },
        )
    }

    @Test
    fun pruningHappensLazily() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 10_000L)
        list.ignore(145_500_000L, nowMs = 0L, durationMs = 100_000L)

        assertEquals(2, list.activeCount(0L))
        // 只查询一次就应清理掉过期项
        assertEquals(1, list.activeCount(20_000L))
        assertFalse(list.isIgnored(14_074_000L, 20_000L))
        assertTrue(list.isIgnored(145_500_000L, 20_000L))
    }

    @Test
    fun maxRemainingSecRoundsUp() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 60_000L)

        assertEquals(60, list.maxRemainingSec(0L))
        assertEquals(60, list.maxRemainingSec(1L), "59.999s 向上取整")
        assertEquals(59, list.maxRemainingSec(1_000L))
        assertEquals(1, list.maxRemainingSec(59_001L))
        assertEquals(0, list.maxRemainingSec(60_000L))
        assertEquals(0, list.maxRemainingSec(120_000L))
    }

    @Test
    fun maxRemainingSecUsesLatestExpiry() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, durationMs = 30_000L)
        list.ignore(145_500_000L, nowMs = 0L, durationMs = 90_000L)
        assertEquals(90, list.maxRemainingSec(0L))
        assertEquals(60, list.maxRemainingSec(30_000L))
        assertEquals(1, list.maxRemainingSec(89_001L))
    }

    @Test
    fun customDefaultsAreHonoured() {
        val list = TimedPeakIgnoreList(defaultDurationMs = 5_000L, defaultToleranceHz = 1_000L)
        list.ignore(14_074_000L, nowMs = 100L)
        val entries = list.activeEntries(100L)
        assertEquals(5_000L, entries[0].expiresAtMs - 100L)
        assertEquals(1_000L, entries[0].toleranceHz)
        assertTrue(list.isIgnored(14_075_000L, 100L))
        assertFalse(list.isIgnored(14_076_000L, 100L))
    }

    @Test
    fun clearRemovesEverything() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L)
        list.ignore(145_500_000L, nowMs = 0L)
        assertEquals(2, list.activeCount(0L))

        list.clear()

        assertEquals(0, list.activeCount(0L))
        assertEquals(0, list.maxRemainingSec(0L))
        assertFalse(list.isIgnored(14_074_000L, 0L))
        assertTrue(list.activeEntries(0L).isEmpty())

        // clear 之后仍可正常新增
        list.ignore(14_074_000L, nowMs = 0L)
        assertEquals(1, list.activeCount(0L))
    }

    @Test
    fun activeEntriesReturnsSnapshotCopy() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L)
        val snapshot = list.activeEntries(0L)
        list.ignore(145_500_000L, nowMs = 0L)
        assertEquals(1, snapshot.size, "返回的是副本，不受后续修改影响")
        assertEquals(2, list.activeCount(0L))
        assertEquals(IgnoredPeakEntry(14_074_000L, 5_000L, 60_000L), snapshot[0])
    }

    @Test
    fun quantizesToOneKhzAndHonorsModeBandwidths() {
        assertEquals(438_215_000L, TimedPeakIgnoreList.quantizeHz(438_215_420L))
        assertEquals(438_216_000L, TimedPeakIgnoreList.quantizeHz(438_215_600L))

        val list = TimedPeakIgnoreList()
        // FM ±12.5 kHz
        list.ignore(438_215_320L, nowMs = 0L, toleranceHz = 12_500L)
        assertTrue(list.isIgnored(438_227_400L, 1_000L))
        assertFalse(list.isIgnored(438_228_600L, 1_000L))

        // SSB ±3 kHz
        list.ignore(14_074_200L, nowMs = 0L, toleranceHz = 3_000L)
        assertTrue(list.isIgnored(14_077_100L, 1_000L))
        assertFalse(list.isIgnored(14_078_100L, 1_000L))
    }

    // ------------------------------------------------------------ 1 kHz 量化（细则）
    // 约定：`((f + 500) / 1000) * 1000`（Long 整数除法向零截断）：
    //  - 正频点（业务实际取值）：四舍五入到最近 1 kHz，半格向上（499 → 0，500 → 1_000）；
    //  - 负频点：向零截断使得每格偏移 1 kHz（-12_000 → -11_000），仅作健壮性记录，
    //    业务频点恒为正，不影响线上行为。

    @Test
    fun quantizeHzRoundsPositiveFrequenciesHalfUp() {
        assertEquals(1_000L, TimedPeakIgnoreList.FREQ_QUANTUM_HZ)
        assertEquals(14_074_000L, TimedPeakIgnoreList.quantizeHz(14_074_000L))
        assertEquals(14_074_000L, TimedPeakIgnoreList.quantizeHz(14_074_001L))
        assertEquals(14_074_000L, TimedPeakIgnoreList.quantizeHz(14_074_499L))
        assertEquals(14_075_000L, TimedPeakIgnoreList.quantizeHz(14_074_500L), "半格向上取整")
        assertEquals(14_075_000L, TimedPeakIgnoreList.quantizeHz(14_074_999L))
        assertEquals(438_215_000L, TimedPeakIgnoreList.quantizeHz(438_215_420L))
        assertEquals(438_216_000L, TimedPeakIgnoreList.quantizeHz(438_215_600L))
        assertEquals(0L, TimedPeakIgnoreList.quantizeHz(0L))
        assertEquals(0L, TimedPeakIgnoreList.quantizeHz(499L))
        assertEquals(1_000L, TimedPeakIgnoreList.quantizeHz(500L))
        assertEquals(1_000L, TimedPeakIgnoreList.quantizeHz(1_499L))
        assertEquals(2_000L, TimedPeakIgnoreList.quantizeHz(1_500L))
    }

    @Test
    fun quantizeHzDocumentsNegativeInputTruncation() {
        assertEquals(0L, TimedPeakIgnoreList.quantizeHz(-1L))
        assertEquals(-1_000L, TimedPeakIgnoreList.quantizeHz(-500L))
        assertEquals(-2_000L, TimedPeakIgnoreList.quantizeHz(-1_500L))
        assertEquals(-12_000L, TimedPeakIgnoreList.quantizeHz(-11_876L))
        assertEquals(-12_000L, TimedPeakIgnoreList.quantizeHz(-12_000L))
        assertEquals(-13_000L, TimedPeakIgnoreList.quantizeHz(-12_500L))
    }

    @Test
    fun quantizeHzPositiveResultIsAlwaysTheNearestKilohertzGrid() {
        val inputs = longArrayOf(
            0L, 1L, 499L, 500L, 999L, 1_000L, 1_500L,
            14_074_123L, 145_500_777L, 435_000_999L, 438_215_420L, 438_215_600L,
        )
        val quantum = TimedPeakIgnoreList.FREQ_QUANTUM_HZ
        for (hz in inputs) {
            val q = TimedPeakIgnoreList.quantizeHz(hz)
            assertEquals(0L, q % quantum, "输入 $hz 的量化结果 $q 应落在 1 kHz 栅格上")
            // 必须是“最近”的栅格点：误差不超过半格（正好落在半格上时向上取整）。
            assertTrue(abs(q - hz) <= quantum / 2, "输入 $hz 的量化误差 ${q - hz} 应 ≤ 0.5 kHz")
        }
    }
    @Test
    fun ignoreStoresQuantizedFrequency() {
        val down = TimedPeakIgnoreList()
        val entryDown = down.ignore(14_074_321L, nowMs = 0L, toleranceHz = 3_000L)
        assertEquals(14_074_000L, entryDown.frequencyHz)
        assertEquals(IgnoredPeakEntry(14_074_000L, 3_000L, 60_000L), down.activeEntries(0L).single())

        val up = TimedPeakIgnoreList()
        assertEquals(14_075_000L, up.ignore(14_074_600L, nowMs = 0L).frequencyHz)
    }

    @Test
    fun subKilohertzJitterIsAbsorbedIntoOneEntry() {
        val list = TimedPeakIgnoreList()
        // 同一峰在连续扫频中的亚千赫兹抖动：全部量化到 14_074_000，应刷新同一条目。
        list.ignore(14_074_120L, nowMs = 0L, durationMs = 60_000L, toleranceHz = 500L)
        list.ignore(14_073_950L, nowMs = 1_000L, durationMs = 60_000L, toleranceHz = 500L)
        list.ignore(14_074_480L, nowMs = 2_000L, durationMs = 60_000L, toleranceHz = 500L)

        assertEquals(1, list.activeCount(2_000L), "抖动不应产生多条条目")
        val entry = list.activeEntries(2_000L).single()
        assertEquals(14_074_000L, entry.frequencyHz)
        assertEquals(62_000L, entry.expiresAtMs)
    }

    @Test
    fun quantizedQueryRespectsInclusiveBandEdges() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_200L, nowMs = 0L, toleranceHz = 3_000L) // 量化中心 14_074_000

        // 上边界 14_077_000：14_077_000..14_077_499 量化到 14_077_000 → 命中；
        // 14_077_500 → 14_078_000，距中心 4 kHz → 超出。
        assertTrue(list.isIgnored(14_077_000L, 0L))
        assertTrue(list.isIgnored(14_077_499L, 0L))
        assertFalse(list.isIgnored(14_077_500L, 0L))
        // 下边界 14_071_000：14_070_500..14_071_499 量化到 14_071_000 → 命中。
        assertTrue(list.isIgnored(14_071_000L, 0L))
        assertTrue(list.isIgnored(14_070_501L, 0L))
        assertTrue(list.isIgnored(14_070_500L, 0L))
        assertTrue(list.isIgnored(14_071_499L, 0L))
        // 14_070_499 量化到 14_070_000，距中心 4 kHz → 不命中。
        assertFalse(list.isIgnored(14_070_499L, 0L))
        assertFalse(list.isIgnored(14_069_000L, 0L))
    }

    // ------------------------------------------------------------ 模式感知容差半宽（FM / AM / SSB·CW·DV）

    @Test
    fun fmToleranceHalfWidthIsTwelvePointFiveKilohertz() {
        val list = TimedPeakIgnoreList()
        val entry = list.ignore(145_500_180L, nowMs = 0L, toleranceHz = 12_500L)
        assertEquals(145_500_000L, entry.frequencyHz)
        assertEquals(12_500L, entry.toleranceHz)

        // 量化中心 145_500_000，半宽 12_500 → 命中范围 145_487_500 .. 145_512_500：
        // 上：145_512_499 量化到 145_512_000（12 kHz）命中；145_512_500 量化到 145_513_000（13 kHz）不命中。
        // 下：145_487_500 量化到 145_488_000（12 kHz）命中；145_487_499 量化到 145_487_000（13 kHz）不命中。
        assertTrue(list.isIgnored(145_500_300L, 0L))
        assertTrue(list.isIgnored(145_512_000L, 0L))
        assertTrue(list.isIgnored(145_512_499L, 0L))
        assertFalse(list.isIgnored(145_512_500L, 0L))
        assertTrue(list.isIgnored(145_487_500L, 0L))
        assertTrue(list.isIgnored(145_487_999L, 0L))
        assertFalse(list.isIgnored(145_487_499L, 0L))
        assertFalse(list.isIgnored(145_513_000L, 0L))
    }

    @Test
    fun amToleranceHalfWidthIsSixKilohertz() {
        val list = TimedPeakIgnoreList()
        val entry = list.ignore(7_074_300L, nowMs = 0L, toleranceHz = 6_000L)
        assertEquals(7_074_000L, entry.frequencyHz)
        assertEquals(6_000L, entry.toleranceHz)

        assertTrue(list.isIgnored(7_080_000L, 0L))
        assertTrue(list.isIgnored(7_068_000L, 0L))
        assertFalse(list.isIgnored(7_081_000L, 0L))
        assertFalse(list.isIgnored(7_067_000L, 0L))
    }

    @Test
    fun ssbCwDvToleranceHalfWidthIsThreeKilohertz() {
        val list = TimedPeakIgnoreList()
        val entry = list.ignore(14_074_700L, nowMs = 0L, toleranceHz = 3_000L)
        assertEquals(14_075_000L, entry.frequencyHz, "14_074_700 量化到 14_075_000")
        assertEquals(3_000L, entry.toleranceHz)

        assertTrue(list.isIgnored(14_078_000L, 0L))
        assertTrue(list.isIgnored(14_072_000L, 0L))
        assertFalse(list.isIgnored(14_079_000L, 0L))
        assertFalse(list.isIgnored(14_071_000L, 0L))
    }

    @Test
    fun narrowerModeToleranceReplacesWiderOneOnRefresh() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_000L, nowMs = 0L, toleranceHz = 12_500L)
        assertTrue(list.isIgnored(14_085_000L, 0L))

        // 切到 SSB 后再次忽略同一峰：刷新为 3 kHz 半宽。
        val refreshed = list.ignore(14_074_300L, nowMs = 1_000L, toleranceHz = 3_000L)
        assertEquals(1, list.activeCount(1_000L), "同一峰刷新而不是新增")
        assertEquals(3_000L, refreshed.toleranceHz)
        assertEquals(14_074_000L, refreshed.frequencyHz)
        assertFalse(list.isIgnored(14_085_000L, 1_000L))
        assertTrue(list.isIgnored(14_076_500L, 1_000L))
    }

    @Test
    fun widerModeToleranceAbsorbsNeighbouringEntries() {
        val list = TimedPeakIgnoreList()
        // SSB（3 kHz 半宽）下忽略两个相隔 4 kHz 的峰 → 两个独立条目。
        list.ignore(14_070_100L, nowMs = 0L, durationMs = 10_000L, toleranceHz = 3_000L)
        list.ignore(14_074_200L, nowMs = 0L, durationMs = 20_000L, toleranceHz = 3_000L)
        assertEquals(2, list.activeCount(0L))

        // 切到 FM（12.5 kHz 半宽）忽略中间点：两峰都落入容差带，合并为一条。
        list.ignore(14_072_000L, nowMs = 1_000L, durationMs = 60_000L, toleranceHz = 12_500L)
        val entries = list.activeEntries(1_000L)
        assertEquals(1, entries.size, "容差扩大后应合并被覆盖条目")
        assertEquals(14_070_000L, entries[0].frequencyHz, "保留最早过期的条目频点")
        assertEquals(12_500L, entries[0].toleranceHz)
        assertEquals(61_000L, entries[0].expiresAtMs)
        assertTrue(list.isIgnored(14_082_000L, 1_000L))
        assertTrue(list.isIgnored(14_075_000L, 1_000L))
    }

    @Test
    fun negativeToleranceIsClampedToZero() {
        val list = TimedPeakIgnoreList()
        val entry = list.ignore(14_074_000L, nowMs = 0L, toleranceHz = -500L)
        assertEquals(0L, entry.toleranceHz)
        assertTrue(list.isIgnored(14_074_400L, 0L), "量化后与中心同格")
        assertFalse(list.isIgnored(14_075_000L, 0L))
    }

    @Test
    fun zeroToleranceStillMatchesSameKilohertzBucket() {
        val list = TimedPeakIgnoreList()
        list.ignore(14_074_100L, nowMs = 0L, toleranceHz = 0L) // 量化中心 14_074_000
        // 中心 14_074_000：14_073_501..14_074_499 量化到 14_074_000 → 命中。
        assertTrue(list.isIgnored(14_074_499L, 0L))
        assertTrue(list.isIgnored(14_073_501L, 0L))
        assertTrue(list.isIgnored(14_074_000L, 0L))
        // 14_074_500 → 14_075_000；14_073_500 → 14_074_000（14_073_500+500=14_074_000）→ 仍是同格。
        assertFalse(list.isIgnored(14_074_500L, 0L))
        assertTrue(list.isIgnored(14_073_500L, 0L))
        // 14_073_499 → 14_073_000 → 不同格。
        assertFalse(list.isIgnored(14_073_499L, 0L))
    }

    @Test
    fun snapshotAndUnignoreWorkCleanly() {
        val list = TimedPeakIgnoreList()
        list.ignore(145_500_200L, nowMs = 1_000L, durationMs = 30_000L, toleranceHz = 5_000L)
        list.ignore(438_500_400L, nowMs = 1_000L, durationMs = 60_000L, toleranceHz = 12_500L)

        val snap = list.snapshot(nowMs = 6_000L)
        assertEquals(2, snap.size)
        assertEquals(IgnoredPeakSnapshot(145_500_000L, 25), snap[0])
        assertEquals(IgnoredPeakSnapshot(438_500_000L, 55), snap[1])

        assertTrue(list.unignore(145_500_000L, nowMs = 6_000L))
        assertFalse(list.unignore(145_500_000L, nowMs = 6_000L))
        assertEquals(1, list.activeCount(nowMs = 6_000L))
        assertEquals(438_500_000L, list.snapshot(nowMs = 6_000L).single().frequencyHz)
    }
}
