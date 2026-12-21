package com.ic705.protocol.scope

/**
 * IC-705 频谱固定边缘频段定义（CI-V 字典 3.44，共 17 段，单位 Hz）。
 */
data class ScopeFixedEdgeBand(
    val code: Int,
    val minHz: Long,
    val maxHz: Long
)

/**
 * 计算后的 `27 1E` Edge 窗口（下限/上限已按 1 kHz 对齐并钳位在频段边界内）。
 */
data class ScopeFixedEdgeWindow(
    val bandCode: Int,
    val edgeNumber: Int,
    val lowHz: Long,
    val highHz: Long
) {
    fun contains(hz: Long): Boolean = hz in lowHz..highHz
}

/**
 * 方案 A（FIX 自动跟踪 Edge 4）窗口规划器：
 * - 严格按字典 3.44 的 17 个频段边界查表；VFO 不在 17 段内返回 null（安全跳过不发送）。
 * - 固定仅操作 Edge 4（04），绝不触碰 Edge 1~3。
 * - 默认窗口宽度 1 MHz（±500 kHz），按 1_000 Hz 取整；若段宽 <= 1 MHz（如 02 段 400 kHz）则取整段；
 *   触及段界时向内平移钳位在 [bandMin, bandMax] 内。
 */
object ScopeFixedEdgePlanner {

    const val FIXED_EDGE_NUMBER = 4
    const val DEFAULT_WINDOW_HZ = 1_000_000L
    private const val STEP_HZ = 1_000L

    val BANDS: List<ScopeFixedEdgeBand> = listOf(
        ScopeFixedEdgeBand(1, 30_000L, 1_600_000L),
        ScopeFixedEdgeBand(2, 1_600_000L, 2_000_000L),
        ScopeFixedEdgeBand(3, 2_000_000L, 6_000_000L),
        ScopeFixedEdgeBand(4, 6_000_000L, 8_000_000L),
        ScopeFixedEdgeBand(5, 8_000_000L, 11_000_000L),
        ScopeFixedEdgeBand(6, 11_000_000L, 15_000_000L),
        ScopeFixedEdgeBand(7, 15_000_000L, 20_000_000L),
        ScopeFixedEdgeBand(8, 20_000_000L, 22_000_000L),
        ScopeFixedEdgeBand(9, 22_000_000L, 26_000_000L),
        ScopeFixedEdgeBand(10, 26_000_000L, 30_000_000L),
        ScopeFixedEdgeBand(11, 30_000_000L, 45_000_000L),
        ScopeFixedEdgeBand(12, 45_000_000L, 60_000_000L),
        ScopeFixedEdgeBand(13, 60_000_000L, 74_800_000L),
        ScopeFixedEdgeBand(14, 74_800_000L, 108_000_000L),
        ScopeFixedEdgeBand(15, 108_000_000L, 137_000_000L),
        ScopeFixedEdgeBand(16, 137_000_000L, 200_000_000L),
        ScopeFixedEdgeBand(17, 400_000_000L, 470_000_000L)
    )

    fun findBand(hz: Long): ScopeFixedEdgeBand? =
        BANDS.firstOrNull { hz in it.minHz..it.maxHz }

    fun planEdge4(vfoHz: Long, windowHz: Long = DEFAULT_WINDOW_HZ): ScopeFixedEdgeWindow? {
        require(windowHz > 0L) { "windowHz must be positive: $windowHz" }
        val band = findBand(vfoHz) ?: return null
        val bandWidth = band.maxHz - band.minHz
        val lowHz: Long
        val highHz: Long
        if (bandWidth <= windowHz) {
            lowHz = band.minHz
            highHz = band.maxHz
        } else {
            val centerK = ((vfoHz + STEP_HZ / 2L) / STEP_HZ) * STEP_HZ
            val half = windowHz / 2L
            var low = centerK - half
            var high = low + windowHz
            if (low < band.minHz) {
                low = band.minHz
                high = band.minHz + windowHz
            } else if (high > band.maxHz) {
                high = band.maxHz
                low = band.maxHz - windowHz
            }
            lowHz = (low / STEP_HZ) * STEP_HZ
            highHz = (high / STEP_HZ) * STEP_HZ
        }
        return ScopeFixedEdgeWindow(
            bandCode = band.code,
            edgeNumber = FIXED_EDGE_NUMBER,
            lowHz = lowHz,
            highHz = highHz
        )
    }
}
