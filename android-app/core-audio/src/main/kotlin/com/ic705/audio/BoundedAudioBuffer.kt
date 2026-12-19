package com.ic705.audio

import java.util.ArrayDeque

/**
 * 线程安全的有界接收音频缓冲队列。
 *
 * 规则：
 *  - 队列容量固定为 [maxFrames]，新帧到达时若已满，丢弃最旧帧并累加 [droppedOldFrames]；
 *  - 起播或 [clear] 后需攒够 [prefillFrames] 才开始出帧，避免刚开播连续欠载；
 *  - 出帧阶段若队列为空，累加 [underrunCount] 并回到预缓冲等待状态。
 */
class BoundedAudioBuffer(
    private val maxFrames: Int = AudioConfig.MAX_RX_QUEUE_FRAMES,
    private val prefillFrames: Int = AudioConfig.PREFILL_FRAMES
) {
    init {
        require(maxFrames >= 1) { "maxFrames must be >= 1" }
        require(prefillFrames in 1..maxFrames) { "prefillFrames must be in 1..maxFrames" }
    }

    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>(maxFrames)
    private var priming = true

    private var rxFrames = 0L
    private var txFrames = 0L
    private var txFailedFrames = 0L
    private var micPeak = 0
    private var windowRxPeak = 0
    private var lastReportedRxPeak = 0
    private var droppedOldFrames = 0L
    private var underrunCount = 0L

    fun offer(pcm: ByteArray, peak: Int = 0) {
        if (pcm.isEmpty()) return
        synchronized(lock) {
            if (queue.size >= maxFrames) {
                queue.removeFirst()
                droppedOldFrames++
            }
            queue.addLast(pcm)
            rxFrames++
            if (peak > windowRxPeak) {
                windowRxPeak = peak
                lastReportedRxPeak = peak
            }
        }
    }

    fun recordRxPeak(peak: Int) {
        synchronized(lock) {
            if (peak > windowRxPeak) {
                windowRxPeak = peak
                lastReportedRxPeak = peak
            }
        }
    }

    fun poll(): ByteArray? = synchronized(lock) {
        if (priming) {
            if (queue.size < prefillFrames) return null
            priming = false
        }
        val frame = queue.pollFirst()
        if (frame == null) {
            // 仅记录欠载但不重回 priming：避免单次丢包引发二次 80ms 憋停断音
            underrunCount++
            return null
        }
        return frame
    }

    fun recordTxFrame(peak: Int = 0) {
        synchronized(lock) {
            txFrames++
            micPeak = peak
        }
    }

    fun recordTxFailed() {
        synchronized(lock) { txFailedFrames++ }
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
            priming = true
            windowRxPeak = 0
            lastReportedRxPeak = 0
        }
    }

    fun resetAll() {
        synchronized(lock) {
            queue.clear()
            priming = true
            rxFrames = 0L
            txFrames = 0L
            txFailedFrames = 0L
            micPeak = 0
            windowRxPeak = 0
            lastReportedRxPeak = 0
            droppedOldFrames = 0L
            underrunCount = 0L
        }
    }

    fun snapshot(): AudioStats = synchronized(lock) {
        AudioStats(
            rxFrames = rxFrames,
            txFrames = txFrames,
            txFailedFrames = txFailedFrames,
            micPeak = micPeak,
            rxPeak = maxOf(windowRxPeak, lastReportedRxPeak),
            droppedOldFrames = droppedOldFrames,
            underrunCount = underrunCount,
            queuedFrames = queue.size
        )
    }

    fun snapshotAndResetRxPeak(): AudioStats = synchronized(lock) {
        val peak = windowRxPeak
        windowRxPeak = 0
        lastReportedRxPeak = peak
        AudioStats(
            rxFrames = rxFrames,
            txFrames = txFrames,
            txFailedFrames = txFailedFrames,
            micPeak = micPeak,
            rxPeak = peak,
            droppedOldFrames = droppedOldFrames,
            underrunCount = underrunCount,
            queuedFrames = queue.size
        )
    }
}
