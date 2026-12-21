package com.ic705.app.ui

import com.ic705.protocol.swr.SwrPoint
import java.util.Locale

/**
 * SWR 扫频基准曲线快照（上一次扫频结果），用于与当前扫频曲线叠加对比。
 *
 * 纯 Kotlin 实现，不依赖任何 `android.*` 类型，可直接在 JVM 单元测试中验证。
 *
 * @param points 基准曲线频点（按扫频顺序存放）
 * @param bandPresetId 频段预设 id（如 `"2m"`），自定义扫频时为 `null`
 * @param savedAtMs 保存时间戳（毫秒，`0` 表示未知）
 */
data class SwrBaselineCurve(
    val points: List<SwrPoint>,
    val bandPresetId: String? = null,
    val savedAtMs: Long = 0L
) {

    /** 基准曲线最低驻波点（并列时取首个）。 */
    val bestPoint: SwrPoint? get() = points.minByOrNull { it.swr }

    /** 曲线覆盖的起始频率；无频点时返回 `0`。 */
    val startFrequencyHz: Long get() = points.firstOrNull()?.frequencyHz ?: 0L

    /** 曲线覆盖的结束频率；无频点时返回 `0`。 */
    val endFrequencyHz: Long get() = points.lastOrNull()?.frequencyHz ?: 0L

    /**
     * 序列化为纯 ASCII 单行文本：
     * `v1|<bandPresetId>|<savedAtMs>|<idx,freqHz,rawSwr,swr>;...`
     *
     * 空曲线仍输出合法头部（`v1|<id>|0|`），反序列化得到空点集曲线。
     */
    fun serialize(): String {
        val sb = StringBuilder(32 + points.size * 24)
        sb.append(TAG_V1).append(SEP)
        sb.append(bandPresetId ?: "")
        sb.append(SEP)
        sb.append(savedAtMs)
        sb.append(SEP)
        points.forEachIndexed { i, pt ->
            if (i > 0) sb.append(POINT_SEP)
            sb.append(pt.index).append(',')
                .append(pt.frequencyHz).append(',')
                .append(pt.rawSwr).append(',')
                .append(asciiFloat(pt.swr))
        }
        return sb.toString()
    }

    companion object {
        private const val TAG_V1 = "v1"
        private const val SEP = '|'
        private const val POINT_SEP = ';'
        private const val FIELD_SEP = ','

        /**
         * 健壮解析 [serialize] 输出；空串、格式错误、字段缺失或数值非法均返回 `null`，绝不抛异常。
         */
        fun deserialize(raw: String?): SwrBaselineCurve? {
            if (raw.isNullOrEmpty()) return null
            val parts = raw.split(SEP)
            if (parts.size != 4) return null
            if (parts[0] != TAG_V1) return null

            val bandId = parts[1].ifEmpty { null }
            if (bandId != null && !isSafeId(bandId)) return null
            val savedAt = parts[2].toLongOrNull() ?: return null

            val body = parts[3]
            val points: List<SwrPoint> = if (body.isEmpty()) {
                emptyList()
            } else {
                val segments = body.split(POINT_SEP)
                val list = ArrayList<SwrPoint>(segments.size)
                for (seg in segments) {
                    val fields = seg.split(FIELD_SEP)
                    if (fields.size != 4) return null
                    val idx = fields[0].toIntOrNull() ?: return null
                    val freq = fields[1].toLongOrNull() ?: return null
                    val rawSwr = fields[2].toIntOrNull() ?: return null
                    val swr = fields[3].toFloatOrNull() ?: return null
                    if (idx < 0 || freq < 0L || swr.isNaN() || swr.isInfinite() || swr < 0f) return null
                    list.add(SwrPoint(index = idx, frequencyHz = freq, rawSwr = rawSwr, swr = swr))
                }
                list
            }
            return SwrBaselineCurve(points = points, bandPresetId = bandId, savedAtMs = savedAt)
        }

        private fun isSafeId(id: String): Boolean =
            id.length <= 32 && id.all { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '-' || it == '_' }

        /** `Locale.US` 格式化浮点，确保小数点恒为 ASCII `.`。 */
        internal fun asciiFloat(value: Float): String = String.format(Locale.US, "%.4f", value)
    }
}

/**
 * 基准与当前扫频的对比结果。
 *
 * @param baselineBest 基准最低点
 * @param currentBest 当前最低点
 * @param deltaSwr `当前最低 - 基准最低`；任一缺失时为 `null`
 * @param summaryText 面向用户的一行文案
 */
data class SwrComparisonResult(
    val baselineBest: SwrPoint?,
    val currentBest: SwrPoint?,
    val deltaSwr: Float?,
    val summaryText: String
)

/** SWR 双曲线叠加对比文案生成（纯 Kotlin）。 */
object SwrComparisonSummary {

    fun compute(baseline: SwrBaselineCurve?, currentPoints: List<SwrPoint>): SwrComparisonResult {
        val baselineBest = baseline?.bestPoint
        val currentBest = currentPoints.minByOrNull { it.swr }
        val delta = if (baselineBest != null && currentBest != null) currentBest.swr - baselineBest.swr else null

        val text = when {
            baselineBest != null && currentBest != null -> format(
                "基准最低 %.2f@%.3f → 当前最低 %.2f@%.3f (Δ %+.2f)",
                baselineBest.swr,
                mhz(baselineBest),
                currentBest.swr,
                mhz(currentBest),
                delta ?: 0f
            )
            baselineBest != null -> format(
                "基准最低 %.2f@%.3f（等待新扫频）",
                baselineBest.swr,
                mhz(baselineBest)
            )
            currentBest != null -> format(
                "当前最低 %.2f@%.3f",
                currentBest.swr,
                mhz(currentBest)
            )
            else -> "暂无扫频数据"
        }
        return SwrComparisonResult(
            baselineBest = baselineBest,
            currentBest = currentBest,
            deltaSwr = delta,
            summaryText = text
        )
    }

    private fun mhz(pt: SwrPoint): Double = pt.frequencyHz / 1_000_000.0

    private fun format(pattern: String, vararg args: Any): String = String.format(Locale.US, pattern, *args)
}
