package com.ic705.protocol.civ

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * CI-V 请求/应答会话层。
 *
 * 为什么需要它：CI-V 是**一问一答的串行半双工**协议，没有事务号。多条请求同时在
 * 路上时，回来的应答无法归属（0x03 的应答只有“当前频率”，谁问都一样）。所以这里
 * 用一把互斥锁把请求串行化，一条一问，等应答或超时才放下一条。
 *
 * 它只依赖“发一帧”和“收一帧”两个能力，因此 Wi-Fi 与蓝牙可以共用同一份逻辑。
 */
class CivLink(
    private val sender: suspend (CivFrame) -> Boolean,
    private val incoming: SharedFlow<CivFrame>,
    private val defaultTimeoutMs: Long = 1_000
) {
    private val mutex = Mutex()

    /**
     * 发一条读请求并等待同命令、同子命令的应答。
     *
     * 超时返回 null（调用方必须把它当成“没读到”而不是“读到 0”）。
     * 应答匹配用命令号 + 子命令，而不是整帧相等：频率应答的 to/from 与请求相反，
     * data 更是必然不同。
     */
    suspend fun request(frame: CivFrame, timeoutMs: Long = defaultTimeoutMs): CivFrame? =
        mutex.withLock {
            sendAndAwait(timeoutMs, frame) {
                incoming.first { reply ->
                    reply.command == frame.command &&
                        reply.subCommand == frame.subCommand &&
                        reply.from != CivFrame.ADDRESS_CONTROLLER
                }
            }
        }

    /**
     * 发一条写请求并等待电台的 FB(0xFB)/NG(0xFA)。
     *
     * CI-V 的 FB/NG 不带原命令号，所以只能在持锁期间等“任意一帧 FB/NG”；这正是
     * 必须串行化的原因（并发写会把别人的 FB 认成自己的）。
     */
    suspend fun write(frame: CivFrame, timeoutMs: Long = defaultTimeoutMs): Boolean =
        mutex.withLock {
            sendAndAwait(timeoutMs, frame) {
                incoming.first { it.command == ACK || it.command == NAK }
            }?.command == ACK
        }

    /**
     * 先订阅 incoming 再发帧，然后等应答。
     *
     * 顺序不能反：SharedFlow 没有 replay，订阅前到达的帧会被直接丢掉，而电台在
     * 局域网里几百微秒就回包了。收尾必须 cancel 掉 waiter，否则 coroutineScope
     * 会一直等这个永不完成的子协程（超时路径会死锁）。
     */
    private suspend fun <T> sendAndAwait(
        timeoutMs: Long,
        frame: CivFrame,
        await: suspend () -> T
    ): T? = coroutineScope {
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { await() }
        try {
            if (!sender(frame)) null else withTimeoutOrNull(timeoutMs) { waiter.await() }
        } finally {
            waiter.cancel()
        }
    }

    companion object {
        /** FB：命令被接受。 */
        const val ACK = 0xFB

        /** FA：命令被拒绝。 */
        const val NAK = 0xFA
    }
}
