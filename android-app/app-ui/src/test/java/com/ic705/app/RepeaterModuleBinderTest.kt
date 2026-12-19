package com.ic705.app

import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RepeaterModuleBinderTest {

    @Test
    fun parseCustomOffsetMhzToHzValidatesRange() {
        assertEquals(600_000L, RepeaterModuleBinder.parseCustomOffsetMhzToHz("0.600"))
        assertEquals(5_000_000L, RepeaterModuleBinder.parseCustomOffsetMhzToHz("5.0"))
        assertEquals(0L, RepeaterModuleBinder.parseCustomOffsetMhzToHz("0"))
        assertNull(RepeaterModuleBinder.parseCustomOffsetMhzToHz(""))
        assertNull(RepeaterModuleBinder.parseCustomOffsetMhzToHz("-1.0"))
        assertNull(RepeaterModuleBinder.parseCustomOffsetMhzToHz("55.0"))
        assertNull(RepeaterModuleBinder.parseCustomOffsetMhzToHz("abc"))
    }

    @Test
    fun formatRepeaterSummaryFormatsVfoAndMemoryStates() {
        val vfoState = RadioUiState(
            memoryMode = false,
            duplexMode = DuplexMode.DUP_MINUS,
            offsetHz = RepeaterPresets.VHF_OFFSET_HZ,
            toneMode = ToneMode.TONE,
            toneTenthsHz = 885
        )
        assertEquals("VFO | DUP- 0.600M | TONE 88.5 Hz", RepeaterModuleBinder.formatRepeaterSummary(vfoState))

        val memoState = RadioUiState(
            memoryMode = true,
            memoryChannel = 12,
            duplexMode = DuplexMode.DUP_PLUS,
            offsetHz = RepeaterPresets.UHF_OFFSET_HZ,
            toneMode = ToneMode.DTCS,
            dtcsCode = 23,
            dtcsPolarity = DtcsPolarity.NORMAL_NORMAL
        )
        assertEquals("MEMO CH12 | DUP+ 5.000M | DTCS 023 (N/N)", RepeaterModuleBinder.formatRepeaterSummary(memoState))
    }
}
