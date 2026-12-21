package com.ic705.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * 一次性能采样快照。
 *
 * @property cpuPercent 本进程 CPU 占用（0..100f）。
 * @property pssMb 进程 PSS（MB，来自 `/proc/self/smaps_rollup` 的 `Pss:`），不可用时为 0f。
 * @property rssMb 进程 RSS（MB，来自 `/proc/self/status` 的 `VmRSS:`），不可用时为 0f。
 */
data class PerfSnapshot(
    val cpuPercent: Float,
    val pssMb: Float,
    val rssMb: Float,
)

/**
 * EXP 性能监控的纯 JVM 解析/计算工具（不触碰 `android.*`，可直接在普通单元测试中验证）。
 */
object ExpPerfParser {

    /** EXP 包名约定：以 `.exp` 结尾（如 `com.ic705.app.bodycam.exp`）。 */
    fun isExpPackageName(packageName: String?): Boolean = packageName?.endsWith(".exp") == true

    /**
     * 从 `/proc/self/stat` 单行解析进程累计 CPU 时间（clock ticks = utime + stime + cutime + cstime）。
     *
     * `/proc/<pid>/stat` 第 2 字段 `comm` 由括号包裹且可能含空格，因此先定位**最后一个** `)`；
     * 其后的第一个 token 即第 3 字段 `state`（下标 0），以此类推 `)` 后第 N 个 token（下标 N-1）
     * 对应原文件第 N+2 字段。utime、stime、cutime、cstime 为第 14、15、16、17 字段 → 下标 11..14。
     *
     * 字段缺失或含非数字时返回 null。
     */
    fun parseProcStatCpuTicks(line: String): Long? {
        val close = line.lastIndexOf(')')
        if (close < 0 || close >= line.length - 1) return null
        val fields = line.substring(close + 1).trim().split(WHITESPACE)
        if (fields.size <= STAT_INDEX_CSTIME || fields[0].isEmpty()) return null
        var total = 0L
        for (index in STAT_INDEX_UTIME..STAT_INDEX_CSTIME) {
            val ticks = fields[index].toLongOrNull() ?: return null
            if (ticks < 0L) return null
            total += ticks
        }
        return total
    }

    /**
     * 解析 `/proc/self/status` 全文里的 `VmRSS:  <n> kB`，返回 kB；缺失或非法时返回 null。
     *
     * 容忍：字段值前任意空白/Tab、前后多余空白、行尾 `\r`、单位大小写混写（`kB` / `kb` / `KB` / `Kb`）、
     * 值后无单位（部分内核/魔改内核）。不接受非数字、负数、带小数的值，也不接受其它单位（如 `MB`）。
     * 行首必须精确为 `VmRSS:`（不会误匹配 `VmRSSAnon:` 之类）。
     */
    fun parseStatusVmRssKb(statusContent: String): Long? = parseKbField(statusContent, FIELD_VM_RSS)

    /**
     * 解析 `/proc/self/smaps_rollup` 全文里的 `Pss:`（进程总 PSS，kB），返回 kB；缺失或非法时返回 null。
     *
     * 与 VmRSS 不同，内核可能输出小数（如 `Pss:   83940 kB` 或带 `\nPss:  12 kB`），
     * 因此按十进制小数解析后四舍五入到 kB。同理容忍空白、`\r` 与单位大小写。
     */
    fun parseSmapsRollupPssKb(smapsContent: String): Long? {
        val value = extractStatusValue(smapsContent, FIELD_PSS) ?: return null
        val number = stripKbUnit(value) ?: return null
        val decimal = number.toDoubleOrNull() ?: return null
        if (decimal.isNaN() || decimal < 0.0 || decimal > MAX_KB_DOUBLE) return null
        // 四舍五入（半格向上），而不是 roundToLong 的银行家舍入：0.5 → 1、2.5 → 3。
        return floor(decimal + 0.5).toLong()
    }

    /**
     * 进程 CPU 百分比：`deltaProcTicks / clockTicksPerSec / (deltaWallMs / 1000) * 100`，
     * 结果限制在 `0f..100f`（单核归一：多核同时满载也封顶 100%）。参数非正时返回 0f。
     */
    fun computeCpuPercent(
        deltaProcTicks: Long,
        deltaWallMs: Long,
        clockTicksPerSec: Long = 100L,
        cpuCores: Int = 1,
    ): Float {
        if (deltaProcTicks <= 0L || deltaWallMs <= 0L || clockTicksPerSec <= 0L) return 0f
        val cores = cpuCores.coerceAtLeast(1).toDouble()
        val cpuSeconds = deltaProcTicks.toDouble() / clockTicksPerSec.toDouble()
        val wallSeconds = deltaWallMs.toDouble() / 1000.0
        val percent = cpuSeconds / wallSeconds / cores * 100.0
        if (percent.isNaN()) return 0f
        return percent.toFloat().coerceIn(0f, 100f)
    }

    /** 紧凑单行，例如 `EXP CPU 12.3% | PSS 48MB | RSS 82MB`；`pssMb <= 0f` 时省略 PSS 段。 */
    fun formatCompactLine(snapshot: PerfSnapshot): String {
        val cpu = if (snapshot.cpuPercent.isNaN()) 0f else snapshot.cpuPercent.coerceIn(0f, 100f)
        val builder = StringBuilder("EXP CPU ")
            .append(String.format(Locale.US, "%.1f", cpu))
            .append('%')
        if (snapshot.pssMb > 0f) {
            builder.append(" | PSS ").append(formatMb(snapshot.pssMb)).append("MB")
        }
        builder.append(" | RSS ").append(formatMb(snapshot.rssMb)).append("MB")
        return builder.toString()
    }

    private fun parseKbField(content: String, fieldName: String): Long? {
        val value = extractStatusValue(content, fieldName) ?: return null
        val number = stripKbUnit(value) ?: return null
        // 只接受纯十进制数字串：拒绝 `+4096`、`0x1000`、`12 345`、`1.5` 等。
        if (number.isEmpty() || number.any { it !in '0'..'9' }) return null
        return number.toLongOrNull()
    }

    /**
     * 去掉 `/proc` 状态行的单位后缀（`kB`，大小写不敏感，可从连写 `12345kB` 中剥离）。
     *
     * 若出现其它单位（如 `MB`），说明格式不符约定，返回 null 而不是猜换算系数。
     * 数字部分原样返回（不做 `trim`，交给 `toLongOrNull` / `toDoubleOrNull` 校验）。
     */
    private fun stripKbUnit(value: String): String? {
        if (value.isEmpty()) return null
        if (value.length < 2 || !value.endsWith("kB", ignoreCase = true)) {
            // 无单位或非 kB 单位：无单位视为“数值即 kB”；含 ASCII 字母的一律视为非法。
            return if (value.any { it.isLetter() }) null else value
        }
        return value.substring(0, value.length - 2).trim()
    }

    /**
     * 提取 `/proc` 状态类文件中 `fieldName:` 后的值文本（已 `trim`）；字段缺失返回 null。
     *
     * 逐行查找，行首必须**恰好**是 `fieldName:`，避免 `VmRSS` 误匹配 `VmRSSAnon` / `VmRSSFile`。
     */
    private fun extractStatusValue(content: String, fieldName: String): String? {
        var lineStart = 0
        while (lineStart < content.length) {
            var lineEnd = content.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = content.length
            val keyLength = fieldName.length + 1
            if (lineEnd - lineStart >= keyLength &&
                content.regionMatches(lineStart, fieldName, 0, fieldName.length) &&
                content[lineStart + fieldName.length] == ':'
            ) {
                return content.substring(lineStart + keyLength, lineEnd).trim()
            }
            lineStart = lineEnd + 1
        }
        return null
    }

    private fun formatMb(value: Float): String =
        if (value.isNaN() || value < 0f) "0" else value.roundToLong().toString()

    private const val STAT_INDEX_UTIME = 11
    private const val STAT_INDEX_CSTIME = 14
    private const val FIELD_VM_RSS = "VmRSS"
    private const val FIELD_PSS = "Pss"
    private const val MAX_KB_DOUBLE = 1e15
    private val WHITESPACE = Regex("\\s+")
}

/**
 * EXP 版本专用的进程性能监控（CPU / PSS / RSS）。
 *
 * 行为约定：
 *  - 仅当 `context.packageName` 以 `.exp` 结尾时才允许 [start]；否则 [start] 直接返回，
 *    不创建线程、不注册任何回调。
 *  - 采样全部在后台 `HandlerThread("exp-perf-monitor")` 上完成，主线程不做任何文件 I/O；
 *    间隔 [SAMPLE_INTERVAL_MS]。
 *  - **零 Binder / IPC**：内存只读 `/proc/self/status`（`VmRSS:`）与 `/proc/self/smaps_rollup`
 *    （`Pss:`，可选）；CPU 只读 `/proc/self/stat`。不调用
 *    `ActivityManager.getProcessMemoryInfo()` / `Debug.getMemoryInfo()`，避免 Binder 往返。
 *  - 结果通过主线程 [Handler]（`Looper.getMainLooper()`）回调 [onSnapshot]。
 *  - [stop] 立即移除采样回调并停止采样；[release] 停止并退出后台线程，之后再次 [start] 会重建线程。
 *
 * 非 EXP 包名时 `isEligible == false`，`isRunning` 始终为 false。
 */
class ExpPerfMonitor(
    private val context: Context,
    private val onSnapshot: (String) -> Unit,
) {

    private val lock = Any()

    /** 采样调度线程；主线程回调用的 Handler。 */
    private var samplingHandler: Handler? = null
    private var mainHandler: Handler? = null
    private var workerThread: HandlerThread? = null

    @Volatile
    private var running = false

    @Volatile
    private var released = false

    /** 上一帧累计 CPU ticks 与对应墙钟时刻（-1 表示尚未有基线）。 */
    private var lastProcTicks = -1L
    private var lastSampleAtMs = -1L

    /** 包名是否满足 EXP 约定。 */
    val isEligible: Boolean
        get() = ExpPerfParser.isExpPackageName(safePackageName())

    /** 当前是否处于采样状态。 */
    val isRunning: Boolean
        get() = running

    private val sampleTask = Runnable { sampleTick() }

    /** 启动周期采样；非 EXP 包名或已 [release] 时直接返回，重复调用无副作用。 */
    fun start() {
        if (released || !isEligible) return
        synchronized(lock) {
            if (released || running) return
            val handler = ensureHandler() ?: return
            lastProcTicks = -1L
            lastSampleAtMs = -1L
            running = true
            handler.removeCallbacks(sampleTask)
            handler.post(sampleTask)
        }
    }

    /** 立即移除采样回调并停止采样（后台线程保留，可再次 [start]）。 */
    fun stop() {
        synchronized(lock) {
            running = false
            samplingHandler?.removeCallbacks(sampleTask)
            samplingHandler?.removeCallbacksAndMessages(null)
        }
    }

    /** 停止采样并退出后台线程。 */
    fun release() {
        val worker: HandlerThread?
        synchronized(lock) {
            running = false
            released = true
            samplingHandler?.removeCallbacksAndMessages(null)
            samplingHandler = null
            mainHandler = null
            worker = workerThread
            workerThread = null
            lastProcTicks = -1L
            lastSampleAtMs = -1L
        }
        if (worker != null) {
            worker.quitSafely()
            try {
                worker.join(JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** 调用方需持有 [lock]。 */
    private fun ensureHandler(): Handler? {
        samplingHandler?.let { return it }
        val worker = HandlerThread(THREAD_NAME)
        return try {
            worker.start()
            workerThread = worker
            Handler(worker.looper).also { samplingHandler = it }
        } catch (_: RuntimeException) {
            worker.quitSafely()
            workerThread = null
            null
        }
    }

    private fun sampleTick() {
        synchronized(lock) {
            if (!running) return
        }

        val nowMs = SystemClock.elapsedRealtime()
        val procTicks = readProcTicks()
        val rssKb = readStatusVmRssKb()
        val pssKb = readSmapsRollupPssKb()

        val cpuPercent = if (procTicks != null && lastProcTicks >= 0L && nowMs > lastSampleAtMs) {
            ExpPerfParser.computeCpuPercent(
                deltaProcTicks = procTicks - lastProcTicks,
                deltaWallMs = nowMs - lastSampleAtMs,
                clockTicksPerSec = CLOCK_TICKS_PER_SEC,
                cpuCores = Runtime.getRuntime().availableProcessors(),
            )
        } else {
            0f
        }
        if (procTicks != null) lastProcTicks = procTicks
        lastSampleAtMs = nowMs

        val snapshot = PerfSnapshot(
            cpuPercent = cpuPercent,
            pssMb = if (pssKb != null) pssKb / 1024f else 0f,
            rssMb = if (rssKb != null) rssKb / 1024f else 0f,
        )
        val line = ExpPerfParser.formatCompactLine(snapshot)

        synchronized(lock) {
            if (!running) return
            val handler = samplingHandler ?: return
            val main = mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }
            handler.postDelayed(sampleTask, SAMPLE_INTERVAL_MS)
            main.post { if (running) emit(line) }
        }
    }

    private fun emit(line: String) {
        try {
            onSnapshot(line)
        } catch (_: RuntimeException) {
            // 回调方异常不得中断采样循环。
        }
    }

    private fun readProcTicks(): Long? = readProcFile(PROC_SELF_STAT) { ExpPerfParser.parseProcStatCpuTicks(it) }

    private fun readStatusVmRssKb(): Long? = readProcFile(PROC_SELF_STATUS) { ExpPerfParser.parseStatusVmRssKb(it) }

    private fun readSmapsRollupPssKb(): Long? =
        readProcFile(PROC_SELF_SMAPS_ROLLUP) { ExpPerfParser.parseSmapsRollupPssKb(it) }

    /**
     * 读取 `/proc` 伪文件并解析；失败一律按“不可用”处理（返回 null）。
     *
     * 文件不存在 / 无权限（如部分设备的 `smaps_rollup`）/ 读取中断都不应打断采样循环。
     * 整个过程只在后台 [THREAD_NAME] 线程上发生，纯文件读取，不产生 Binder 往返。
     */
    private fun readProcFile(path: String, parse: (String) -> Long?): Long? {
        val content = try {
            File(path).readText()
        } catch (_: Exception) {
            return null
        }
        return try {
            parse(content)
        } catch (_: Exception) {
            null
        }
    }

    private fun safePackageName(): String? =
        try {
            context.packageName
        } catch (_: RuntimeException) {
            null
        }

    companion object {
        const val SAMPLE_INTERVAL_MS = 2000L
        const val THREAD_NAME = "exp-perf-monitor"
        private const val CLOCK_TICKS_PER_SEC = 100L
        private const val JOIN_TIMEOUT_MS = 1_000L
        private const val PROC_SELF_STAT = "/proc/self/stat"
        private const val PROC_SELF_STATUS = "/proc/self/status"
        private const val PROC_SELF_SMAPS_ROLLUP = "/proc/self/smaps_rollup"
    }
}
