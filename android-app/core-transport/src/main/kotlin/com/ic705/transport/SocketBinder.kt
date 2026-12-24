package com.ic705.transport

import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 把 UDP socket 绑定到指定网络（Android 上按 Wi-Fi 直连子网与 VPN 策略路由）。
 *
 * 独立成接口的原因：绑定动作必须用 `ConnectivityManager`（core-transport 里的
 * Android 实现），但握手/心跳/重连逻辑是纯 Kotlin，可以在 JVM 单测里对着
 * `tools/mock_ic705` 真跑 UDP。测试用 [NoopSocketBinder]。
 */
fun interface SocketBinder {
    fun bind(socket: DatagramSocket)

    /**
     * 带目标地址的绑定入口。实现方若需根据目标 IP 判定直连子网或 VPN 放行，
     * 覆写此方法；未覆写的既有实现（含 `SocketBinder { }`）自动委托给 [bind]。
     */
    fun bind(socket: DatagramSocket, targetAddress: InetAddress?) = bind(socket)
}

/** 不绑定任何网络，只用于 JVM 测试与模拟器。 */
object NoopSocketBinder : SocketBinder {
    override fun bind(socket: DatagramSocket) = Unit
    override fun bind(socket: DatagramSocket, targetAddress: InetAddress?) = Unit
}
