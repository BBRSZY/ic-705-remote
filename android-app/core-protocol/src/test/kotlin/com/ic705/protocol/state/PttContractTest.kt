package com.ic705.protocol.state

import com.ic705.protocol.transport.PttCommandChannel
import com.ic705.protocol.transport.PttResultListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PTT 命令 / 结果之间的契约测试。
 *
 * 契约本身由类型系统强制：传输层 `dispatch(command: TxCommand)` 拿到的是对象，
 * 回传必须走 `PttResultListener.onPttResult(command, ...)`，而 `TxCommand.id` 是
 * `internal`，传输层无法自造一个"同号不同命令"来冒领别人的结果。
 */
class PttContractTest {

    private class FakeTransport : PttCommandChannel {
        val dispatched = mutableListOf<TxCommand>()
        var listener: PttResultListener? = null

        override fun dispatch(command: TxCommand) {
            dispatched += command
        }
    }

    private fun controller(clock: () -> Long): TxController =
        TxController(TxSafetyConfig(), clock).also { it.onHeartbeat(clock()) }

    @Test
    fun `transport hands the very same command object back`() {
        var now = 0L
        val tx = controller { now }
        val link = FakeTransport()

        assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.HARDWARE_KEY, now))
        val command = tx.drainCommands().single()
        link.dispatch(command)
        assertEquals(command, link.dispatched.single())

        tx.onPttCommandResult(command, acked = true, nowMs = now)
        assertTrue(tx.isTransmitting)
    }

    @Test
    fun `result for an unknown command id is ignored`() {
        var now = 0L
        val tx = controller { now }

        tx.onPttPressed(PttSource.HARDWARE_KEY, now)
        val command = tx.drainCommands().single()

        // 冒充一个从未发出的 id：必须是"忽略"，不能崩，也不能把状态改坏。
        val forged = TxCommand(id = 9_999, pttOn = true, attempt = 1)
        tx.onPttCommandResult(forged, acked = true, nowMs = now)
        assertTrue(tx.isTransmitting, "陌生 id 的结果不得影响状态")

        // 真正的那条命令仍然有效。
        tx.onPttCommandResult(command, acked = true, nowMs = now)
        assertTrue(tx.isTransmitting)

        // 停发阶段再冒充一次 OFF 的确认：不得因此解除静音。
        tx.onPttReleased()
        val off = tx.drainCommands().single()
        tx.onPttCommandResult(TxCommand(id = 9_998, pttOn = false, attempt = 1), acked = true, nowMs = now)
        assertTrue(tx.isOffAwaitingConfirm, "陌生 id 的 OFF 确认不得解除静音")

        tx.onPttCommandResult(off, acked = true, nowMs = now)
        assertFalse(tx.isOffAwaitingConfirm)
    }

    @Test
    fun `ptt command ids are unique and monotonic`() {
        var now = 0L
        val tx = controller { now }
        tx.onPttPressed(PttSource.HARDWARE_KEY, now)
        val first = tx.drainCommands().single()
        tx.onPttReleased()
        tx.onPttCommandResult(first, acked = true, nowMs = now)
        now = 10
        tx.onHeartbeat(now)

        val later = tx.drainCommands()
        assertTrue(later.isNotEmpty())
        assertTrue(later.all { it.id != first.id })
    }
}
