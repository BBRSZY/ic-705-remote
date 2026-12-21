package com.ic705.protocol.scope

import com.ic705.protocol.civ.CivFrame
import com.ic705.protocol.civ.Frequency
import com.ic705.protocol.civ.Bcd

/**
 * 频谱显示模式：Center（00）、Fixed（01）、Scroll-C（02）、Scroll-F（03）。
 *
 * 依据 `docs/IC-705_CI-V_指令字典.json`（3.41）：
 * - 00 (Center)：start 为中心频率，end 为半带宽；
 * - 01 (Fixed) / 02 (Scroll-C) / 03 (Scroll-F)：start 为下限频率，end 为上限频率；
 *   当跨度跨过 0 Hz 时，start 第 5 字节高半字节可能为 0xF（负频），需用 [Frequency.decodeSigned] 安全处理。
 */
enum class ScopeMode(val wire: Int, val shortLabel: String) {
    CENTER(0x00, "CTR"),
    FIXED(0x01, "FIX"),
    SCROLL_C(0x02, "SCR-C"),
    SCROLL_F(0x03, "SCR-F");

    companion object {
        fun fromWire(value: Int): ScopeMode? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * 一次完整扫频。
 *
 * [lowHz]/[highHz] 是**归一化后的绝对边缘频率**：Center 模式下电台报的是
 * “中心频率 + 带宽”，必须自己换算成 center±bw，否则画出来的横轴是错的。
 */
data class ScopeSweep(
    val mode: ScopeMode,
    val centerHz: Long,
    val lowHz: Long,
    val highHz: Long,
    val outOfRange: Boolean,
    val amplitudes: ByteArray
) {
    val pointCount: Int get() = amplitudes.size

    /** 0..1 归一化幅度；ICs 原始点值域是 0..160，不是 0..255。越界返回 0，不崩。 */
    fun normalized(index: Int): Float {
        if (index !in amplitudes.indices) return 0f
        return ((amplitudes[index].toInt() and 0xFF).coerceIn(0, WAVEFORM_MAX)) / WAVEFORM_MAX.toFloat()
    }

    fun frequencyAt(index: Int): Long {
        if (pointCount <= 1) return centerHz
        val i = index.coerceIn(0, pointCount - 1)
        return lowHz + (highHz - lowHz) * i / (pointCount - 1)
    }

    fun indexAt(hz: Long): Int {
        if (pointCount <= 1 || highHz == lowHz) return 0
        val ratio = (hz - lowHz).toDouble() / (highHz - lowHz).toDouble()
        return (ratio * (pointCount - 1)).toInt().coerceIn(0, pointCount - 1)
    }

    companion object {
        const val WAVEFORM_MAX = 160
        const val IC705_POINTS = 475
    }
}

/**
 * CI-V 0x27 0x00 分包重组器。
 *
 * IC-705 在 WLAN 下一帧就是完整的（seqMax=1），USB 才分 11 段；但协议允许
 * 任意分段，所以这里按通用情况实现：
 *  - 同一扫频的片段按 seq（1..seqMax）累积，齐全才出帧；
 *  - 新扫频以 seq==1 开始，遇到新的 seq==1 立即丢弃旧残片（丢包恢复）；
 *  - 乱序到达可以接受（先用 map 存，再按序号拼接）。
 *
 * 不做“等到超时才丢弃”：纯状态机没有时钟，避免把时间语义塞进协议层；
 * 上层在长时间无完整帧时调用 [reset]。
 */
class ScopeAssembler(private val expectedPoints: Int = ScopeSweep.IC705_POINTS) {

    private data class Meta(
        val mode: ScopeMode,
        val firstFreq: Long,
        val secondFreq: Long,
        val outOfRange: Boolean
    )

    private var meta: Meta? = null
    private var seqMax: Int = 0
    private var parts: MutableMap<Int, ByteArray> = HashMap()

    var completedSweeps: Long = 0
        private set
    var droppedPartialSweeps: Long = 0
        private set
    var malformedFrames: Long = 0
        private set

    fun reset() {
        meta = null
        seqMax = 0
        parts = HashMap()
    }

    /**
     * 喂入一帧。不是 0x27 0x00 的帧返回 null（调用方自己分派）。
     * 返回非 null 表示一个完整扫频可以绘制了。
     */
    fun offer(frame: CivFrame): ScopeSweep? {
        if (frame.command != 0x27 || frame.subCommand != 0x00) return null
        val payload = frame.data

        // 数据布局：00(固定) seq seqMax mode start5 end5 outOfRange [waveform...]
        if (payload.size < 15) {
            malformedFrames++
            return null
        }
        if (payload[0].toInt() != 0x00) {
            malformedFrames++
            return null
        }
        val seq = Bcd.decodeByte(payload[1])
        val max = Bcd.decodeByte(payload[2])
        val mode = ScopeMode.fromWire(Bcd.decodeByte(payload[3]) ?: -1)
        val start = Frequency.decodeSigned(payload, 4, 5)
        val end = Frequency.decode(payload, 9, 5)
        val outOfRange = (payload[14].toInt() and 0xFF) == 0x01
        val waveform = payload.copyOfRange(15, payload.size)

        if (seq == null || max == null || mode == null || start == null || end == null) {
            malformedFrames++
            return null
        }
        if (max < 1 || seq < 1 || seq > max) {
            malformedFrames++
            return null
        }
        if (!isPlausibleGeometry(mode, start, end)) {
            // 中心频率 < 半带宽会算出负的横轴起点，Fixed 的边缘顺序颠倒也一样；
            // 这些帧无法正确绘制，丢弃并计数，不猜一个“看起来差不多”的结果。
            malformedFrames++
            return null
        }

        if (seq == 1) {
            if (parts.isNotEmpty()) droppedPartialSweeps++
            parts = HashMap()
            seqMax = max
            meta = Meta(mode, start, end, outOfRange)
        } else if (seqMax == 0 || max != seqMax) {
            // 没收到 seq 1 就收到中间片段：不知道这次扫频的元数据，丢弃。
            droppedPartialSweeps++
            return null
        }

        if (outOfRange) {
            // 出界帧没有波形，但仍带频率/模式，可以用来更新横轴。
            val m = meta ?: return null
            reset()
            completedSweeps++
            return buildSweep(m, ByteArray(0))
        }

        parts[seq] = waveform

        val complete = parts.size == seqMax && (1..seqMax).all { parts.containsKey(it) }
        if (!complete) return null

        val merged = ByteArray(seqMax * expectedPoints)
        for (i in 1..seqMax) {
            val chunk = parts[i]!!
            if (chunk.size != expectedPoints) {
                malformedFrames++
                reset()
                return null
            }
            chunk.copyInto(merged, (i - 1) * expectedPoints)
        }

        val m = meta ?: run {
            reset()
            return null
        }
        reset()
        completedSweeps++
        return buildSweep(m, merged)
    }

    /**
     * 频率字段的几何自检：
     *  - Center：字段一是中心频率、字段二是半跨度，中心必须大于半跨度；
     *  - Fixed / Scroll-C / Scroll-F：字段二 > 字段一 且字段二为正（允许字段一为 0xF 负频下限）。
     */
    private fun isPlausibleGeometry(mode: ScopeMode, start: Long, end: Long): Boolean = when (mode) {
        ScopeMode.CENTER -> end > 0 && start > end
        ScopeMode.FIXED, ScopeMode.SCROLL_C, ScopeMode.SCROLL_F -> end > 0 && end > start
    }

    private fun buildSweep(m: Meta, amplitudes: ByteArray): ScopeSweep {
        val (low, high, center) = when (m.mode) {
            // Center：start 字段是中心频率，end 字段是带宽，跨度 = 2 × 带宽。
            ScopeMode.CENTER -> Triple(
                (m.firstFreq - m.secondFreq).coerceAtLeast(0L),
                m.firstFreq + m.secondFreq,
                m.firstFreq
            )
            // Fixed / Scroll-C / Scroll-F：两个字段就是左右边缘，负频下限安全钳位到 >= 0。
            ScopeMode.FIXED, ScopeMode.SCROLL_C, ScopeMode.SCROLL_F -> {
                val safeLow = m.firstFreq.coerceAtLeast(0L)
                val safeHigh = m.secondFreq.coerceAtLeast(safeLow + 1L)
                Triple(
                    safeLow,
                    safeHigh,
                    (safeLow + safeHigh) / 2
                )
            }
        }
        return ScopeSweep(
            mode = m.mode,
            centerHz = center,
            lowHz = low,
            highHz = high,
            outOfRange = m.outOfRange,
            amplitudes = amplitudes
        )
    }
}
