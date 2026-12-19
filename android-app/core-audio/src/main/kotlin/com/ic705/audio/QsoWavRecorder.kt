package com.ic705.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 通联 WAV 录制器（标准 44 字节 RIFF/WAV 头 + 12 kHz / 16-bit / 单声道 LPCM）。
 *
 * 无论正常 [stop] 还是异常中止后 [close]，都会回写 RIFF 与 data 块长度头，
 * 保证输出文件可被标准播放器与分析工具直接读取。
 */
class QsoWavRecorder(
    private val sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
    private val channels: Int = AudioConfig.CHANNELS,
    private val bitsPerSample: Int = AudioConfig.BYTES_PER_SAMPLE * 8
) : Closeable {

    private val lock = Any()
    private var raf: RandomAccessFile? = null
    private var currentFile: File? = null
    private var dataBytesWritten: Long = 0L
    private var recording = false

    fun isRecording(): Boolean = synchronized(lock) { recording }

    fun writtenDataBytes(): Long = synchronized(lock) { dataBytesWritten }

    fun start(outputFile: File) {
        synchronized(lock) {
            stopInternal()
            outputFile.parentFile?.mkdirs()
            val file = RandomAccessFile(outputFile, "rw")
            try {
                file.setLength(0L)
                file.write(buildWavHeader(0L, sampleRateHz, channels, bitsPerSample))
                raf = file
                currentFile = outputFile
                dataBytesWritten = 0L
                recording = true
            } catch (t: Throwable) {
                runCatching { file.close() }
                throw t
            }
        }
    }

    fun writePcm(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset) {
        if (length <= 0) return
        require(offset >= 0 && offset + length <= pcm.size) {
            "Invalid slice: offset=$offset, length=$length, size=${pcm.size}"
        }
        synchronized(lock) {
            val file = raf ?: error("QsoWavRecorder is not started")
            file.write(pcm, offset, length)
            dataBytesWritten += length.toLong()
        }
    }

    /** 结束录制并回写 44 字节 WAV 头部长度字段。 */
    fun stop(): File? = synchronized(lock) {
        stopInternal()
    }

    override fun close() {
        synchronized(lock) {
            stopInternal()
        }
    }

    private fun stopInternal(): File? {
        val file = raf ?: return null
        val finishedFile = currentFile
        try {
            file.seek(0L)
            file.write(buildWavHeader(dataBytesWritten, sampleRateHz, channels, bitsPerSample))
            file.fd.sync()
        } finally {
            runCatching { file.close() }
            raf = null
            currentFile = null
            recording = false
        }
        return finishedFile
    }

    companion object {
        const val WAV_HEADER_BYTES = 44

        /**
         * 生成规范通联录音文件名：`yyyyMMdd_HHmmss_<freq>_<mode>.wav`。
         */
        fun buildFileName(
            timestampMs: Long,
            frequencyHz: Long,
            modeLabel: String,
            timeZone: TimeZone = TimeZone.getDefault()
        ): String {
            val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                this.timeZone = timeZone
            }
            val ts = sdf.format(Date(timestampMs))
            val sanitizedMode = modeLabel
                .trim()
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .ifEmpty { "UNK" }
            return "${ts}_${frequencyHz}_${sanitizedMode}.wav"
        }

        /**
         * 构造标准 44 字节小端序 RIFF/WAV 文件头。
         */
        fun buildWavHeader(
            dataBytes: Long,
            sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
            channels: Int = AudioConfig.CHANNELS,
            bitsPerSample: Int = AudioConfig.BYTES_PER_SAMPLE * 8
        ): ByteArray {
            val clampedDataBytes = dataBytes.coerceIn(0L, 0xFFFF_FFFFL - 36L)
            val riffChunkSize = 36L + clampedDataBytes
            val blockAlign = channels * (bitsPerSample / 8)
            val byteRate = sampleRateHz.toLong() * blockAlign.toLong()

            val header = ByteArray(WAV_HEADER_BYTES)
            // RIFF chunk descriptor
            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            writeIntLe(header, 4, riffChunkSize.toInt())
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()

            // fmt sub-chunk
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            writeIntLe(header, 16, 16) // PCM subchunk1 size
            writeShortLe(header, 20, 1) // AudioFormat = 1 (PCM)
            writeShortLe(header, 22, channels)
            writeIntLe(header, 24, sampleRateHz)
            writeIntLe(header, 28, byteRate.toInt())
            writeShortLe(header, 32, blockAlign)
            writeShortLe(header, 34, bitsPerSample)

            // data sub-chunk
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            writeIntLe(header, 40, clampedDataBytes.toInt())
            return header
        }

        private fun writeIntLe(dst: ByteArray, offset: Int, value: Int) {
            dst[offset] = (value and 0xFF).toByte()
            dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        private fun writeShortLe(dst: ByteArray, offset: Int, value: Int) {
            dst[offset] = (value and 0xFF).toByte()
            dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
    }
}
