package com.ic705.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

class QsoWavRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `buildFileName formats yyyyMMdd_HHmmss_freq_mode wav`() {
        // 2026-12-11 07:30:05 UTC
        val utc = TimeZone.getTimeZone("UTC")
        val ts = 1796974205000L
        val name = QsoWavRecorder.buildFileName(ts, 14_270_000L, "USB", utc)
        assertEquals("20261211_073005_14270000_USB.wav", name)
    }

    @Test
    fun `stop writes valid 44-byte RIFF WAV header and exact duration`() {
        val outFile = File(tempFolder.root, "qso_test.wav")
        val recorder = QsoWavRecorder()
        recorder.start(outFile)
        assertTrue(recorder.isRecording())

        // 写入 2 秒 12kHz 16-bit mono PCM (48,000 字节)
        val chunk = ByteArray(24_000) { 0x12 }
        recorder.writePcm(chunk)
        recorder.writePcm(chunk)
        recorder.stop()

        assertFalse(recorder.isRecording())
        assertEquals(44L + 48_000L, outFile.length())

        val bytes = outFile.readBytes()
        assertWavHeader(bytes, expectedDataBytes = 48_000)
    }

    @Test
    fun `close after abnormal abort still patches WAV header lengths`() {
        val outFile = File(tempFolder.root, "qso_abort.wav")
        val recorder = QsoWavRecorder()
        recorder.start(outFile)
        recorder.writePcm(ByteArray(12_000)) // 0.5 秒
        // 模拟未调用 stop() 直接 close()（如 try-with-resources / 异常退出）
        recorder.close()

        assertFalse(recorder.isRecording())
        assertEquals(44L + 12_000L, outFile.length())
        assertWavHeader(outFile.readBytes(), expectedDataBytes = 12_000)
    }

    private fun assertWavHeader(bytes: ByteArray, expectedDataBytes: Int) {
        val bb = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedDataBytes, bb.getInt(4))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM
        assertEquals(1.toShort(), bb.getShort(22)) // mono
        assertEquals(12_000, bb.getInt(24)) // sample rate
        assertEquals(24_000, bb.getInt(28)) // byte rate
        assertEquals(2.toShort(), bb.getShort(32)) // block align
        assertEquals(16.toShort(), bb.getShort(34)) // bits per sample
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
        assertEquals(expectedDataBytes, bb.getInt(40))
    }
}
