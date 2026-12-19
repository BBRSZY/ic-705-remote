package com.ic705.protocol.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TxControllerTest {

    private var now = 0L

    private fun controller(config: TxSafetyConfig = TxSafetyConfig()) =
        TxController(config) { now }

    /** 按下并取走 ON 命令。 */
    private fun pressAndSend(tx: TxController, atMs: Long): TxCommand {
        tx.onHeartbeat(atMs)
        assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.PTT_BUTTON, atMs))
        val cmds = tx.drainCommands()
        assertEquals(1, cmds.size)
        assertTrue(cmds[0].pttOn)
        assertEquals(1, cmds[0].attempt)
        return cmds[0]
    }

    private fun releaseAndSend(tx: TxController): TxCommand {
        tx.onPttReleased()
        val cmds = tx.drainCommands()
        assertEquals(1, cmds.size)
        assertFalse(cmds[0].pttOn)
        return cmds[0]
    }

    @Test
    fun `cannot transmit before link is up`() {
        val tx = controller()
        assertEquals(PttRequestResult.REFUSED_NO_LINK, tx.onPttPressed(PttSource.PTT_BUTTON))
        assertFalse(tx.isTransmitting)
    }

    @Test
    fun `initial lastHeartbeatMs does not overflow on tick or press with epoch millis`() {
        val tx = controller()
        val epochNow = 1_795_000_000_000L
        tx.tick(epochNow)
        assertEquals(PttRequestResult.REFUSED_NO_LINK, tx.onPttPressed(PttSource.PTT_BUTTON, epochNow))
        assertFalse(tx.isTransmitting)
    }

    @Test
    fun `press starts transmit and mutes speaker`() {
        val tx = controller()
        tx.onHeartbeat(0)
        assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.PTT_BUTTON, 0))
        assertTrue(tx.isTransmitting)
        assertTrue(tx.shouldMuteSpeaker)
        val cmds = tx.drainCommands()
        assertEquals(1, cmds.size)
        assertEquals(1, cmds[0].id)
        assertTrue(cmds[0].pttOn)
        assertEquals(1, cmds[0].attempt)
    }

    /**
     * 返工主修复 1：松开 PTT 后电台可能还在发射，喇叭必须保持静音，
     * 直到电台回 FB 确认停发。上一版在这里直接 assertFalse(shouldMuteSpeaker)，
     * 那正是会被复验打回的缺陷。
     */
    @Test
    fun `release keeps speaker muted until off is confirmed`() {
        val tx = controller()
        val onId = pressAndSend(tx, 0)
        val off = releaseAndSend(tx)

        assertFalse(tx.isTransmitting)
        assertTrue(tx.isOffAwaitingConfirm)
        assertTrue(tx.shouldMuteSpeaker, "停发未确认时绝不能解除静音")

        tx.onPttCommandResult(onId, acked = true, nowMs = 20)
        assertTrue(tx.shouldMuteSpeaker, "收到 ON 的确认不代表已停发")

        tx.onPttCommandResult(off, acked = true, nowMs = 30)
        assertFalse(tx.isOffAwaitingConfirm)
        assertFalse(tx.shouldMuteSpeaker)
    }

    @Test
    fun `abort during transmit keeps speaker muted until off confirmed`() {
        val tx = controller(TxSafetyConfig(totMs = 1000))
        pressAndSend(tx, 0)
        tx.tick(1000)
        val off = tx.drainCommands().single()

        assertIs<TxState.Aborted>(tx.state)
        assertTrue(tx.shouldMuteSpeaker, "abort 之后电台可能仍在发射")

        tx.onPttCommandResult(off, acked = true, nowMs = 1010)
        assertFalse(tx.shouldMuteSpeaker)
    }

    @Test
    fun `second press while transmitting is ignored`() {
        val tx = controller()
        pressAndSend(tx, 0)
        assertEquals(
            PttRequestResult.ALREADY_TRANSMITTING,
            tx.onPttPressed(PttSource.HARDWARE_KEY, 10)
        )
        assertEquals(0, tx.drainCommands().size)
    }

    @Test
    fun `tot aborts transmit and sends off`() {
        val tx = controller(TxSafetyConfig(totMs = 1000))
        pressAndSend(tx, 0)
        tx.onHeartbeat(900)
        tx.tick(999)
        assertTrue(tx.isTransmitting)
        tx.tick(1000)
        assertFalse(tx.isTransmitting)
        assertIs<TxState.Aborted>(tx.state)
        assertEquals(TxAbortReason.TOT, tx.lastAbortReason)
        val off = tx.drainCommands().single()
        assertFalse(off.pttOn)
        assertEquals(1, off.attempt)
    }

    @Test
    fun `after abort must release before transmitting again`() {
        val tx = controller(TxSafetyConfig(totMs = 1000))
        pressAndSend(tx, 0)
        tx.tick(1000)
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(off, acked = true, nowMs = 1010)

        tx.onHeartbeat(1000)
        assertEquals(
            PttRequestResult.REFUSED_ABORTED,
            tx.onPttPressed(PttSource.PTT_BUTTON, 1100)
        )
        tx.onPttReleased()
        assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.PTT_BUTTON, 1300))
    }

    @Test
    fun `heartbeat timeout aborts transmit`() {
        val tx = controller(TxSafetyConfig(heartbeatTimeoutMs = 3000))
        pressAndSend(tx, 0)
        tx.tick(3001)
        assertFalse(tx.isTransmitting)
        assertEquals(TxAbortReason.LINK_LOST, tx.lastAbortReason)
        assertEquals(1, tx.drainCommands().count { !it.pttOn })
    }

    @Test
    fun `link lost aborts immediately`() {
        val tx = controller()
        pressAndSend(tx, 0)
        tx.onLinkLost()
        assertFalse(tx.isTransmitting)
        assertFalse(tx.linkUp)
        assertEquals(TxAbortReason.LINK_LOST, tx.lastAbortReason)
        assertTrue(tx.shouldMuteSpeaker, "链路断了也不能立刻开喇叭")
    }

    @Test
    fun `phone call aborts transmit and blocks new one`() {
        val tx = controller()
        pressAndSend(tx, 0)
        tx.onPhoneCallStarted()
        assertFalse(tx.isTransmitting)
        assertEquals(TxAbortReason.PHONE_CALL, tx.lastAbortReason)
        tx.onPttReleased()
        assertEquals(
            PttRequestResult.REFUSED_PHONE_CALL,
            tx.onPttPressed(PttSource.PTT_BUTTON, 200)
        )
        tx.onPhoneCallEnded()
        assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.PTT_BUTTON, 300))
    }

    @Test
    fun `stale heartbeat refuses transmit`() {
        val tx = controller(TxSafetyConfig(heartbeatTimeoutMs = 3000))
        tx.onHeartbeat(0)
        now = 4000
        assertEquals(PttRequestResult.REFUSED_NO_LINK, tx.onPttPressed(PttSource.PTT_BUTTON, 4000))
        assertFalse(tx.linkUp)
    }

    @Test
    fun `unacked off is retried then reported`() {
        val tx = controller(TxSafetyConfig(totMs = 1000, pttRetries = 2, retryIntervalMs = 100))
        pressAndSend(tx, 0)
        tx.tick(1000)
        val first = tx.drainCommands().single()
        assertFalse(first.pttOn)
        assertEquals(1, first.attempt)

        tx.onPttCommandResult(first, acked = false, nowMs = 1000)
        tx.tick(1099)
        assertEquals(0, tx.drainCommands().size)
        tx.tick(1100)
        val second = tx.drainCommands().single()
        assertEquals(2, second.attempt)

        tx.onPttCommandResult(second, acked = false, nowMs = 1200)
        tx.tick(1300)
        val third = tx.drainCommands().single()
        assertEquals(3, third.attempt)

        tx.onPttCommandResult(third, acked = false, nowMs = 1400)
        tx.tick(1500)
        assertEquals(0, tx.drainCommands().size)
        assertEquals(1, tx.unconfirmedOffCount)
        assertTrue(tx.offUnconfirmedAlarm, "重试用尽必须留下告警，不能静默")
        assertTrue(tx.shouldMuteSpeaker, "链路还在时不许解除静音")
    }

    /**
     * 返工主修复 2：Aborted 状态下松手只是解锁，不许吞掉重试链与告警计数。
     */
    @Test
    fun `release while aborted keeps retry chain and warning`() {
        val tx = controller(TxSafetyConfig(totMs = 1000, pttRetries = 0, retryIntervalMs = 100))
        pressAndSend(tx, 0)
        tx.tick(1000)
        val off = tx.drainCommands().single()

        tx.onPttReleased()
        assertIs<TxState.Idle>(tx.state)

        tx.onPttCommandResult(off, acked = false, nowMs = 1000)
        assertEquals(1, tx.unconfirmedOffCount, "松手不得清掉未确认计数")
        assertTrue(tx.offUnconfirmedAlarm)
        assertTrue(tx.shouldMuteSpeaker)
    }

    @Test
    fun `acked off stops retrying and restores speaker`() {
        val tx = controller(TxSafetyConfig(totMs = 1000, retryIntervalMs = 100))
        pressAndSend(tx, 0)
        tx.tick(1000)
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(off, acked = true, nowMs = 1000)
        tx.tick(5000)
        assertEquals(0, tx.drainCommands().size)
        assertEquals(0, tx.unconfirmedOffCount)
        assertFalse(tx.shouldMuteSpeaker)
    }

    @Test
    fun `failed ptt on falls back to receive and stays muted`() {
        val tx = controller()
        val onId = pressAndSend(tx, 0)
        tx.onPttCommandResult(onId, acked = false, nowMs = 50)
        assertFalse(tx.isTransmitting)
        assertEquals(TxAbortReason.LINK_LOST, tx.lastAbortReason)
        // 发射命令未确认时立刻补一条停发，不等重发间隔。
        val off = tx.drainCommands().single()
        assertFalse(off.pttOn)
        assertEquals(1, off.attempt)
        assertTrue(tx.shouldMuteSpeaker)
    }

    /**
     * 返工主修复 3：ON/OFF 的结果必须按 id 各自归位。
     * 上一版单槽 pending 会把“ON 的确认”当成“与当前 pending 不一致”直接丢弃。
     */
    @Test
    fun `on and off results are tracked by command id`() {
        val tx = controller()
        val onId = pressAndSend(tx, 0)
        val off = releaseAndSend(tx)

        // 先回来的却是 OFF 的确认（乱序）：ON 的结果还没到，状态也不能乱。
        tx.onPttCommandResult(off, acked = true, nowMs = 20)
        assertFalse(tx.isTransmitting)
        assertFalse(tx.shouldMuteSpeaker)

        // 迟到的 ON 确认照样要被单独消化，且不得改变“已停发”的事实。
        tx.onPttCommandResult(onId, acked = true, nowMs = 30)
        assertFalse(tx.isTransmitting)
        assertFalse(tx.shouldMuteSpeaker)
        assertEquals(0, tx.unconfirmedOffCount)
    }

    @Test
    fun `failed off while idle still keeps mute until confirmed`() {
        val tx = controller()
        val onId = pressAndSend(tx, 0)
        tx.onPttReleased()
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(off, acked = false, nowMs = 10)
        tx.onPttCommandResult(onId, acked = true, nowMs = 20)
        assertTrue(tx.shouldMuteSpeaker)
    }

    @Test
    fun `unknown command result is ignored`() {
        val tx = controller()
        pressAndSend(tx, 0)
        tx.onPttCommandResult(TxCommand(999, true, 1), acked = false, nowMs = 10)
        assertTrue(tx.isTransmitting)
        // 重复回报同一个 id 也只算一次。
        tx.onPttCommandResult(TxCommand(1, true, 1), acked = true, nowMs = 20)
        tx.onPttCommandResult(TxCommand(1, true, 1), acked = false, nowMs = 30)
        assertTrue(tx.isTransmitting)
    }

    @Test
    fun `link down plus retries exhausted exits mute by timeout with alarm`() {
        val tx = controller(
            TxSafetyConfig(totMs = 1000, pttRetries = 0, retryIntervalMs = 100, offConfirmTimeoutMs = 1000)
        )
        pressAndSend(tx, 0)
        now = 1000
        tx.tick(1000)
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(off, acked = false, nowMs = 1000)
        assertEquals(1, tx.unconfirmedOffCount)
        assertTrue(tx.offUnconfirmedAlarm)
        assertTrue(tx.shouldMuteSpeaker, "链路还在时不许解除静音")

        tx.onLinkLost()
        assertTrue(tx.shouldMuteSpeaker, "刚断链时仍须静音等待退出条件")
        tx.tick(1999)
        assertTrue(tx.shouldMuteSpeaker)
        tx.tick(2000)
        assertFalse(tx.shouldMuteSpeaker, "断链 + 超时是唯一允许自动解除静音的出口")
        assertTrue(tx.offUnconfirmedAlarm, "解除静音的同时必须保留告警")

        tx.acknowledgeOffAlarm()
        assertFalse(tx.offUnconfirmedAlarm)
    }

    @Test
    fun `link up but unconfirmed off exits mute by timeout with alarm`() {
        val tx = controller(
            TxSafetyConfig(totMs = 1000, pttRetries = 0, retryIntervalMs = 100, offConfirmTimeoutMs = 1000)
        )
        pressAndSend(tx, 0)
        now = 1000
        tx.tick(1000)
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(off, acked = false, nowMs = 1000)
        assertTrue(tx.offUnconfirmedAlarm)

        // 链路还在，但电台始终不确认停发：等满超时才放静音，避免用户永远听不到声音。
        tx.tick(1999)
        assertTrue(tx.shouldMuteSpeaker)
        tx.tick(2000)
        assertFalse(tx.shouldMuteSpeaker)
        assertTrue(tx.offUnconfirmedAlarm, "解除静音必须留告警")
    }

    @Test
    fun `duplicate off is deduplicated`() {
        val tx = controller()
        pressAndSend(tx, 0)
        tx.onPttReleased()
        tx.onPttReleased()
        assertEquals(1, tx.drainCommands().count { !it.pttOn })
    }

    @Test
    fun `user abort stops transmit`() {
        val tx = controller()
        pressAndSend(tx, 0)
        tx.abortByUser()
        assertFalse(tx.isTransmitting)
        assertEquals(TxAbortReason.USER, tx.lastAbortReason)
        val off = tx.drainCommands().single()
        assertFalse(off.pttOn)
        assertTrue(tx.shouldMuteSpeaker)
    }
}
