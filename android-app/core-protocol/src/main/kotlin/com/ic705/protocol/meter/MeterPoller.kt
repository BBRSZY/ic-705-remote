package com.ic705.protocol.meter

import com.ic705.protocol.civ.CivCommands

/**
 * 按收发状态动态切换的轮询计划。
 *
 * 规格要求“不发无意义查询”：接收时只读 S 表（发射类表项在接收态没有意义），
 * 发射时轮转 Po/SWR/ALC/COMP/Vd/Id。每轮只取一个表项，靠高频 tick 轮转，
 * 避免一次性连环 7 条命令把 1200 bps 的 CI-V 链路和电台 UI 拖死。
 */
class MeterPoller(
    private val rxIntervalMs: Long = 250,
    private val txIntervalMs: Long = 150
) {
    private var index = 0
    private var lastPollMs = Long.MIN_VALUE

    /** 返回本次应当查询的 0x15 子命令；未到间隔返回 null。 */
    fun next(tx: Boolean, nowMs: Long): Int? {
        val interval = if (tx) txIntervalMs else rxIntervalMs
        if (lastPollMs != Long.MIN_VALUE && nowMs - lastPollMs < interval) return null

        val order = if (tx) TX_ORDER else RX_ORDER
        val sub = order[index % order.size]
        index++
        lastPollMs = nowMs
        return sub
    }

    fun reset() {
        index = 0
        lastPollMs = Long.MIN_VALUE
    }

    companion object {
        val RX_ORDER = intArrayOf(CivCommands.METER_S_METER)
        val TX_ORDER = intArrayOf(
            CivCommands.METER_POWER,
            CivCommands.METER_SWR,
            CivCommands.METER_ALC,
            CivCommands.METER_COMP,
            CivCommands.METER_VD,
            CivCommands.METER_ID
        )
    }
}
