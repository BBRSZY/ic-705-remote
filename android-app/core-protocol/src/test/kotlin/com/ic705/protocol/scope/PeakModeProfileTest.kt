package com.ic705.protocol.scope

import com.ic705.protocol.civ.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PeakModeProfileTest {

    private fun buildScopeWithTwoSignals(
        lowHz: Long,
        highHz: Long,
        peak1Hz: Long,
        peak2Hz: Long,
        amp1: Int = 110,
        amp2: Int = 105,
        noise: Int = 20
    ): ByteArray {
        val n = SpectrumPeakDetector.SCOPE_POINTS
        val out = ByteArray(n) { noise.toByte() }
        val span = (highHz - lowHz).toDouble()
        fun stamp(freqHz: Long, amp: Int) {
            val idx = (((freqHz - lowHz).toDouble() / span) * (n - 1)).toInt().coerceIn(0, n - 1)
            out[idx] = amp.toByte()
            if (idx > 0) out[idx - 1] = ((amp + noise) / 2).toByte()
            if (idx < n - 1) out[idx + 1] = ((amp + noise) / 2).toByte()
        }
        stamp(peak1Hz, amp1)
        stamp(peak2Hz, amp2)
        return out
    }

    @Test
    fun fmProfilePreservesExistingDefaults() {
        val fm = SpectrumPeakDetector.modeProfile(Mode.FM)
        assertEquals(12_500L, fm.minSeparationHz)
        assertEquals(12_500L, fm.excludeVfoRadiusHz)
        assertEquals(SpectrumPeakDetector.DEFAULT_SMOOTHING, fm.smoothing)
        assertEquals(SpectrumPeakDetector.DEFAULT_PERSISTENCE_WINDOW, fm.persistenceWindow)
        assertEquals(0L, fm.carrierOffsetHz)
        assertEquals(14_074_000L, fm.alignTuneFrequency(14_074_000L))
        assertTrue(fm.summaryLabel().contains("FM"))
    }

    @Test
    fun ssbResolvesTwoAdjacent3kHzSignalsWhileFmMergesThem() {
        val lowHz = 14_150_000L
        val highHz = 14_250_000L
        val amps = buildScopeWithTwoSignals(
            lowHz = lowHz,
            highHz = highHz,
            peak1Hz = 14_200_000L,
            peak2Hz = 14_203_000L
        )
        val detector = SpectrumPeakDetector()

        val usbPeaks = detector.findPeaks(
            lowHz = lowHz,
            highHz = highHz,
            outOfRange = false,
            amplitudes = amps,
            maxPeaks = 5,
            config = SpectrumPeakDetector.modeProfile(Mode.USB).toDetectConfig()
        )
        assertEquals(2, usbPeaks.size, "USB 应分辨出相距 3 kHz 的两个独立峰，实际：$usbPeaks")

        val lsbPeaks = detector.findPeaks(
            lowHz = lowHz,
            highHz = highHz,
            outOfRange = false,
            amplitudes = amps,
            maxPeaks = 5,
            config = SpectrumPeakDetector.modeProfile(Mode.LSB).toDetectConfig()
        )
        assertEquals(2, lsbPeaks.size, "LSB 应分辨出相距 3 kHz 的两个独立峰，实际：$lsbPeaks")

        val fmPeaks = detector.findPeaks(
            lowHz = lowHz,
            highHz = highHz,
            outOfRange = false,
            amplitudes = amps,
            maxPeaks = 5,
            config = SpectrumPeakDetector.modeProfile(Mode.FM).toDetectConfig()
        )
        assertEquals(1, fmPeaks.size, "FM 宽带合并距离应将 3 kHz 相邻峰合并为 1 个，实际：$fmPeaks")
    }

    @Test
    fun ssbCarrierOffsetAlignsUsbDownAndLsbUp() {
        val usb = SpectrumPeakDetector.modeProfile(Mode.USB)
        val lsb = SpectrumPeakDetector.modeProfile(Mode.LSB)
        val cw = SpectrumPeakDetector.modeProfile(Mode.CW)
        val am = SpectrumPeakDetector.modeProfile(Mode.AM)

        assertEquals(-1_300L, usb.carrierOffsetHz)
        assertEquals(14_200_000L - 1_300L, usb.alignTuneFrequency(14_200_000L))
        assertTrue(usb.summaryLabel().contains("下偏1.3k"))

        assertEquals(1_300L, lsb.carrierOffsetHz)
        assertEquals(7_050_000L + 1_300L, lsb.alignTuneFrequency(7_050_000L))
        assertTrue(lsb.summaryLabel().contains("上偏1.3k"))

        assertTrue(cw.minSeparationHz < usb.minSeparationHz)
        assertEquals(0L, cw.carrierOffsetHz)
        assertTrue(am.minSeparationHz in 3_000L..8_000L)
        assertEquals(0L, am.carrierOffsetHz)
    }
}
