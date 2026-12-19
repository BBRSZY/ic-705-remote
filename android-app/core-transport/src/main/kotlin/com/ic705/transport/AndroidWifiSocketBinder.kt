package com.ic705.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramSocket

/**
 * 把 UDP socket 钉在 Wi-Fi 网卡上。
 *
 * 为什么必须做：执法记录仪插着 4G 卡、连的又是电台热点（无外网），Android 默认
 * 会把“看起来能上网”的蜂窝网络当默认网络，UDP 包就发到 4G 上去了，电台永远收
 * 不到。这里显式挑一个 TRANSPORT_WIFI 的 Network 并 `bindSocket`，绑定失败直接
 * 抛 [IOException] —— **不静默回退**，宁可连不上也不走错网卡。
 *
 * 用 per-socket 绑定而不是 `bindProcessToNetwork`：后者是进程级全局副作用，会把
 * 整个 App（包括将来的更新检查）都钉死在这张网卡上。这里只需要 UDP 走 Wi-Fi。
 */
class AndroidWifiSocketBinder(context: Context) : SocketBinder {

    private val appContext = context.applicationContext

    // allNetworks 在新 SDK 标了废弃，但替代品 registerNetworkCallback 是异步的，
    // 没法在“发一个包之前”同步拿到列表。连接电台热点时活动网络常常仍是蜂窝（热点没有
    // 互联网），所以必须枚举出 Wi-Fi 网卡，不能只看 activeNetwork。
    @Suppress("DEPRECATION")
    override fun bind(socket: DatagramSocket) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        // 优先用系统当前活动网络（如果它确实是 Wi-Fi），避免多张 Wi-Fi（热点+STA）时选错。
        val active = cm.activeNetwork
        val activeIsWifi = active != null &&
            cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val network = if (activeIsWifi && active != null) {
            active
        } else {
            cm.allNetworks.firstOrNull { candidate ->
                cm.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } ?: throw IOException("当前没有可用的 Wi-Fi 网络，已中止发送（不会退回蜂窝网络）")

        try {
            network.bindSocket(socket)
        } catch (e: IOException) {
            throw IOException("绑定 Wi-Fi 网卡失败：${e.message}", e)
        } catch (e: SecurityException) {
            throw IOException("绑定 Wi-Fi 网卡被拒绝：${e.message}", e)
        }
    }
}
