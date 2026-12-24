package com.ic705.audio

/**
 * 线程安全、零频繁 GC 分配的固定容量 PCM 环形缓冲区。
 *
 * 默认适配 12 kHz / 16-bit / 单声道（24,000 B/s），30 秒固定占用 720,000 字节（约 720 KB）。
 * 写入路径仅执行原地 `System.arraycopy`，不分配临时字节数组。
 */
class PcmRingBuffer(
    val sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
    val channels: Int = AudioConfig.CHANNELS,
    val bytesPerSample: Int = AudioConfig.BYTES_PER_SAMPLE,
    val durationSeconds: Int = DEFAULT_DURATION_SECONDS
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
        require(channels > 0) { "channels must be positive: $channels" }
        require(bytesPerSample > 0) { "bytesPerSample must be positive: $bytesPerSample" }
        require(durationSeconds > 0) { "durationSeconds must be positive: $durationSeconds" }
    }

    val bytesPerSecond: Int = sampleRateHz * channels * bytesPerSample
    val capacityBytes: Int = bytesPerSecond * durationSeconds

    private val lock = Any()
    private val buffer = ByteArray(capacityBytes)
    private var writePos = 0
    private var filledBytes = 0

    fun write(src: ByteArray, offset: Int = 0, length: Int = src.size - offset) {
        if (length <= 0) return
        require(offset >= 0 && offset + length <= src.size) {
            "Invalid slice: offset=$offset, length=$length, size=${src.size}"
        }
        synchronized(lock) {
            var srcOffset = offset
            var remaining = length
            if (remaining >= capacityBytes) {
                // 单次写入超过总容量时，仅保留最新的 capacityBytes 尾部数据
                srcOffset += remaining - capacityBytes
                System.arraycopy(src, srcOffset, buffer, 0, capacityBytes)
                writePos = 0
                filledBytes = capacityBytes
                return
            }

            val firstChunk = minOf(remaining, capacityBytes - writePos)
            System.arraycopy(src, srcOffset, buffer, writePos, firstChunk)
            val secondChunk = remaining - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(src, srcOffset + firstChunk, buffer, 0, secondChunk)
                writePos = secondChunk
            } else {
                writePos = (writePos + firstChunk) % capacityBytes
            }
            filledBytes = minOf(capacityBytes, filledBytes + remaining)
        }
    }

    fun availableBytes(): Int = synchronized(lock) { filledBytes }

    fun availableSeconds(): Int = synchronized(lock) {
        if (bytesPerSecond <= 0) 0 else (filledBytes / bytesPerSecond)
    }

    fun clear() {
        synchronized(lock) {
            writePos = 0
            filledBytes = 0
        }
    }

    /** 截取最近 [seconds] 秒的 PCM 快照（按时间从旧到新顺序拼接）。 */
    fun snapshotLastSeconds(seconds: Int): ByteArray {
        require(seconds > 0) { "seconds must be positive: $seconds" }
        val requestedLong = seconds.toLong() * bytesPerSecond.toLong()
        val requested = requestedLong.coerceAtMost(capacityBytes.toLong()).toInt()
        return snapshotLastBytes(requested)
    }

    /** 截取最近 [requestedBytes] 字节的 PCM 快照（按时间从旧到新顺序拼接）。 */
    fun snapshotLastBytes(requestedBytes: Int): ByteArray {
        if (requestedBytes <= 0) return ByteArray(0)
        synchronized(lock) {
            val count = minOf(requestedBytes, filledBytes)
            if (count == 0) return ByteArray(0)

            val out = ByteArray(count)
            val startPos = (writePos - count + capacityBytes) % capacityBytes
            val firstPart = minOf(count, capacityBytes - startPos)
            System.arraycopy(buffer, startPos, out, 0, firstPart)
            val secondPart = count - firstPart
            if (secondPart > 0) {
                System.arraycopy(buffer, 0, out, firstPart, secondPart)
            }
            return out
        }
    }

    companion object {
        const val DEFAULT_DURATION_SECONDS = 30
    }
}
