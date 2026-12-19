package com.ic705.protocol.transport

import com.ic705.protocol.state.TxCommand

/**
 * 传输层领取 PTT 命令的唯一入口。
 *
 * 传输层拿到的 [TxCommand] 由 [com.ic705.protocol.state.TxController] 构造，
 * 其构造函数与 [TxCommand.id] 都是 `internal`：本模块（core-transport）既不能
 * 新建命令，也读不到 id，只能在收到电台 FB/NG 后把**同一个对象**交给
 * [PttResultListener.onPttResult]。这是编译期约束，不依赖开发自觉。
 */
fun interface PttCommandChannel {
    fun dispatch(command: TxCommand)
}

/**
 * PTT 结果回传入口，由 [com.ic705.protocol.state.TxController] 实现。
 *
 * [command] 必须是先前从 [PttCommandChannel.dispatch] 收到的那个对象；
 * 传别的对象进来会因 id 不在待确认表里而被忽略（不会污染发射状态）。
 */
fun interface PttResultListener {
    fun onPttResult(command: TxCommand, acked: Boolean, nowMs: Long)
}
