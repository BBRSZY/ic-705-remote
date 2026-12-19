package com.ic705.protocol.state

import com.ic705.protocol.transport.PttResultListener
import java.util.ArrayDeque

/** 发射安全参数。默认值是可解释的工程选择，不是抄来的魔法数。 */
data class TxSafetyConfig(
    /** 单次发射最长时长（TOT）。法规与散热都要求有限值；默认 3 分钟。 */
    val totMs: Long = 180_000,
    /** 心跳超时：连续这么久没有成功 PING 往返就判定链路失效并停发。 */
    val heartbeatTimeoutMs: Long = 3_000,
    /** PTT 命令未收到 FB 时的重发次数（含首次共 1 + retries 次）。 */
    val pttRetries: Int = 3,
    /** 重发间隔。 */
    val retryIntervalMs: Long = 200,
    /**
     * 停发确认的最终退出条件：链路已断、OFF 重发也用尽后，还要等这么久才允许
     * 解除本地静音（此时电台状态未知，必须靠 [TxController.offUnconfirmedAlarm]
     * 让界面显式告警，而不是悄悄恢复正常）。
     */
    val offConfirmTimeoutMs: Long = 3_000
) {
    init {
        require(totMs > 0) { "totMs must be positive" }
        require(heartbeatTimeoutMs > 0) { "heartbeatTimeoutMs must be positive" }
        require(pttRetries >= 0) { "pttRetries must be >= 0" }
        require(retryIntervalMs >= 0) { "retryIntervalMs must be >= 0" }
        require(offConfirmTimeoutMs >= 0) { "offConfirmTimeoutMs must be >= 0" }
    }
}

enum class TxAbortReason { TOT, LINK_LOST, PHONE_CALL, USER }

enum class PttSource { PTT_BUTTON, HARDWARE_KEY, BROADCAST, SCREEN }

sealed interface TxState {
    data object Idle : TxState

    data class Transmitting(val startedAtMs: Long, val source: PttSource) : TxState

    /**
     * 已中止，等待用户松开再允许下一次发射。
     * 这个“必须松手才能重按”的锁是发射安全的核心：TOT 触发后若允许自动
     * 重新起发，等于没有 TOT。
     */
    data class Aborted(val reason: TxAbortReason, val awaitingRelease: Boolean) : TxState
}

/**
 * 待发往传输层的 PTT 命令。
 *
 * [id] 由本机单调递增分配，传输层回报结果时必须带回它——只靠 pttOn 布尔值
 * 无法区分“上一条 ON 的结果”和“这一条 OFF 的结果”，连续按下/松开时会把
 * 状态机带偏（这是返工前的真实缺陷）。
 *
 * 这里是**编译期硬约束**，不是注释提醒：
 *  - 构造函数是 `internal`，`core-transport` 无法凭空 new 一条命令（因此也无法
 *    伪造 id）；
 *  - [id] 是 `internal`，传输层根本读不到数字 id，只能把拿到的整个对象原样交回
 *    [PttResultListener.onPttResult]。
 *  - 本类是普通类而非 data class：data class 自动生成的 public `copy()` 会把
 *    internal 构造参数暴露出去，等于把上面的约束全废掉。
 *
 * [attempt] 从 1 开始，用于诊断“第几次才成功”。
 */
class TxCommand internal constructor(
    internal val id: Int,
    val pttOn: Boolean,
    val attempt: Int
) {
    override fun equals(other: Any?): Boolean = this === other || (other is TxCommand && other.id == id)

    override fun hashCode(): Int = id

    override fun toString(): String = "TxCommand(id=$id, pttOn=$pttOn, attempt=$attempt)"
}

enum class PttRequestResult { STARTED, ALREADY_TRANSMITTING, REFUSED_NO_LINK, REFUSED_ABORTED, REFUSED_PHONE_CALL }

/**
 * 全 App 唯一的发射状态机。所有发射入口（PTT 键、实体键、广播、界面）都必须
 * 调用 [onPttPressed] / [onPttReleased]，禁止旁路直接发 CI-V 0x1C。
 *
 * 三道保护（规格要求，全部有单测）：
 *  1. TOT：超过 [TxSafetyConfig.totMs] 自动停发；
 *  2. 心跳超时/链路断开：自动停发；
 *  3. 来电：自动停发。
 *
 * 半双工防啸叫：本地喇叭静音从发射开始，一直保持到**电台回 FB 确认停发**为止；
 * 只有两种明确的退出条件可以提前解除——链路已断且 OFF 重发用尽后再等
 * [TxSafetyConfig.offConfirmTimeoutMs]，或用户在告警里显式确认。任何“未确认停发
 * 就先开喇叭”的做法都可能把电台的发射声灌进自己的麦克风，形成正反馈啸叫。
 */
class TxController(
    private val config: TxSafetyConfig,
    private val clock: () -> Long
) : PttResultListener {

    var state: TxState = TxState.Idle
        private set

    /** 最近一次成功心跳的时间；[onHeartbeat] 更新。 */
    var lastHeartbeatMs: Long = Long.MIN_VALUE
        private set

    private var hasHeartbeat: Boolean = false

    /** 链路是否可用。初次连接成功前必须为 false，否则第一次按 PTT 就会对着空气发射。 */
    var linkUp: Boolean = false
        private set

    var phoneCallActive: Boolean = false
        private set

    var lastAbortReason: TxAbortReason? = null
        private set

    /** 停发命令始终未获确认的累计次数，供 UI 显示“链路异常”告警。 */
    var unconfirmedOffCount: Int = 0
        private set

    /**
     * 电台停发状态未知的告警。为 true 时界面必须醒目提示“可能仍在发射”，
     * 只能由迟到的 OFF 确认或 [acknowledgeOffAlarm] 清除。
     */
    var offUnconfirmedAlarm: Boolean = false
        private set

    private val outbox = ArrayDeque<TxCommand>()

    /** 已发出、等结果的命令。用 LinkedHashMap 保序，便于诊断“谁没回来”。 */
    private val inFlight = LinkedHashMap<Int, TxCommand>()

    private var nextCommandId = 1

    /** 已发出 OFF 但还没收到 FB：这段时间喇叭必须保持静音。 */
    private var offAwaitingConfirm = false

    /** 本轮 OFF 第一次发出的时刻，用于“链路已断”时的超时退出判定。 */
    private var offFirstSentAtMs = 0L

    private var retryAtMs = 0L
    private var retryAttempt = 0

    val isTransmitting: Boolean get() = state is TxState.Transmitting

    /** 是否仍在等电台确认停发（静音保持中）。 */
    val isOffAwaitingConfirm: Boolean get() = offAwaitingConfirm

    /** 半双工防啸叫：发射期间，以及停发未确认期间，本地喇叭都必须静音。 */
    val shouldMuteSpeaker: Boolean get() = isTransmitting || offAwaitingConfirm

    fun onHeartbeat(nowMs: Long = clock()) {
        lastHeartbeatMs = nowMs
        hasHeartbeat = true
        linkUp = true
    }

    fun onLinkLost() {
        linkUp = false
        if (isTransmitting) abort(TxAbortReason.LINK_LOST)
    }

    fun onPhoneCallStarted() {
        phoneCallActive = true
        if (isTransmitting) abort(TxAbortReason.PHONE_CALL)
    }

    fun onPhoneCallEnded() {
        phoneCallActive = false
    }

    fun onPttPressed(source: PttSource, nowMs: Long = clock()): PttRequestResult {
        when (state) {
            is TxState.Transmitting -> return PttRequestResult.ALREADY_TRANSMITTING
            is TxState.Aborted -> return PttRequestResult.REFUSED_ABORTED
            TxState.Idle -> Unit
        }
        if (!linkUp) return PttRequestResult.REFUSED_NO_LINK
        if (phoneCallActive) return PttRequestResult.REFUSED_PHONE_CALL
        if (isHeartbeatTimedOut(nowMs)) {
            linkUp = false
            return PttRequestResult.REFUSED_NO_LINK
        }
        state = TxState.Transmitting(nowMs, source)
        enqueue(TxCommand(nextId(), pttOn = true, attempt = 1))
        return PttRequestResult.STARTED
    }

    fun onPttReleased() {
        when (state) {
            is TxState.Transmitting -> {
                state = TxState.Idle
                requestOff()
            }
            is TxState.Aborted -> {
                // 解除“必须松手”的锁，但**不许**动重试链、计数器和告警：
                // 电台可能还在发射，OFF 没被确认之前一切都得继续。
                state = TxState.Idle
            }
            TxState.Idle -> Unit
        }
    }

    /** 用户主动中止（例如界面上的“停止发射”）。 */
    fun abortByUser() {
        if (isTransmitting) abort(TxAbortReason.USER)
    }

    fun tick(nowMs: Long = clock()) {
        if (isTransmitting) {
            val startedAt = (state as TxState.Transmitting).startedAtMs
            if (nowMs - startedAt >= config.totMs) {
                abort(TxAbortReason.TOT)
            } else if (!linkUp || isHeartbeatTimedOut(nowMs)) {
                linkUp = false
                abort(TxAbortReason.LINK_LOST)
            }
        }

        // OFF 重发：同一时间只允许一条 OFF 在路上，避免把电台刷爆。
        if (retryAtMs != 0L && nowMs >= retryAtMs && !hasOutstandingOff()) {
            retryAtMs = 0
            enqueue(TxCommand(nextId(), pttOn = false, attempt = retryAttempt))
        }

        // 明确的退出条件：重发已经用尽（说明链路/电台异常），从第一条 OFF 起
        // 又等够了 offConfirmTimeoutMs。此时电台状态无法确认，允许解除静音以免
        // 用户彻底听不到声音，但必须保留 offUnconfirmedAlarm 让界面醒警报。
        if (offAwaitingConfirm && offUnconfirmedAlarm && retryAtMs == 0L &&
            nowMs - offFirstSentAtMs >= config.offConfirmTimeoutMs
        ) {
            offAwaitingConfirm = false
        }
    }

    /** 显式检查是否收到过心跳，避免初始 `Long.MIN_VALUE` 与正时间戳相减发生有符号溢出。 */
    private fun isHeartbeatTimedOut(nowMs: Long): Boolean =
        !hasHeartbeat || (nowMs - lastHeartbeatMs) > config.heartbeatTimeoutMs

    /** 传输层取走待发送的 PTT 命令；取走的命令进入待确认表，等 [onPttCommandResult]。 */
    fun drainCommands(): List<TxCommand> {
        if (outbox.isEmpty()) return emptyList()
        val list = ArrayList<TxCommand>(outbox.size)
        while (outbox.isNotEmpty()) {
            val cmd = outbox.removeFirst()
            list.add(cmd)
            inFlight[cmd.id] = cmd
        }
        // 传输层长时间不回报时不能让表无限长；丢弃最旧的（其影响由重试链兜住）。
        while (inFlight.size > MAX_IN_FLIGHT) {
            val oldest = inFlight.keys.first()
            inFlight.remove(oldest)
        }
        return list
    }

    /**
     * 传输层回报某条 PTT 命令是否收到电台 FB。
     *
     * 参数类型是 [TxCommand] 本身而不是一个 Int id：传输层拿到的是同一个对象，
     * 除了原样传回来没有第二条路（构造与 id 读取都是 internal）。结果按对象身份
     * 精确匹配，因此“ON 还没回来就松开”这类顺序不会互相覆盖；不在待确认表里
     * （已超时丢弃/重复回报）则忽略。
     */
    fun onPttCommandResult(command: TxCommand, acked: Boolean, nowMs: Long = clock()) {
        val cmd = inFlight.remove(command.id) ?: return

        if (acked) {
            if (!cmd.pttOn) {
                offAwaitingConfirm = false
                offUnconfirmedAlarm = false
                offFirstSentAtMs = 0L
                retryAtMs = 0
                retryAttempt = 0
            }
            return
        }

        if (cmd.pttOn) {
            // 发射命令没被确认 = 用户以为在发射其实没有，必须立刻回落到收。
            linkUp = false
            if (isTransmitting) {
                abort(TxAbortReason.LINK_LOST)
            } else {
                // 已经松开（或状态已被别的路径改成 Idle）：电台可能收到了 ON，
                // 必须补一条 OFF，且在确认前保持静音。
                requestOff()
            }
            return
        }

        // 停发命令没被确认：电台可能还在发射，最危险，必须继续重试。
        if (cmd.attempt <= config.pttRetries) {
            retryAttempt = cmd.attempt + 1
            retryAtMs = nowMs + config.retryIntervalMs
        } else {
            // 重试用尽：计数 + 告警。静音要等 tick() 的断连超时条件才解除，
            // 绝不在这里偷偷放开。
            unconfirmedOffCount++
            offUnconfirmedAlarm = true
            retryAtMs = 0
        }
    }

    /**
     * 用户在界面上显式确认“我知道电台可能还在发射”。这是唯一允许在未收到 FB
     * 的情况下解除静音并清除告警的人工操作。
     */
    fun acknowledgeOffAlarm() {
        if (!offUnconfirmedAlarm) return
        offUnconfirmedAlarm = false
        offAwaitingConfirm = false
        offFirstSentAtMs = 0L
        retryAtMs = 0
        retryAttempt = 0
    }

    /** [PttResultListener] 的实现：传输层只认这个入口，避免绕过 id 匹配逻辑。 */
    override fun onPttResult(command: TxCommand, acked: Boolean, nowMs: Long) {
        onPttCommandResult(command, acked, nowMs)
    }

    private fun abort(reason: TxAbortReason) {
        val previous = state
        state = TxState.Aborted(reason, awaitingRelease = true)
        lastAbortReason = reason
        if (previous is TxState.Transmitting) requestOff()
    }

    private fun requestOff() {
        if (hasOutstandingOff()) {
            // 已有一条 OFF 在路上，等它的结果即可（结果会驱动重试或清静音）。
            offAwaitingConfirm = true
            return
        }
        offAwaitingConfirm = true
        if (offFirstSentAtMs == 0L) offFirstSentAtMs = clock()
        enqueue(TxCommand(nextId(), pttOn = false, attempt = 1))
    }

    private fun hasOutstandingOff(): Boolean =
        inFlight.values.any { !it.pttOn } || outbox.any { !it.pttOn }

    private fun nextId(): Int = nextCommandId++

    private fun enqueue(cmd: TxCommand) {
        outbox.addLast(cmd)
    }

    private companion object {
        const val MAX_IN_FLIGHT = 32
    }
}
