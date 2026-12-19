package com.ic705.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectrumRenderThrottleTest {

    @Test
    fun invisibleShortCircuitsPixelWriteAndInvalidate() {
        val throttle = SpectrumRenderThrottle()
        throttle.configure(lowPerf = false, fps = 20)

        val hidden = throttle.onSweep(visible = false, nowMs = 100L)
        assertFalse(hidden.accepted)
        assertFalse(hidden.shouldPushWaterfallRow)
        assertFalse(hidden.shouldInvalidateNow)
        assertEquals(0L, hidden.delayMs)
    }

    @Test
    fun lowPerfModeThrottlesWaterfallRowAndToggleReturnsFilterChanged() {
        val throttle = SpectrumRenderThrottle()

        // 默认 lowPerf=false，切换到 true 时返回 filterChanged=true
        assertTrue(throttle.configure(lowPerf = true, fps = 10))
        assertFalse(throttle.configure(lowPerf = true, fps = 10))
        assertEquals(100L, throttle.drawIntervalMs)

        // 首帧立即放行
        val first = throttle.onSweep(visible = true, nowMs = 1_000L)
        assertTrue(first.accepted)
        assertTrue(first.shouldPushWaterfallRow)
        assertTrue(first.shouldInvalidateNow)

        // 100ms 内的帧在低性能模式下不写入瀑布图行，也不立即 invalidate
        val mid = throttle.onSweep(visible = true, nowMs = 1_040L)
        assertTrue(mid.accepted)
        assertFalse(mid.shouldPushWaterfallRow)
        assertFalse(mid.shouldInvalidateNow)
        assertEquals(60L, mid.delayMs)

        // 关闭低性能模式并切到 30fps（33ms）：非低性能模式下每帧均写入瀑布图行，invalidate 仍按 33ms 节流
        assertTrue(throttle.configure(lowPerf = false, fps = 30))
        assertEquals(33L, throttle.drawIntervalMs)
        val stdMid = throttle.onSweep(visible = true, nowMs = 1_015L)
        assertTrue(stdMid.accepted)
        assertTrue(stdMid.shouldPushWaterfallRow)
        assertFalse(stdMid.shouldInvalidateNow)
        assertEquals(18L, stdMid.delayMs)
    }
}
