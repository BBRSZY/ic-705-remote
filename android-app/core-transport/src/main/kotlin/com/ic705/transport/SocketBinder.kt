package com.ic705.transport

import java.net.DatagramSocket

/**
 * 把 UDP socket 绑定到指定网络（Android 上就是 Wi-Fi）。
 *
 * 独立成接口的原因：绑定动作必须用 `ConnectivityManager`（core-transport 里的
 * Android 实现），但握手/心跳/重连逻辑是纯 Kotlin，可以在 JVM 单测里对着
 * `tools/mock_ic705` 真跑 UDP。测试用 [NoopSocketBinder]。
 */
fun interface SocketBinder {
    fun bind(socket: DatagramSocket)
}

/** 不绑定任何网络，只用于 JVM 测试与模拟器。 */
object NoopSocketBinder : SocketBinder {
    override fun bind(socket: DatagramSocket) = Unit
}
