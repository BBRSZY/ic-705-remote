package com.ic705.protocol.meter

import com.ic705.protocol.civ.CivCommands
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeterTest {

    @Test
    fun `scale interpolates linearly and clamps outside range`() {
        val points = listOf(10 to 1f, 20 to 2f, 40 to 6f)
        assertEquals(1f, MeterScale.interpolate(-5, points), 0.001f)
        assertEquals(1f, MeterScale.interpolate(10, points), 0.001f)
        assertEquals(1.5f, MeterScale.interpolate(15, points), 0.001f)
        assertEquals(4f, MeterScale.interpolate(30, points), 0.001f)
        assertEquals(6f, MeterScale.interpolate(40, points), 0.001f)
        assertEquals(6f, MeterScale.interpolate(300, points), 0.001f)
    }

    @Test
    fun `s meter calibration and formatting follow spec`() {
        assertTrue(MeterCalibration.calibrated)
        assertEquals("S0", MeterCalibration.formatValue(MeterId.S_METER, -10))
        assertEquals("S0", MeterCalibration.formatValue(MeterId.S_METER, 0))
        assertEquals("S1", MeterCalibration.formatValue(MeterId.S_METER, 1))
        assertEquals("S1", MeterCalibration.formatValue(MeterId.S_METER, 20))
        assertEquals("S9", MeterCalibration.formatValue(MeterId.S_METER, 119))
        assertEquals("S9", MeterCalibration.formatValue(MeterId.S_METER, 120))
        assertEquals("S9+1", MeterCalibration.formatValue(MeterId.S_METER, 121))
        assertEquals("S9+59", MeterCalibration.formatValue(MeterId.S_METER, 240))
        assertEquals("S9+60", MeterCalibration.formatValue(MeterId.S_METER, 241))
        assertEquals("S9+60", MeterCalibration.formatValue(MeterId.S_METER, 255))

        val scale = MeterCalibration.scaleFor(MeterId.S_METER)
        var last = -1f
        for (raw in 0..255) {
            val v = scale.valueOf(raw)
            assertTrue(v >= last)
            last = v
        }
    }

    @Test
    fun `power calibration matches 13-point curve and clamps`() {
        assertEquals(0.0f, MeterCalibration.reading(MeterId.POWER, -1).value, 0.001f)
        assertEquals(0.0f, MeterCalibration.reading(MeterId.POWER, 0).value, 0.001f)
        assertEquals(0.5f, MeterCalibration.reading(MeterId.POWER, 21).value, 0.001f)
        assertEquals(1.0f, MeterCalibration.reading(MeterId.POWER, 43).value, 0.001f)
        assertEquals(2.0f, MeterCalibration.reading(MeterId.POWER, 83).value, 0.001f)
        assertEquals(3.8f, MeterCalibration.reading(MeterId.POWER, 120).value, 0.001f)
        assertEquals(5.0f, MeterCalibration.reading(MeterId.POWER, 143).value, 0.001f)
        assertEquals(10.0f, MeterCalibration.reading(MeterId.POWER, 213).value, 0.001f)
        assertEquals(10.0f + 2.0f * (241f - 213f) / (255f - 213f), MeterCalibration.reading(MeterId.POWER, 241).value, 0.001f)
        assertEquals(12.0f, MeterCalibration.reading(MeterId.POWER, 255).value, 0.001f)
        assertEquals(12.0f, MeterCalibration.reading(MeterId.POWER, 300).value, 0.001f)
        assertEquals("5.0W", MeterCalibration.formatValue(MeterId.POWER, 143))
        assertEquals("12.0W", MeterCalibration.formatValue(MeterId.POWER, 255))
    }

    @Test
    fun `swr calibration matches keypoints and alarm threshold`() {
        assertEquals(1.0f, MeterCalibration.reading(MeterId.SWR, 0).value, 0.001f)
        assertEquals(1.5f, MeterCalibration.reading(MeterId.SWR, 48).value, 0.001f)
        assertEquals(2.0f, MeterCalibration.reading(MeterId.SWR, 80).value, 0.001f)
        assertEquals(3.0f, MeterCalibration.reading(MeterId.SWR, 120).value, 0.001f)
        assertEquals(6.0f, MeterCalibration.reading(MeterId.SWR, 240).value, 0.001f)
        assertEquals(6.0f, MeterCalibration.reading(MeterId.SWR, 241).value, 0.001f)
        assertEquals(6.0f, MeterCalibration.reading(MeterId.SWR, 255).value, 0.001f)
        assertEquals("1.5", MeterCalibration.formatValue(MeterId.SWR, 48))
        assertEquals("3.0", MeterCalibration.formatValue(MeterId.SWR, 120))

        assertFalse(MeterCalibration.isSwrAlarm(119))
        assertTrue(MeterCalibration.isSwrAlarm(120))
    }

    @Test
    fun `alc calibration matches normal and over-limit zones`() {
        assertEquals(0.0f, MeterCalibration.reading(MeterId.ALC, 0).value, 0.001f)
        assertEquals(0.5f, MeterCalibration.reading(MeterId.ALC, 60).value, 0.001f)
        assertEquals(1.0f, MeterCalibration.reading(MeterId.ALC, 120).value, 0.001f)
        assertEquals(1.896f, MeterCalibration.reading(MeterId.ALC, 241).value, 0.01f)
        assertEquals(2.0f, MeterCalibration.reading(MeterId.ALC, 255).value, 0.001f)
        assertFalse(MeterCalibration.isAlcOverLimit(120))
        assertTrue(MeterCalibration.isAlcOverLimit(121))
        assertEquals("1.0", MeterCalibration.formatValue(MeterId.ALC, 120))
    }

    @Test
    fun `comp calibration matches 0 to 30 dB curve`() {
        assertEquals(0.0f, MeterCalibration.reading(MeterId.COMP, 0).value, 0.001f)
        assertEquals(13.846f, MeterCalibration.reading(MeterId.COMP, 120).value, 0.01f)
        assertEquals(15.0f, MeterCalibration.reading(MeterId.COMP, 130).value, 0.001f)
        assertEquals(30.0f, MeterCalibration.reading(MeterId.COMP, 241).value, 0.001f)
        assertEquals(30.0f, MeterCalibration.reading(MeterId.COMP, 255).value, 0.001f)
        assertEquals("15dB", MeterCalibration.formatValue(MeterId.COMP, 130))
        assertEquals("30dB", MeterCalibration.formatValue(MeterId.COMP, 241))
    }

    @Test
    fun `vd and id linear calibration clamp at 241`() {
        assertEquals(0.0f, MeterCalibration.reading(MeterId.VD, 0).value, 0.001f)
        assertEquals(120f * 16f / 241f, MeterCalibration.reading(MeterId.VD, 120).value, 0.001f)
        assertEquals(16.0f, MeterCalibration.reading(MeterId.VD, 241).value, 0.001f)
        assertEquals(16.0f, MeterCalibration.reading(MeterId.VD, 255).value, 0.001f)
        assertEquals("16.0V", MeterCalibration.formatValue(MeterId.VD, 241))

        assertEquals(0.0f, MeterCalibration.reading(MeterId.ID, 0).value, 0.001f)
        assertEquals(120f * 4f / 241f, MeterCalibration.reading(MeterId.ID, 120).value, 0.001f)
        assertEquals(4.0f, MeterCalibration.reading(MeterId.ID, 241).value, 0.001f)
        assertEquals(4.0f, MeterCalibration.reading(MeterId.ID, 255).value, 0.001f)
        assertEquals("4.00A", MeterCalibration.formatValue(MeterId.ID, 241))
    }

    @Test
    fun `reading clamps out of range raw and normalizes consistently`() {
        assertEquals(255, MeterCalibration.reading(MeterId.SWR, 400).raw)
        assertEquals(0, MeterCalibration.reading(MeterId.SWR, -5).raw)
        assertEquals(0f, MeterCalibration.normalizedOf(MeterId.SWR, 0), 0.001f)
        assertEquals(1f, MeterCalibration.normalizedOf(MeterId.SWR, 240), 0.001f)
        assertEquals(1f, MeterCalibration.normalizedOf(MeterId.POWER, 255), 0.001f)
        assertEquals(1f, MeterCalibration.normalizedOf(MeterId.VD, 241), 0.001f)
        assertEquals(1f, MeterCalibration.normalizedOf(MeterId.ID, 241), 0.001f)
    }

    @Test
    fun `poller only reads s meter while receiving`() {
        val poller = MeterPoller(rxIntervalMs = 250, txIntervalMs = 150)
        assertEquals(CivCommands.METER_S_METER, poller.next(tx = false, nowMs = 0))
        assertNull(poller.next(tx = false, nowMs = 100))
        assertEquals(CivCommands.METER_S_METER, poller.next(tx = false, nowMs = 250))
    }

    @Test
    fun `poller rotates transmit meters`() {
        val poller = MeterPoller(rxIntervalMs = 250, txIntervalMs = 100)
        var t = 0L
        val seen = ArrayList<Int>()
        repeat(MeterPoller.TX_ORDER.size) {
            seen.add(poller.next(tx = true, nowMs = t)!!)
            t += 100
        }
        assertEquals(MeterPoller.TX_ORDER.toList(), seen)
        assertEquals(CivCommands.METER_POWER, poller.next(tx = true, nowMs = t))
    }

    @Test
    fun `reset restarts polling immediately`() {
        val poller = MeterPoller()
        poller.next(tx = false, nowMs = 0)
        assertNull(poller.next(tx = false, nowMs = 1))
        poller.reset()
        assertEquals(CivCommands.METER_S_METER, poller.next(tx = false, nowMs = 1))
    }
}
