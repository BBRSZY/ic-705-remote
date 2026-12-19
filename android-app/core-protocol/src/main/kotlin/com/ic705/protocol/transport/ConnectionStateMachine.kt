package com.ic705.protocol.transport

/**
 * 连接状态机（纯逻辑，不碰网络、不碰 Android）。
 *
 * 存在的理由：Wi-Fi 与蓝牙两条链路的连接过程不同，但“什么时候算可用、什么时候
 * 该重连、什么时候必须放弃”必须是同一套判断，否则 UI、发射守护、日志会各说各话。
 *
 * 状态迁移全部显式校验：非法迁移直接抛 [IllegalStateException]，让编码错误在
 * 单测里立刻炸出来，而不是靠日志猜测当前处于什么状态。
 */
class ConnectionStateMachine(initial: LinkState = LinkState.DISCONNECTED) {

    var state: LinkState = initial
        private set

    /** 连续失败次数，成功进入 READY 时清零。 */
    var consecutiveFailures: Int = 0
        private set

    /** 最近一次失败原因，仅用于日志/界面提示。 */
    var lastFailure: String? = null
        private set

    fun onConnectRequested() = transition(LinkState.DISCOVERING)

    /** 传输层已找到对端（收到 I_AM_HERE / 蓝牙 socket 已连上）。 */
    fun onPeerFound() = transition(LinkState.AUTHENTICATING)

    /** 应用层握手全部完成，可以收发 CI-V。 */
    fun onReady() {
        transition(LinkState.READY)
        consecutiveFailures = 0
    }

    /** 已建立的链路掉线。 */
    fun onLinkLost() = transition(LinkState.RECONNECTING)

    /**
     * 一次连接尝试失败。
     *
     * [fatal] 表示不值得重试（密码错误、被电台拒绝、蓝牙适配器关闭等）。
     * 非致命失败进入 [LinkState.RECONNECTING]，由调用方按 [nextRetryDelayMs] 重试。
     */
    fun onAttemptFailed(reason: String, fatal: Boolean = false) {
        lastFailure = reason
        consecutiveFailures++
        transition(if (fatal) LinkState.FAILED else LinkState.RECONNECTING)
    }

    /** 退避结束，开始下一轮尝试。 */
    fun onRetry() {
        require(state == LinkState.RECONNECTING || state == LinkState.FAILED) {
            "onRetry() 只能在 RECONNECTING/FAILED 下调用，当前 $state"
        }
        transition(LinkState.DISCOVERING)
    }

    /** 用户主动断开。任何状态都允许。 */
    fun onDisconnected() {
        state = LinkState.DISCONNECTED
        consecutiveFailures = 0
    }

    /**
     * 下一次重试的等待时间：1s、2s、4s、8s、16s，上限 10s。
     * 指数退避是为了不在电台刚开机的几秒里把 UDP 包刷爆。
     */
    fun nextRetryDelayMs(): Long {
        val exponent = (consecutiveFailures - 1).coerceIn(0, 5)
        return (1_000L shl exponent).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    val isReady: Boolean get() = state == LinkState.READY

    private fun transition(target: LinkState) {
        val allowed = when (state) {
            LinkState.DISCONNECTED -> target == LinkState.DISCOVERING
            LinkState.DISCOVERING ->
                target == LinkState.AUTHENTICATING || target == LinkState.RECONNECTING ||
                    target == LinkState.FAILED || target == LinkState.DISCONNECTED
            LinkState.AUTHENTICATING ->
                target == LinkState.READY || target == LinkState.RECONNECTING ||
                    target == LinkState.FAILED || target == LinkState.DISCONNECTED
            LinkState.READY ->
                target == LinkState.RECONNECTING || target == LinkState.DISCONNECTED
            LinkState.RECONNECTING ->
                target == LinkState.DISCOVERING || target == LinkState.RECONNECTING ||
                    target == LinkState.FAILED || target == LinkState.DISCONNECTED
            LinkState.FAILED ->
                target == LinkState.DISCOVERING || target == LinkState.DISCONNECTED
        }
        check(allowed) { "非法状态迁移：$state -> $target" }
        state = target
    }

    private companion object {
        const val MAX_RETRY_DELAY_MS = 10_000L
    }
}
