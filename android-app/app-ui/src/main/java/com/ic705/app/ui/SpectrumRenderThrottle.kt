package com.ic705.app.ui

import com.ic705.app.ScopeFpsOption

/**
 * 频谱与瀑布图渲染节流纯逻辑状态机（无 Android View 依赖，可在 JVM 单测直接验证）：
 * - 视图不可见或未附加窗口时直接短路，跳过像素写入与重绘；
 * - 依据用户设定的 `30 / 20 / 15 / 10 / 5 fps` 控制重绘间隔；
 * - 开启低性能模式时，同步节流瀑布图像素行写入频率，避免主线程高频搬移像素。
 */
class SpectrumRenderThrottle {

    data class Decision(
        val accepted: Boolean,
        val shouldPushWaterfallRow: Boolean,
        val shouldInvalidateNow: Boolean,
        val delayMs: Long
    )

    var lowPerformanceMode: Boolean = false
        private set

    var drawIntervalMs: Long = ScopeFpsOption.FPS_20.intervalMs
        private set

    private var lastDrawRequestMs: Long = 0L
    private var hasDrawnOnce: Boolean = false

    fun configure(lowPerf: Boolean, fps: Int): Boolean {
        val filterChanged = lowPerformanceMode != lowPerf
        lowPerformanceMode = lowPerf
        drawIntervalMs = ScopeFpsOption.fromFps(fps).intervalMs
        return filterChanged
    }

    fun onSweep(visible: Boolean, nowMs: Long): Decision {
        if (!visible) {
            return Decision(
                accepted = false,
                shouldPushWaterfallRow = false,
                shouldInvalidateNow = false,
                delayMs = 0L
            )
        }
        val elapsed = if (hasDrawnOnce) nowMs - lastDrawRequestMs else drawIntervalMs
        val shouldDrawNow = elapsed >= drawIntervalMs
        if (shouldDrawNow) {
            hasDrawnOnce = true
            lastDrawRequestMs = nowMs
        }
        val shouldPushRow = !lowPerformanceMode || shouldDrawNow
        val delay = if (shouldDrawNow) 0L else (drawIntervalMs - elapsed).coerceAtLeast(1L)
        return Decision(
            accepted = true,
            shouldPushWaterfallRow = shouldPushRow,
            shouldInvalidateNow = shouldDrawNow,
            delayMs = delay
        )
    }

    fun markDrawn(nowMs: Long) {
        hasDrawnOnce = true
        lastDrawRequestMs = nowMs
    }

    fun reset() {
        hasDrawnOnce = false
        lastDrawRequestMs = 0L
    }
}
