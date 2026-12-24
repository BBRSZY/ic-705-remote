package com.ic705.protocol.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinkRttSmootherTest {

    @Test
    fun initializesFromFirstSampleAndSmoothsWithEma() {
        val smoother = LinkRttSmoother()
        assertNull(smoother.currentMs)

        // 首样本直通
        assertEquals(20, smoother.addSample(20L))
        // (20 * 7 + 40 * 3 + 5) / 10 = 265 / 10 = 26
        assertEquals(26, smoother.addSample(40L))
        // (26 * 7 + 26 * 3 + 5) / 10 = 265 / 10 = 26
        assertEquals(26, smoother.addSample(26L))
        // (26 * 7 + 100 * 3 + 5) / 10 = 487 / 10 = 48
        assertEquals(48, smoother.addSample(100L))
    }

    @Test
    fun ignoresNegativeAndOutlierSamplesAndResetsCleanly() {
        val smoother = LinkRttSmoother()
        assertNull(smoother.addSample(-5L))
        assertNull(smoother.addSample(5_001L))

        assertEquals(30, smoother.addSample(30L))
        assertEquals(30, smoother.addSample(-1L))
        assertEquals(30, smoother.addSample(9_999L))

        smoother.reset()
        assertNull(smoother.currentMs)
        assertEquals(80, smoother.addSample(80L))
    }

    @Test
    fun gradesRttThresholdsAccurately() {
        assertEquals(LinkRttGrade.GOOD, LinkRttSmoother.gradeOf(0))
        assertEquals(LinkRttGrade.GOOD, LinkRttSmoother.gradeOf(49))
        assertEquals(LinkRttGrade.WARN, LinkRttSmoother.gradeOf(50))
        assertEquals(LinkRttGrade.WARN, LinkRttSmoother.gradeOf(120))
        assertEquals(LinkRttGrade.BAD, LinkRttSmoother.gradeOf(121))
        assertEquals(LinkRttGrade.BAD, LinkRttSmoother.gradeOf(350))
    }
}
