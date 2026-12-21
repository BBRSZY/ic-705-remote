package com.ic705.app

import com.ic705.app.ui.SwrBaselineCurve
import com.ic705.app.ui.SwrComparisonSummary
import com.ic705.protocol.swr.SwrPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwrComparisonSummaryTest {

    private fun pt(index: Int, hz: Long, raw: Int, swr: Float) = SwrPoint(index, hz, raw, swr)

    private val sample = SwrBaselineCurve(
        points = listOf(
            pt(0, 144_000_000L, 10, 1.40f),
            pt(1, 145_000_000L, 5, 1.12f),
            pt(2, 146_000_000L, 24, 1.85f)
        ),
        bandPresetId = "2m",
        savedAtMs = 1_700_000_000_000L
    )

    // ---------- serialize / deserialize 往返 ----------

    @Test
    fun roundTrip_withBandPresetId() {
        val restored = SwrBaselineCurve.deserialize(sample.serialize())
        assertEquals(sample, restored)
        assertEquals("2m", restored?.bandPresetId)
        assertEquals(1_700_000_000_000L, restored?.savedAtMs)
        assertEquals(sample.points, restored?.points)
    }

    @Test
    fun roundTrip_withNullBandPresetId() {
        val curve = SwrBaselineCurve(
            points = listOf(pt(0, 430_000_000L, 3, 1.05f), pt(1, 431_000_000L, 9, 1.31f)),
            bandPresetId = null,
            savedAtMs = 42L
        )
        val restored = SwrBaselineCurve.deserialize(curve.serialize())
        assertEquals(curve, restored)
        assertNull(restored?.bandPresetId)
    }

    @Test
    fun roundTrip_emptyCurve_keepsHeader() {
        val curve = SwrBaselineCurve(points = emptyList(), bandPresetId = "70cm", savedAtMs = 7L)
        val restored = SwrBaselineCurve.deserialize(curve.serialize())
        assertEquals(curve, restored)
    }

    @Test
    fun serialize_isPureAsciiAndCompact() {
        val text = sample.serialize()
        assertTrue(text.all { it.code in 0x20..0x7E })
        assertEquals(
            "v1|2m|1700000000000|0,144000000,10,1.4000;1,145000000,5,1.1200;2,146000000,24,1.8500",
            text
        )
    }

    @Test
    fun bestPoint_returnsMinimumSwr() {
        assertEquals(sample.points[1], sample.bestPoint)
        assertNull(SwrBaselineCurve(emptyList()).bestPoint)
    }

    // ---------- 损坏输入 ----------

    @Test
    fun deserialize_rejectsEmptyAndMalformed() {
        val bad = listOf(
            null,
            "",
            "v1",
            "v1|2m|1",
            "v2|2m|1|",
            "v1|2m|abc|",
            "v1|2m|1|0,145000000,5",
            "v1|2m|1|0,145000000,5,1.1;1,2,3",
            "v1|2m|1|x,145000000,5,1.1",
            "v1|2m|1|0,y,5,1.1",
            "v1|2m|1|0,145000000,5,notanumber",
            "v1|2m|1|0,145000000,5,NaN",
            "v1|2m|1|0,145000000,5,Infinity",
            "v1|2m|1|0,145000000,5,-1.5",
            "v1|2m|1|0,145000000,5,1.1;",
            "v1|2m||0,1,1,1.0",
            "V1|2m|1|",
            "garbage",
            "|2m|1|",
            "v1|2m|1|0,145000000,5,1.1|extra"
        )
        for (raw in bad) {
            val result = runCatching { SwrBaselineCurve.deserialize(raw) }
            assertTrue("deserialize threw for: $raw", result.isSuccess)
            assertNull("expected null for: $raw", result.getOrNull())
        }
    }

    @Test
    fun deserialize_truncatedPrefix_returnsNull() {
        val full = sample.serialize()
        val lastPipe = full.lastIndexOf('|')
        val firstPointEnd = full.indexOf(';')
        val truncatedBeforeLastField = if (firstPointEnd > 0) full.lastIndexOf(',', firstPointEnd) + 1 else full.length - 1
        for (len in 0 until truncatedBeforeLastField) {
            if (len == lastPipe + 1) continue // 空点集头部合法：v1|<id>|<ts>|
            val suffix = full.substring(0, len)
            val result = runCatching { SwrBaselineCurve.deserialize(suffix) }
            assertTrue(result.isSuccess)
            assertNull("expected null for prefix: $suffix", result.getOrNull())
        }
    }

    @Test
    fun deserialize_rejectsIllegalBandId() {
        assertNull(SwrBaselineCurve.deserialize("v1|2m|x|0,1,1,1.0"))
        assertNull(SwrBaselineCurve.deserialize("v1|a|b|1|"))
    }

    // ---------- compute 分支 ----------

    @Test
    fun compute_bothCurves_deltaNegative() {
        val current = listOf(pt(0, 144_000_000L, 8, 1.30f), pt(1, 145_000_000L, 4, 1.05f))
        val r = SwrComparisonSummary.compute(sample, current)
        assertEquals(sample.points[1], r.baselineBest)
        assertEquals(current[1], r.currentBest)
        assertEquals(-0.07f, r.deltaSwr!!, 1e-4f)
        assertEquals("基准最低 1.12@145.000 → 当前最低 1.05@145.000 (Δ -0.07)", r.summaryText)
    }

    @Test
    fun compute_bothCurves_deltaPositive() {
        val current = listOf(pt(0, 144_000_000L, 20, 1.72f), pt(1, 145_000_000L, 12, 1.45f))
        val r = SwrComparisonSummary.compute(sample, current)
        assertEquals(0.33f, r.deltaSwr!!, 1e-4f)
        assertEquals("基准最低 1.12@145.000 → 当前最低 1.45@145.000 (Δ +0.33)", r.summaryText)
    }

    @Test
    fun compute_bothCurves_deltaZero() {
        val current = listOf(pt(0, 144_000_000L, 5, 1.12f))
        val r = SwrComparisonSummary.compute(sample, current)
        assertEquals(0f, r.deltaSwr!!, 1e-6f)
        assertEquals("基准最低 1.12@145.000 → 当前最低 1.12@144.000 (Δ +0.00)", r.summaryText)
    }

    @Test
    fun compute_onlyBaseline() {
        val r = SwrComparisonSummary.compute(sample, emptyList())
        assertEquals(sample.points[1], r.baselineBest)
        assertNull(r.currentBest)
        assertNull(r.deltaSwr)
        assertEquals("基准最低 1.12@145.000（等待新扫频）", r.summaryText)
    }

    @Test
    fun compute_onlyCurrent() {
        val current = listOf(pt(2, 146_500_000L, 30, 2.35f))
        val r = SwrComparisonSummary.compute(null, current)
        assertNull(r.baselineBest)
        assertEquals(current[0], r.currentBest)
        assertNull(r.deltaSwr)
        assertEquals("当前最低 2.35@146.500", r.summaryText)
    }

    @Test
    fun compute_noneAtAll() {
        val r1 = SwrComparisonSummary.compute(null, emptyList())
        assertEquals("暂无扫频数据", r1.summaryText)
        assertNull(r1.baselineBest)
        assertNull(r1.currentBest)
        assertNull(r1.deltaSwr)

        val r2 = SwrComparisonSummary.compute(SwrBaselineCurve(emptyList()), emptyList())
        assertEquals("暂无扫频数据", r2.summaryText)
    }
}
