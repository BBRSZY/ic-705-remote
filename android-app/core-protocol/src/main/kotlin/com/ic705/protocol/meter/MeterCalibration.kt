package com.ic705.protocol.meter

import java.util.Locale
import kotlin.math.roundToInt

/**
 * IC-705 CI-V 0x15 多用表物理量标定与格式化（纯 JVM）。
 *
 * 将电台返回的 0..255 原始寄存器值按实测/官方分段标定曲线换算为物理量与单位：
 * - S_METER：S0..S9 / S9+1..S9+60
 * - POWER：0..12 W（13 点分段线性插值）
 * - SWR：1.0..6.0（5 点分段线性插值）
 * - ALC：0.0..2.0（0..120 正常区，>120 超限区）
 * - COMP：0..30 dB（3 点分段线性插值）
 * - VD：0..16 V（0..241 线性映射，预留 [VD_MAX_VOLTS] 便于真机复验微调）
 * - ID：0..4 A（0..241 线性映射）
 */
enum class MeterId { S_METER, POWER, SWR, ALC, COMP, VD, ID }

data class CalibrationPoint(val raw: Int, val value: Float)

/**
 * 分段线性标定表。点按 raw 升序排列；超出两端点时夹逼到首尾值。
 */
class MeterScale(points: List<CalibrationPoint>) {

    private val points: List<Pair<Int, Float>> = points
        .sortedBy { it.raw }
        .map { it.raw to it.value }

    init {
        require(this.points.size >= 2) { "a scale needs at least two points" }
        require(this.points.map { it.first }.toSet().size == this.points.size) {
            "duplicate raw values in scale"
        }
    }

    fun valueOf(raw: Int): Float = interpolate(raw.coerceIn(0, 255), points)

    companion object {
        /**
         * 通用分段线性插值：超出 [points] 两端点时夹逼到首尾值，区间内线性插值。
         */
        fun interpolate(raw: Int, points: List<Pair<Int, Float>>): Float {
            require(points.size >= 2) { "a scale needs at least two points" }
            val sorted = points.sortedBy { it.first }
            if (raw <= sorted.first().first) return sorted.first().second
            if (raw >= sorted.last().first) return sorted.last().second
            for (i in 1 until sorted.size) {
                val hi = sorted[i]
                if (raw <= hi.first) {
                    val lo = sorted[i - 1]
                    val span = (hi.first - lo.first).toFloat()
                    if (span <= 0f) return hi.second
                    val ratio = (raw - lo.first) / span
                    return lo.second + (hi.second - lo.second) * ratio
                }
            }
            return sorted.last().second
        }

        val S_METER_POINTS: List<Pair<Int, Float>> = listOf(
            0 to 0f,
            120 to 9f,
            241 to 15f
        )

        val S_METER_SCALE = MeterScale(
            S_METER_POINTS.map { CalibrationPoint(it.first, it.second) }
        )
    }
}

/** 一个表项的一次读数（[value] 为标定后的物理量）。 */
data class MeterReading(val id: MeterId, val raw: Int, val value: Float, val calibrated: Boolean)

object MeterCalibration {

    const val calibrated: Boolean = true

    /** SWR 告警阈值：raw >= 120 对应标定 SWR >= 3.0。 */
    const val SWR_ALARM_RAW: Int = 120

    /** ALC 超限阈值：0..120 为正常区，>120 为超限区。 */
    const val ALC_OVER_LIMIT_RAW: Int = 120

    /** Vd 满量程上限（raw=241 对应电压，便于对照 IC-705 屏显微调）。 */
    const val VD_MAX_VOLTS: Float = 16.0f

    /** Id 满量程上限（raw=241 对应电流 4 A）。 */
    const val ID_MAX_AMPS: Float = 4.0f

    val POWER_POINTS: List<Pair<Int, Float>> = listOf(
        0 to 0.0f,
        21 to 0.5f,
        43 to 1.0f,
        65 to 1.5f,
        83 to 2.0f,
        95 to 2.5f,
        105 to 3.0f,
        114 to 3.5f,
        124 to 4.0f,
        143 to 5.0f,
        183 to 7.5f,
        213 to 10.0f,
        255 to 12.0f
    )

    val SWR_POINTS: List<Pair<Int, Float>> = listOf(
        0 to 1.0f,
        48 to 1.5f,
        80 to 2.0f,
        120 to 3.0f,
        240 to 6.0f
    )

    val ALC_POINTS: List<Pair<Int, Float>> = listOf(
        0 to 0.0f,
        120 to 1.0f,
        255 to 2.0f
    )

    val COMP_POINTS: List<Pair<Int, Float>> = listOf(
        0 to 0.0f,
        130 to 15.0f,
        241 to 30.0f
    )

    private val powerScale = MeterScale(POWER_POINTS.map { CalibrationPoint(it.first, it.second) })
    private val swrScale = MeterScale(SWR_POINTS.map { CalibrationPoint(it.first, it.second) })
    private val alcScale = MeterScale(ALC_POINTS.map { CalibrationPoint(it.first, it.second) })
    private val compScale = MeterScale(COMP_POINTS.map { CalibrationPoint(it.first, it.second) })

    /** Vd 电压（0..241 -> 0..16 V），单独封装便于真机对照微调。 */
    fun calibrateVd(raw: Int): Float = raw.coerceIn(0, 241) * VD_MAX_VOLTS / 241f

    /** Id 电流（0..241 -> 0..4 A）。 */
    fun calibrateId(raw: Int): Float = raw.coerceIn(0, 241) * ID_MAX_AMPS / 241f

    fun scaleFor(id: MeterId): MeterScale = when (id) {
        MeterId.S_METER -> MeterScale.S_METER_SCALE
        MeterId.POWER -> powerScale
        MeterId.SWR -> swrScale
        MeterId.ALC -> alcScale
        MeterId.COMP -> compScale
        MeterId.VD -> MeterScale(listOf(CalibrationPoint(0, 0f), CalibrationPoint(241, VD_MAX_VOLTS)))
        MeterId.ID -> MeterScale(listOf(CalibrationPoint(0, 0f), CalibrationPoint(241, ID_MAX_AMPS)))
    }

    fun valueOf(id: MeterId, raw: Int): Float {
        val clamped = raw.coerceIn(0, 255)
        return when (id) {
            MeterId.VD -> calibrateVd(clamped)
            MeterId.ID -> calibrateId(clamped)
            else -> scaleFor(id).valueOf(clamped)
        }
    }

    fun reading(id: MeterId, raw: Int): MeterReading {
        val clamped = raw.coerceIn(0, 255)
        return MeterReading(id, clamped, valueOf(id, clamped), calibrated)
    }

    /** 归一化到 [0f, 1f]，用于进度条显示比例。 */
    fun normalizedOf(id: MeterId, raw: Int): Float {
        val clamped = raw.coerceIn(0, 255)
        val v = valueOf(id, clamped)
        return when (id) {
            MeterId.S_METER -> (clamped / 255f).coerceIn(0f, 1f)
            MeterId.POWER -> (v / 12.0f).coerceIn(0f, 1f)
            MeterId.SWR -> ((v - 1.0f) / 5.0f).coerceIn(0f, 1f)
            MeterId.ALC -> (v / 2.0f).coerceIn(0f, 1f)
            MeterId.COMP -> (v / 30.0f).coerceIn(0f, 1f)
            MeterId.VD -> (v / VD_MAX_VOLTS).coerceIn(0f, 1f)
            MeterId.ID -> (v / ID_MAX_AMPS).coerceIn(0f, 1f)
        }
    }

    /** 格式化 S 表读数（S0 / S1..S9 / S9+1..S9+60）。 */
    fun formatSMeter(raw: Int): String = when {
        raw <= 0 -> "S0"
        raw < 120 -> "S" + (raw * 9 / 119).coerceIn(1, 9)
        raw == 120 -> "S9"
        else -> "S9+" + ((raw - 120) * 60 / 121).coerceIn(1, 60)
    }

    /** 格式化标定后的物理量与单位。 */
    fun formatValue(id: MeterId, raw: Int): String {
        val clamped = raw.coerceIn(0, 255)
        val v = valueOf(id, clamped)
        return when (id) {
            MeterId.S_METER -> formatSMeter(clamped)
            MeterId.POWER -> String.format(Locale.US, "%.1fW", v)
            MeterId.SWR -> String.format(Locale.US, "%.1f", v)
            MeterId.ALC -> String.format(Locale.US, "%.1f", v)
            MeterId.COMP -> "${v.roundToInt()}dB"
            MeterId.VD -> String.format(Locale.US, "%.1fV", v)
            MeterId.ID -> String.format(Locale.US, "%.2fA", v)
        }
    }

    fun isSwrAlarm(raw: Int): Boolean = raw >= SWR_ALARM_RAW

    fun isAlcOverLimit(raw: Int): Boolean = raw > ALC_OVER_LIMIT_RAW
}
