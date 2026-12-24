package com.ic705.protocol.transport

/**
 * 链路往返延迟（RTT）分级：
 * - GOOD：< 50ms（绿）
 * - WARN：50..120ms（黄）
 * - BAD：> 120ms（红）
 */
enum class LinkRttGrade {
    GOOD,
    WARN,
    BAD
}

/**
 * Wi-Fi UDP 往返延迟平滑器（纯 JVM，配合单调时钟样本使用）：
 * - 丢弃负数或超过 [maxValidSampleMs] 的异常样本；
 * - 首个合法样本直接作为初值，后续采用 0.7 / 0.3 整数四舍五入指数滑动平均（EMA）。
 */
class LinkRttSmoother(
    private val maxValidSampleMs: Long = MAX_VALID_SAMPLE_MS
) {
    private var smoothedMs: Int? = null

    val currentMs: Int?
        get() = smoothedMs

    fun addSample(sampleMs: Long): Int? {
        if (sampleMs < 0L || sampleMs > maxValidSampleMs) {
            return smoothedMs
        }
        val sample = sampleMs.toInt()
        val prev = smoothedMs
        val next = if (prev == null) {
            sample
        } else {
            (prev * 7 + sample * 3 + 5) / 10
        }
        smoothedMs = next
        return next
    }

    fun reset() {
        smoothedMs = null
    }

    companion object {
        const val MAX_VALID_SAMPLE_MS: Long = 5_000L
        const val GOOD_MAX_EXCLUSIVE_MS: Int = 50
        const val WARN_MAX_INCLUSIVE_MS: Int = 120

        fun gradeOf(rttMs: Int): LinkRttGrade = when {
            rttMs < GOOD_MAX_EXCLUSIVE_MS -> LinkRttGrade.GOOD
            rttMs <= WARN_MAX_INCLUSIVE_MS -> LinkRttGrade.WARN
            else -> LinkRttGrade.BAD
        }
    }
}
