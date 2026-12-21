package com.ic705.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 本地音频文件直注发射源（支持 API 25+，双端通用）：
 * - 优先识别标准 16-bit PCM WAV 直接流式读取；
 * - 其余格式（MP3 / M4A / AAC / OGG / FLAC 等）通过 MediaExtractor + MediaCodec 解码为 16-bit PCM；
 * - 经 [TxPcmProcessor] 下混、线性重采样至 12kHz 单声道并做增益/限幅，按 20ms 实时节拍输出 480B 帧。
 */
class LocalFileTxAudioSource(
    private val context: Context,
    private val uriString: String,
    private val loopEnabled: Boolean,
    private val gainDbProvider: () -> Int,
    private val onPlaybackEnded: (() -> Unit)? = null,
    private val realtimePacing: Boolean = true,
    private val stopAtEndOfStream: Boolean = false
) : AudioCaptureSource {

    private val processor = TxPcmProcessor()
    private val outScratch = ByteArray(16384)
    private var ringQueue = ByteArray(32768)
    private var queueHead = 0
    private var queueTail = 0

    @Volatile
    private var closed = false
    private var reachedEnd = false
    private var notifiedEnded = false
    private var nextFrameDeadlineNs = 0L

    // WAV 流状态
    private var wavStream: InputStream? = null
    private var wavSampleRate = 0
    private var wavChannels = 1
    private var wavRemainingDataBytes = 0L
    private var wavReadBuf = ByteArray(4096)

    // MediaExtractor + MediaCodec 状态
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var codecInputDone = false
    private var codecOutputDone = false
    private var codecSampleRate = 44100
    private var codecChannels = 1
    private var codecReadBuf = ByteArray(8192)
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun open() {
        closed = false
        reachedEnd = false
        notifiedEnded = false
        queueHead = 0
        queueTail = 0
        nextFrameDeadlineNs = 0L
        processor.reset()
        openDecoderAtStart()
    }

    override fun readFrame(buffer: ByteArray): Int {
        if (closed) return -1
        if (realtimePacing) {
            paceNextFrame()
            if (closed) return -1
        }

        var stallIterations = 0
        while (queuedBytes() < buffer.size && !reachedEnd && !closed) {
            val before = queuedBytes()
            fillMoreDecodedPcm()
            if (queuedBytes() > before || reachedEnd || closed) {
                stallIterations = 0
            } else if (++stallIterations >= MAX_STALL_DECODE_ITERATIONS) {
                reachedEnd = true
                break
            }
        }

        val available = queuedBytes()
        if (available >= buffer.size) {
            popBytes(buffer, 0, buffer.size)
            return buffer.size
        }

        if (available > 0) {
            popBytes(buffer, 0, available)
            buffer.fill(0, available, buffer.size)
            return buffer.size
        }

        // 单次播放结束：若用于离线 WAV 渲染则立即返回 -1 结束循环；否则输出静音帧保持 Wi-Fi 通道不报错
        if (!notifiedEnded) {
            notifiedEnded = true
            onPlaybackEnded?.invoke()
        }
        if (stopAtEndOfStream) {
            return -1
        }
        buffer.fill(0)
        return buffer.size
    }

    override fun abort() {
        // 仅设置停止标志，避免跨线程直接操作 MediaCodec/MediaExtractor 引发死锁或崩溃
        closed = true
    }

    @Synchronized
    override fun close() {
        closed = true
        closeDecoder()
    }

    private fun paceNextFrame() {
        val now = System.nanoTime()
        if (nextFrameDeadlineNs == 0L) {
            nextFrameDeadlineNs = now + FRAME_DURATION_NS
            return
        }
        val waitNs = nextFrameDeadlineNs - now
        if (waitNs > 1_000_000L) {
            try {
                Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        nextFrameDeadlineNs += FRAME_DURATION_NS
        if (System.nanoTime() - nextFrameDeadlineNs > FRAME_DURATION_NS * 4) {
            nextFrameDeadlineNs = System.nanoTime() + FRAME_DURATION_NS
        }
    }

    private fun openDecoderAtStart() {
        closeDecoder()
        val uri = Uri.parse(uriString)
        if (tryOpenPcmWav(uri)) return
        openMediaCodec(uri)
    }

    private fun tryOpenPcmWav(uri: Uri): Boolean {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法打开本地音频文件（请重新选择授权）")
        return try {
            val header = ByteArray(12)
            if (readFully(stream, header, 12) < 12) {
                stream.close()
                return false
            }
            val riff = String(header, 0, 4, Charsets.US_ASCII)
            val wave = String(header, 8, 4, Charsets.US_ASCII)
            if (riff != "RIFF" || wave != "WAVE") {
                stream.close()
                return false
            }
            var foundFmt = false
            var audioFormat = 0
            var channels = 1
            var sampleRate = 44100
            var bitsPerSample = 16
            val chunkHdr = ByteArray(8)
            while (readFully(stream, chunkHdr, 8) == 8) {
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (id == "fmt ") {
                    val fmtLen = minOf(size, 64L).toInt()
                    val fmtBuf = ByteArray(fmtLen)
                    if (readFully(stream, fmtBuf, fmtLen) < 16) break
                    val bb = ByteBuffer.wrap(fmtBuf).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.short.toInt() and 0xFFFF
                    channels = bb.short.toInt() and 0xFFFF
                    sampleRate = bb.int
                    bb.int // byteRate
                    bb.short // blockAlign
                    bitsPerSample = bb.short.toInt() and 0xFFFF
                    if (size > fmtLen) skipFully(stream, size - fmtLen)
                    foundFmt = true
                } else if (id == "data" && foundFmt) {
                    if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..8 || sampleRate <= 0) {
                        stream.close()
                        return false
                    }
                    wavStream = stream
                    wavChannels = channels
                    wavSampleRate = sampleRate
                    wavRemainingDataBytes = size
                    return true
                } else {
                    skipFully(stream, size + (size and 1L))
                }
            }
            stream.close()
            false
        } catch (t: Throwable) {
            try { stream.close() } catch (_: Throwable) {}
            false
        }
    }

    private fun openMediaCodec(uri: Uri) {
        val ext = MediaExtractor()
        try {
            val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IllegalStateException("无法读取本地音频文件（权限可能已失效，请重新选择）")
            afd.use {
                ext.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            var audioTrackIndex = -1
            var selectedFormat: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    selectedFormat = fmt
                    break
                }
            }
            val fmt = selectedFormat ?: throw IllegalStateException("所选文件不包含有效音轨")
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("未知音频格式")
            ext.selectTrack(audioTrackIndex)
            codecSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            codecChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val mc = MediaCodec.createDecoderByType(mime)
            mc.configure(fmt, null, null, 0)
            mc.start()
            extractor = ext
            codec = mc
            codecInputDone = false
            codecOutputDone = false
        } catch (t: Throwable) {
            try { ext.release() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun fillMoreDecodedPcm() {
        val ws = wavStream
        if (ws != null) {
            if (wavRemainingDataBytes <= 0L) {
                handleEndOfStream()
                return
            }
            val toRead = minOf(wavReadBuf.size.toLong(), wavRemainingDataBytes).toInt()
            val read = ws.read(wavReadBuf, 0, toRead)
            if (read <= 0) {
                handleEndOfStream()
                return
            }
            wavRemainingDataBytes -= read
            val outBytes = processor.processToMono16Le(
                srcPcm16Le = wavReadBuf,
                srcByteCount = read,
                srcSampleRateHz = wavSampleRate,
                srcChannels = wavChannels,
                gainDb = gainDbProvider(),
                dstOut = outScratch
            )
            if (outBytes > 0) pushBytes(outScratch, outBytes)
            return
        }

        val ext = extractor ?: run {
            reachedEnd = true
            return
        }
        val mc = codec ?: run {
            reachedEnd = true
            return
        }

        if (!codecInputDone) {
            val inIdx = mc.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = inputBufferCompat(mc, inIdx)
                val sampleSize = if (inBuf != null) ext.readSampleData(inBuf, 0) else -1
                if (sampleSize < 0) {
                    mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    codecInputDone = true
                } else {
                    mc.queueInputBuffer(inIdx, 0, sampleSize, ext.sampleTime, 0)
                    ext.advance()
                }
            }
        }

        val outIdx = mc.dequeueOutputBuffer(bufferInfo, 5_000L)
        when {
            outIdx >= 0 -> {
                val outBuf = outputBufferCompat(mc, outIdx)
                if (outBuf != null && bufferInfo.size > 0 &&
                    bufferInfo.offset >= 0 &&
                    bufferInfo.offset + bufferInfo.size <= outBuf.capacity()
                ) {
                    if (codecReadBuf.size < bufferInfo.size) {
                        codecReadBuf = ByteArray(bufferInfo.size)
                    }
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    outBuf.get(codecReadBuf, 0, bufferInfo.size)
                    val outBytes = processor.processToMono16Le(
                        srcPcm16Le = codecReadBuf,
                        srcByteCount = bufferInfo.size,
                        srcSampleRateHz = codecSampleRate,
                        srcChannels = codecChannels,
                        gainDb = gainDbProvider(),
                        dstOut = outScratch
                    )
                    if (outBytes > 0) pushBytes(outScratch, outBytes)
                }
                mc.releaseOutputBuffer(outIdx, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    codecOutputDone = true
                    handleEndOfStream()
                }
            }
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val newFmt = mc.outputFormat
                if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    codecSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
                if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    codecChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        }
    }

    private fun handleEndOfStream() {
        if (loopEnabled && !closed) {
            processor.reset()
            openDecoderAtStart()
        } else {
            reachedEnd = true
        }
    }

    private fun closeDecoder() {
        try { wavStream?.close() } catch (_: Throwable) {}
        wavStream = null
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { extractor?.release() } catch (_: Throwable) {}
        extractor = null
    }

    private fun queuedBytes(): Int = queueTail - queueHead

    private fun pushBytes(src: ByteArray, len: Int) {
        if (queueHead > 0 && ringQueue.size - queueTail < len) {
            val remaining = queueTail - queueHead
            System.arraycopy(ringQueue, queueHead, ringQueue, 0, remaining)
            queueHead = 0
            queueTail = remaining
        }
        if (ringQueue.size - queueTail < len) {
            ringQueue = ringQueue.copyOf(maxOf(ringQueue.size * 2, queueTail + len))
        }
        System.arraycopy(src, 0, ringQueue, queueTail, len)
        queueTail += len
    }

    private fun popBytes(dst: ByteArray, dstOff: Int, len: Int) {
        System.arraycopy(ringQueue, queueHead, dst, dstOff, len)
        queueHead += len
        if (queueHead == queueTail) {
            queueHead = 0
            queueTail = 0
        }
    }

    @Suppress("DEPRECATION")
    private fun inputBufferCompat(mc: MediaCodec, index: Int): ByteBuffer? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            mc.getInputBuffer(index)
        } else {
            mc.inputBuffers[index]
        }

    @Suppress("DEPRECATION")
    private fun outputBufferCompat(mc: MediaCodec, index: Int): ByteBuffer? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            mc.getOutputBuffer(index)
        } else {
            mc.outputBuffers[index]
        }

    private fun readFully(stream: InputStream, buf: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = stream.read(buf, total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun skipFully(stream: InputStream, bytes: Long) {
        var rem = bytes
        while (rem > 0L) {
            val skipped = stream.skip(rem)
            if (skipped <= 0L) {
                if (stream.read() < 0) break
                rem -= 1L
            } else {
                rem -= skipped
            }
        }
    }

    companion object {
        private const val FRAME_DURATION_NS = AudioConfig.FRAME_DURATION_MS * 1_000_000L
        private const val MAX_STALL_DECODE_ITERATIONS = 400
    }
}
