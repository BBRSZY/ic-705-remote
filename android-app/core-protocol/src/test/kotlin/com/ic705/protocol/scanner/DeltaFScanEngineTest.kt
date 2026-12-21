package com.ic705.protocol.scanner

import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.CivScanCommands
import com.ic705.protocol.civ.DeltaFSpan
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeltaFScanEngineTest {

    private class FakeDeltaFPort : DeltaFScanRadioPort {
        var memoryMode = false
        var splitEnabled = false
        var noiseSqlOpen: Boolean? = false
        var toneSqlOpen: Boolean? = false
        var rejectStart = false
        var currentFreqHz: Long? = 145_000_000L
        var throwOnReadSql = false

        val log = mutableListOf<String>()
        var cancelCount = 0

        override suspend fun isMemoryMode(): Boolean = memoryMode
        override suspend fun isSplitEnabled(): Boolean = splitEnabled

        override suspend fun readNoiseSquelchOpen(timeoutMs: Long): Boolean? {
            if (throwOnReadSql) throw IllegalStateException("simulated link error")
            log += "READ_15_01"
            return noiseSqlOpen
        }

        override suspend fun readToneSquelchOpen(timeoutMs: Long): Boolean? {
            log += "READ_15_05"
            return toneSqlOpen
        }

        override suspend fun setDeltaFSpan(span: DeltaFSpan): Boolean {
            log += "SPAN_%02X".format(span.subCommand)
            return true
        }

        override suspend fun setScanResume(on: Boolean): Boolean {
            log += if (on) "RESUME_D3" else "RESUME_D0"
            return true
        }

        override suspend fun startDeltaFScan(fine: Boolean): Boolean {
            log += if (fine) "START_13" else "START_03"
            return !rejectStart
        }

        override suspend fun cancelDeltaFScan(): Boolean {
            cancelCount++
            log += "CANCEL_00"
            return true
        }

        override suspend fun readCurrentFrequencyHz(timeoutMs: Long): Long? {
            log += "READ_03"
            return currentFreqHz
        }
    }

    @Test
    fun civScanCommandsEncodeExpectedBytes() {
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0x00, 0xFD.toByte()),
            CivScanCommands.cancelScan().encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0x03, 0xFD.toByte()),
            CivScanCommands.startDeltaFScan(fine = false).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0x13, 0xFD.toByte()),
            CivScanCommands.startDeltaFScan(fine = true).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0xA4.toByte(), 0xFD.toByte()),
            CivScanCommands.setDeltaFSpan(DeltaFSpan.SPAN_50K).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0xD3.toByte(), 0xFD.toByte()),
            CivScanCommands.setScanResume(true).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x0E, 0xD0.toByte(), 0xFD.toByte()),
            CivScanCommands.setScanResume(false).encode()
        )
        assertContentEquals(
            byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x15, 0x05, 0xFD.toByte()),
            CivScanCommands.readToneSquelchStatus().encode()
        )
    }

    @Test
    fun parseSquelch1501And1505Replies() {
        val f1 = CivFrame(0xE0, 0xA4, 0x15, 0x05, byteArrayOf(0x01))
        val f2 = CivFrame(0xE0, 0xA4, 0x15, 0x05, byteArrayOf(0x00, 0x00))
        val bad = CivFrame(0xE0, 0xA4, 0x15, 0x05, byteArrayOf(0x09))
        assertEquals(true, CivScanCommands.parseSquelchStatus(f1, CivScanCommands.SUB_TONE_SQUELCH))
        assertEquals(false, CivScanCommands.parseSquelchStatus(f2, CivScanCommands.SUB_TONE_SQUELCH))
        assertNull(CivScanCommands.parseSquelchStatus(bad, CivScanCommands.SUB_TONE_SQUELCH))
    }

    @Test
    fun blocksMemoryModeSplitAndOpenSquelchWithoutSending0E03() = runTest {
        val port = FakeDeltaFPort()
        val engine = DeltaFScanEngine(port, TestScope(StandardTestDispatcher(testScheduler)))

        // MEMO 模式拦截
        port.memoryMode = true
        assertTrue(engine.start())
        runCurrent()
        assertEquals(DeltaFScanStatus.IDLE, engine.state.value.status)
        assertEquals(DeltaFStopReason.PRECONDITION_MEMO_MODE, engine.state.value.stopReason)
        assertFalse(port.log.contains("START_03"))
        assertEquals(0, port.cancelCount)

        // SPLIT 开启拦截
        port.memoryMode = false
        port.splitEnabled = true
        assertTrue(engine.start())
        runCurrent()
        assertEquals(DeltaFStopReason.PRECONDITION_SPLIT_ON, engine.state.value.stopReason)
        assertFalse(port.log.contains("START_03"))

        // 15 01 已为 01（静噪常开）拦截
        port.splitEnabled = false
        port.noiseSqlOpen = true
        assertTrue(engine.start())
        runCurrent()
        assertEquals(DeltaFStopReason.PRECONDITION_SQL_OPEN, engine.state.value.stopReason)
        assertFalse(port.log.contains("START_03"))
    }

    @Test
    fun hitHoldReadsFrequencyDedupsAndSendsCancel0E00OnStop() = runTest {
        val port = FakeDeltaFPort()
        var now = 1_000L
        val engine = DeltaFScanEngine(port, TestScope(StandardTestDispatcher(testScheduler)), clock = { now })

        assertTrue(engine.start(DeltaFScanConfig(span = DeltaFSpan.SPAN_20K, fineStep = true, scanResume = true, pollIntervalMs = 50L)))
        runCurrent()
        assertEquals(DeltaFScanStatus.SCANNING, engine.state.value.status)
        assertTrue(port.log.contains("SPAN_A3"))
        assertTrue(port.log.contains("RESUME_D3"))
        assertTrue(port.log.contains("START_13"))

        // 模拟停台命中 145.025 MHz，随后在容差范围内再命中一次 145.0252 MHz
        port.currentFreqHz = 145_025_000L
        port.noiseSqlOpen = true
        now = 1_200L
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(DeltaFScanStatus.HIT_HOLD, engine.state.value.status)
        assertEquals(1, engine.state.value.hits.size)
        assertEquals(145_025_000L, engine.state.value.hits[0].frequencyHz)

        port.currentFreqHz = 145_025_200L
        now = 1_400L
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(1, engine.state.value.hits.size)
        assertEquals(2, engine.state.value.hits[0].hitCount)

        // 出现另一独立信号 145.050 MHz
        port.currentFreqHz = 145_050_000L
        now = 1_600L
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(2, engine.state.value.hits.size)

        // 主动停止必须在 NonCancellable 中补发 0E 00
        engine.stop(DeltaFStopReason.USER_STOP)
        runCurrent()
        assertEquals(DeltaFScanStatus.IDLE, engine.state.value.status)
        assertEquals(DeltaFStopReason.USER_STOP, engine.state.value.stopReason)
        assertEquals(1, port.cancelCount)
    }

    @Test
    fun pttPressedAndExceptionAlwaysTriggerCancel0E00() = runTest {
        val port = FakeDeltaFPort()
        val engine = DeltaFScanEngine(port, TestScope(StandardTestDispatcher(testScheduler)))

        assertTrue(engine.start(DeltaFScanConfig(pollIntervalMs = 50L)))
        runCurrent()
        assertEquals(DeltaFScanStatus.SCANNING, engine.state.value.status)

        engine.onPttPressed()
        runCurrent()
        assertEquals(DeltaFScanStatus.IDLE, engine.state.value.status)
        assertEquals(DeltaFStopReason.PTT_PRESSED, engine.state.value.stopReason)
        assertEquals(1, port.cancelCount)

        // 释放 PTT 后再次启动，在轮询期间抛异常也必须补发 0E 00
        engine.onPttReleased()
        assertTrue(engine.start(DeltaFScanConfig(pollIntervalMs = 50L)))
        runCurrent()
        port.throwOnReadSql = true
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(DeltaFScanStatus.IDLE, engine.state.value.status)
        assertEquals(DeltaFStopReason.SCAN_ERROR, engine.state.value.stopReason)
        assertEquals(2, port.cancelCount)
    }

    @Test
    fun recordHitQuantizesTo1KhzAndMergesWithinModeBandwidth() {
        var hits = DeltaFScanEngine.recordHit(emptyList(), 439_463_100L, 1_000L, 12_500L)
        hits = DeltaFScanEngine.recordHit(hits, 439_466_300L, 2_000L, 12_500L)
        assertEquals(1, hits.size)
        assertEquals(439_463_000L, hits[0].frequencyHz)
        assertEquals(2, hits[0].hitCount)

        // 超出 FM ±12.5 kHz 半宽的另一频点应独立记录
        hits = DeltaFScanEngine.recordHit(hits, 439_480_200L, 3_000L, 12_500L)
        assertEquals(2, hits.size)
        assertEquals(439_480_000L, hits[1].frequencyHz)
    }
}
