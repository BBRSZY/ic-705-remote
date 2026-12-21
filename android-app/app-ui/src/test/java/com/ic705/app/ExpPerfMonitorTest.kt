package com.ic705.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ExpPerfMonitorTest {

    // ------------------------------------------------------------ isExpPackageName

    @Test
    fun expPackageNameMatchesOnlyDotExpSuffix() {
        assertTrue(ExpPerfParser.isExpPackageName("com.ic705.app.bodycam.exp"))
        assertTrue(ExpPerfParser.isExpPackageName("com.ic705.app.generic.exp"))
        assertTrue(ExpPerfParser.isExpPackageName("a.exp"))
        assertTrue(ExpPerfParser.isExpPackageName(".exp"))
    }

    @Test
    fun bareExpWithoutDotIsNotAMatch() {
        // 约定是“以 .exp 结尾”，裸 "exp" 不含点，不算 EXP 包名。
        assertFalse(ExpPerfParser.isExpPackageName("exp"))
    }

    @Test
    fun nonExpPackageNamesAreRejected() {
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.app"))
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.app.bodycam"))
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.app.exp.debug"))
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.expapp"))
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.app.exp "))
        assertFalse(ExpPerfParser.isExpPackageName("com.ic705.app.exp2"))
        assertFalse(ExpPerfParser.isExpPackageName(""))
        assertFalse(ExpPerfParser.isExpPackageName(null))
    }

    // ------------------------------------------------------------ parseProcStatCpuTicks
    //
    // `/proc/<pid>/stat` 字段表：
    //   pid(1) comm(2) state(3) ppid(4) pgrp(5) session(6) tty_nr(7) tpgid(8) flags(9)
    //   minflt(10) cminflt(11) majflt(12) cmajflt(13) utime(14) stime(15) cutime(16) cstime(17) ...
    // comm 可能含空格/括号，所以定位最后一个 ')'；其后第一个 token 是 state(3)，
    // 因此 utime..cstime 即 ')' 之后的第 11..14 个 token（下标 10..13）。

    /** 完整且字段序号可读的 stat 行：utime=1234 stime=567 cutime=89 cstime=10。 */
    private val statLine: String = listOf(
        "12345", "(ic705 worker)", "S", // 1..3
        "1", "12345", "12345", "0", "-1", "4194560", // 4..9
        "700", "800", "900", "1000", // 10..13
        "1234", "567", "89", "10", // 14..17 utime stime cutime cstime
        "20", "0", "0", // 18..20 priority nice num_threads
    ).joinToString(" ")

    @Test
    fun parseProcStatSumsUtimeStimeCutimeCstime() {
        assertEquals(1234L + 567L + 89L + 10L, ExpPerfParser.parseProcStatCpuTicks(statLine))
        assertEquals(1900L, ExpPerfParser.parseProcStatCpuTicks(statLine))
    }

    @Test
    fun parseProcStatUsesLastClosingParenthesis() {
        val line = "777 (my (odd) proc name) R 1 2 3 4 5 6 7 8 9 10 5 6 7 8 0 0"
        // 第一个 ')' 之后紧跟的是 "proc" 而非 state；必须使用最后一个 ')'
        assertEquals(5L + 6L + 7L + 8L, ExpPerfParser.parseProcStatCpuTicks(line))
    }

    @Test
    fun parseProcStatHandlesTabsAndMultipleSpaces() {
        val line = "  4242 (app)\tS\t1  4242\t4242 0 -1  4194560\t0 0 0 0 42 7 1 0 0 0 "
        assertEquals(42L + 7L + 1L, ExpPerfParser.parseProcStatCpuTicks(line))
    }

    @Test
    fun parseProcStatReturnsNullOnMalformedInput() {
        assertNull(ExpPerfParser.parseProcStatCpuTicks(""))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 no parentheses S 1 2"))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 (app) S 1 2 3"))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 (app) S 1 2 3 4 5 6 7 8 9 10 11 12 13 x 15 16"))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 (app) S 1 2 3 4 5 6 7 8 9 10 11 12 13"))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 (app) S 1 2 3 4 5 6 7 8 9 10 11 12 13 -1"))
        assertNull(ExpPerfParser.parseProcStatCpuTicks("12345 (app) "))
    }

    // ------------------------------------------------------------ parseStatusVmRssKb

    private val statusContent = """
        Name:	com.ic705.app.bodycam.exp
        Umask:	0077
        State:	S (sleeping)
        Tgid:	12345
        Pid:	12345
        VmPeak:	 2541600 kB
        VmSize:	 2204812 kB
        VmLck:	       0 kB
        VmPin:	       0 kB
        VmHWM:	  183456 kB
        VmRSS:	   83940 kB
        RssAnon:	   52108 kB
        VmData:	  392820 kB
        VmStk:	     132 kB
        Threads:	37
    """.trimIndent()

    @Test
    fun parseStatusExtractsVmRss() {
        assertEquals(83_940L, ExpPerfParser.parseStatusVmRssKb(statusContent))
    }

    @Test
    fun parseStatusToleratesSpacingVariations() {
        assertEquals(12_345L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 12345 kB"))
        assertEquals(12_345L, ExpPerfParser.parseStatusVmRssKb("VmRSS:\t12345 kB"))
        assertEquals(12_345L, ExpPerfParser.parseStatusVmRssKb("VmRSS:    12345   kB\r\nVmSize: 1 kB"))
        assertEquals(0L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 0 kB"))
    }

    @Test
    fun parseStatusReturnsNullWhenMissing() {
        assertNull(ExpPerfParser.parseStatusVmRssKb(""))
        assertNull(ExpPerfParser.parseStatusVmRssKb("Name:\tapp\nVmSize: 100 kB\n"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: abc kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 1234 MB"))
    }

    @Test
    fun parseStatusToleratesUnitCaseVariants() {
        // 不同内核/魔改内核大小写不一：kB / kb / KB / Kb 均应接受。
        for (unit in listOf("kB", "kb", "KB", "Kb", "kB   ", "\tkB")) {
            assertEquals(unit, 12_345L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 12345 $unit"))
        }
    }

    @Test
    fun parseStatusRejectsNonNumericValues() {
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 12abc kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 1.5 kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: -1 kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: +4096 kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 0x1000 kB"))
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 12 345 kB"))
        // 超过 Long 范围
        assertNull(ExpPerfParser.parseStatusVmRssKb("VmRSS: 99999999999999999999 kB"))
    }

    @Test
    fun parseStatusDoesNotConfuseTheSingleNumberWithTheUnit() {
        // 值里只有一个数字；若解析器误取单位（kB → 无数字）或行号，会得到错误结果。
        assertEquals(7L, ExpPerfParser.parseStatusVmRssKb("VmRSS:\t7 kB"))
    }

    @Test
    fun parseStatusHandlesLeadingZeroesAndLargeValues() {
        assertEquals(4_096L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 0004096 kB"))
        assertEquals(8_388_608L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 8388608 kB"))
        assertEquals(Long.MAX_VALUE, ExpPerfParser.parseStatusVmRssKb("VmRSS: ${Long.MAX_VALUE} kB"))
    }

    @Test
    fun parseStatusOnlyMatchesExactFieldName() {
        // VmRSSAnon / VmRSSFile / VmRSSShmem 不应被当作 VmRSS。
        assertNull(
            ExpPerfParser.parseStatusVmRssKb("VmRSSAnon: 52 kB\nVmRSSFile: 60 kB\nVmRSSShmem: 8 kB"),
        )
        assertEquals(
            90L,
            ExpPerfParser.parseStatusVmRssKb("VmRSSAnon: 52 kB\nVmRSS: 90 kB\nVmRSSFile: 60 kB"),
        )
        // 字段名必须位于行首。
        assertNull(ExpPerfParser.parseStatusVmRssKb("X VmRSS: 90 kB"))
    }

    @Test
    fun parseStatusHandlesCrLfAndWindowsNewlines() {
        val crlf = "Name:\tapp\r\nVmSize:\t100 kB\r\nVmRSS:\t65536 kB\r\nThreads:\t9\r\n"
        assertEquals(65_536L, ExpPerfParser.parseStatusVmRssKb(crlf))
        assertEquals(65_536L, ExpPerfParser.parseStatusVmRssKb("VmRSS: 65536 kB\r\n"))
        // 末行没有换行符
        assertEquals(65_536L, ExpPerfParser.parseStatusVmRssKb("VmSize: 1 kB\nVmRSS: 65536 kB"))
    }

    @Test
    fun parseStatusRealisticAndroidStatusBlock() {
        // Android 12+ 的典型 /proc/self/status（节选）
        val block = """
            Name:	com.ic705.app.bodycam.exp
            Umask:	0077
            State:	S (sleeping)
            Tgid:	21234
            Ngid:	0
            Pid:	21234
            PPid:	812
            TracerPid:	0
            Uid:	10234	10234	10234	10234
            Gid:	10234	10234	10234	10234
            FDSize:	512
            Groups:	3003 9997 20234 50234
            VmPeak:	 3407112 kB
            VmSize:	 3376720 kB
            VmLck:	       0 kB
            VmPin:	       0 kB
            VmHWM:	  214880 kB
            VmRSS:	  214880 kB
            RssAnon:	  120448 kB
            RssFile:	   88064 kB
            RssShmem:	    6368 kB
            VmData:	  480688 kB
            VmStk:	     820 kB
            VmExe:	      12 kB
            VmLib:	   84460 kB
            VmPTE:	    1056 kB
            VmSwap:	       0 kB
            Threads:	61
            SigQ:	0/12803
        """.trimIndent()
        assertEquals(214_880L, ExpPerfParser.parseStatusVmRssKb(block))
    }

    // ------------------------------------------------------------ parseSmapsRollupPssKb

    @Test
    fun parseSmapsRollupExtractsPss() {
        val rollup = """
            b2e0c000-b2f0c000 r--s 00000000 fd:0a 1024       /system/framework/framework.jar
            Rss:                 332 kB
            Pss:                 189 kB
            Shared_Clean:        143 kB
            Private_Clean:        46 kB
            Referenced:          332 kB
            Anonymous:             0 kB
            Swap:                  0 kB
            SwapPss:               0 kB
            Locked:                0 kB

            Total_Rss:            83940 kB
            Total_Pss:            58312 kB
            Total_SwapPss:            0 kB
        """.trimIndent()
        assertEquals(189L, ExpPerfParser.parseSmapsRollupPssKb(rollup))
    }

    @Test
    fun parseSmapsRollupAcceptsFractionalKbAndSpacing() {
        assertEquals(48_234L, ExpPerfParser.parseSmapsRollupPssKb("Pss:   48233.7 kB"))
        // 四舍五入（半格向上）：0.5 → 1，2.5 → 3（不是银行家舍入的 2）。
        assertEquals(1L, ExpPerfParser.parseSmapsRollupPssKb("Pss: 0.5 kB"))
        assertEquals(3L, ExpPerfParser.parseSmapsRollupPssKb("Pss:\t2.5 kB"))
        assertEquals(3L, ExpPerfParser.parseSmapsRollupPssKb("Pss: 2.6 kB"))
        assertEquals(0L, ExpPerfParser.parseSmapsRollupPssKb("Pss: 0 kB"))
        assertEquals(5L, ExpPerfParser.parseSmapsRollupPssKb("Pss: 5"))
        assertEquals(4L, ExpPerfParser.parseSmapsRollupPssKb("Pss: 4 kB\r\n"))
    }

    @Test
    fun parseSmapsRollupReturnsNullOnMissingOrBadInput() {
        assertNull(ExpPerfParser.parseSmapsRollupPssKb(""))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Total_Pss: 100 kB\nTotal_SwapPss: 0 kB"))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Pss: abc kB"))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Pss: NaN kB"))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Pss: Infinity kB"))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Pss: -3 kB"))
        assertNull(ExpPerfParser.parseSmapsRollupPssKb("Pss:"))
    }

    // ------------------------------------------------------------ computeCpuPercent

    @Test
    fun computeCpuPercentSingleCore() {
        // 100 ticks / 100 Hz = 1s CPU，1000ms 墙钟 → 100%
        assertEquals(100f, ExpPerfParser.computeCpuPercent(100L, 1_000L), 0.001f)
        // 25 ticks = 0.25s CPU / 2s 墙钟 → 12.5%
        assertEquals(12.5f, ExpPerfParser.computeCpuPercent(25L, 2_000L), 0.001f)
        assertEquals(50f, ExpPerfParser.computeCpuPercent(50L, 1_000L), 0.001f)
    }

    @Test
    fun computeCpuPercentRespectsClockTicksAndCores() {
        // 250 Hz 时钟：250 ticks = 1s CPU / 2000ms → 50%
        assertEquals(50f, ExpPerfParser.computeCpuPercent(250L, 2_000L, clockTicksPerSec = 250L), 0.001f)
        // 4 核：100 ticks(1s CPU) / 1s 墙钟 / 4 核 → 25%
        assertEquals(25f, ExpPerfParser.computeCpuPercent(100L, 1_000L, cpuCores = 4), 0.001f)
        assertEquals(6.25f, ExpPerfParser.computeCpuPercent(25L, 2_000L, cpuCores = 2), 0.001f)
    }

    @Test
    fun computeCpuPercentIsClampedToZeroToHundred() {
        // 300 ticks = 3s CPU / 100ms 墙钟 → 封顶 100
        assertEquals(100f, ExpPerfParser.computeCpuPercent(300L, 100L), 0.001f)
        assertEquals(100f, ExpPerfParser.computeCpuPercent(1_000L, 1_000L), 0.001f)
        assertEquals(0f, ExpPerfParser.computeCpuPercent(0L, 1_000L), 0.001f)
        assertEquals(0f, ExpPerfParser.computeCpuPercent(-5L, 1_000L), 0.001f)
        assertEquals(0f, ExpPerfParser.computeCpuPercent(10L, 0L), 0.001f)
        assertEquals(0f, ExpPerfParser.computeCpuPercent(10L, -100L), 0.001f)
        assertEquals(0f, ExpPerfParser.computeCpuPercent(10L, 1_000L, clockTicksPerSec = 0L), 0.001f)
    }

    @Test
    fun computeCpuPercentTreatsNonPositiveCoresAsSingleCore() {
        assertEquals(100f, ExpPerfParser.computeCpuPercent(100L, 1_000L, cpuCores = 0), 0.001f)
        assertEquals(100f, ExpPerfParser.computeCpuPercent(100L, 1_000L, cpuCores = -4), 0.001f)
    }

    // ------------------------------------------------------------ formatCompactLine

    @Test
    fun formatCompactLineFullForm() {
        val line = ExpPerfParser.formatCompactLine(
            PerfSnapshot(cpuPercent = 12.34f, pssMb = 48.2f, rssMb = 82.1f),
        )
        assertEquals("EXP CPU 12.3% | PSS 48MB | RSS 82MB", line)
    }

    @Test
    fun formatCompactLineOmitsPssWhenNotAvailable() {
        assertEquals(
            "EXP CPU 5.0% | RSS 64MB",
            ExpPerfParser.formatCompactLine(PerfSnapshot(cpuPercent = 5f, pssMb = 0f, rssMb = 64f)),
        )
        assertEquals(
            "EXP CPU 0.0% | RSS 0MB",
            ExpPerfParser.formatCompactLine(PerfSnapshot(cpuPercent = 0f, pssMb = -1f, rssMb = -1f)),
        )
    }

    @Test
    fun formatCompactLineUsesInvariantDecimalSeparator() {
        val default = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals(
                "EXP CPU 3.5% | PSS 10MB | RSS 21MB",
                ExpPerfParser.formatCompactLine(PerfSnapshot(3.5f, 10.4f, 20.5f)),
            )
        } finally {
            Locale.setDefault(default)
        }
    }

    @Test
    fun formatCompactLineClampsOutOfRangeValues() {
        assertEquals(
            "EXP CPU 100.0% | RSS 1MB",
            ExpPerfParser.formatCompactLine(PerfSnapshot(150f, 0f, 1.4f)),
        )
        assertEquals(
            "EXP CPU 0.0% | RSS 1MB",
            ExpPerfParser.formatCompactLine(PerfSnapshot(-10f, 0f, 1.4f)),
        )
    }

    @Test
    fun snapshotIsAValueType() {
        assertEquals(PerfSnapshot(1f, 2f, 3f), PerfSnapshot(1f, 2f, 3f))
        assertEquals(PerfSnapshot(1f, 2f, 3f).hashCode(), PerfSnapshot(1f, 2f, 3f).hashCode())
    }
}
