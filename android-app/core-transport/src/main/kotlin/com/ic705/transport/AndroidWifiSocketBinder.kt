package com.ic705.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress

/** 一条网卡直连前缀（地址 + 前缀长度），纯 JVM 可测。 */
internal data class SubnetPrefix(
    val address: InetAddress,
    val prefixLength: Int
)

/** UDP socket 路由决策结果。 */
internal enum class RouteDecision {
    /** 绑定到物理 Wi-Fi 网卡。 */
    BIND_WIFI,

    /** 跳过 bindSocket，交由 Android 系统路由表（如 VPN tun0）转发。 */
    USE_SYSTEM_VPN_ROUTE,

    /** 无活跃 VPN 且无可用 Wi-Fi，中止发送避免误走蜂窝网。 */
    NO_WIFI_AVAILABLE
}

/**
 * 纯 JVM 子网前缀匹配：仅在地址族一致（同为 IPv4 或同为 IPv6）且前缀长度合法
 * （`1..maxBits`）时按位比对。排除 `/0` 以免异常默认路由把远程流量误判为直连。
 */
internal fun isInSubnet(target: InetAddress, prefix: SubnetPrefix): Boolean {
    val targetBytes = target.address
    val prefixBytes = prefix.address.address
    if (targetBytes.size != prefixBytes.size) return false
    val maxBits = targetBytes.size * 8
    if (prefix.prefixLength !in 1..maxBits) return false

    val fullBytes = prefix.prefixLength / 8
    val remBits = prefix.prefixLength % 8
    for (i in 0 until fullBytes) {
        if (targetBytes[i] != prefixBytes[i]) return false
    }
    if (remBits > 0) {
        val mask = (0xFF shl (8 - remBits)) and 0xFF
        val targetMasked = (targetBytes[fullBytes].toInt() and 0xFF) and mask
        val prefixMasked = (prefixBytes[fullBytes].toInt() and 0xFF) and mask
        if (targetMasked != prefixMasked) return false
    }
    return true
}

/**
 * Wi-Fi 直连子网优先 + VPN 自动放行路由策略：
 * 1. 存在活跃 Wi-Fi 且目标 IP 落在任一直连子网内 → 强制绑定 Wi-Fi（直达局域网/热点电台，不被全局 VPN 拦截）；
 * 2. 否则若存在活跃 VPN（含分流 VPN） → 跳过绑定，交由系统路由表（tun0）转发；
 * 3. 否则（无 VPN） → 维持原策略：有 Wi-Fi 则绑定 Wi-Fi，无 Wi-Fi 则报错中止。
 */
internal fun decideRoute(
    hasWifi: Boolean,
    hasVpn: Boolean,
    wifiSubnets: List<SubnetPrefix>,
    targetAddress: InetAddress?
): RouteDecision {
    if (hasWifi && targetAddress != null && wifiSubnets.any { isInSubnet(targetAddress, it) }) {
        return RouteDecision.BIND_WIFI
    }
    if (hasVpn) {
        return RouteDecision.USE_SYSTEM_VPN_ROUTE
    }
    return if (hasWifi) RouteDecision.BIND_WIFI else RouteDecision.NO_WIFI_AVAILABLE
}

internal data class CandidateNetwork(
    val id: String,
    val isWifi: Boolean,
    val isVpn: Boolean,
    val subnets: List<SubnetPrefix> = emptyList()
)

internal data class ResolvedRoute(
    val decision: RouteDecision,
    val wifiNetworkId: String?
)

/**
 * 汇总 activeNetwork 与 allNetworks 后执行路由决策（纯 JVM 可测）：
 * - VPN 判定同时覆盖 activeNetwork 与 allNetworks（兼容分流 AllowedIPs 仅出现在 allNetworks 的场景）；
 * - 物理 Wi-Fi 选取排除同时携带 TRANSPORT_VPN 的网络（避免部分 Android 版本将 VPN 网络误当作物理 Wi-Fi）。
 */
internal fun resolveNetworkRoute(
    active: CandidateNetwork?,
    allNetworks: List<CandidateNetwork>,
    targetAddress: InetAddress?
): ResolvedRoute {
    val hasVpn = active?.isVpn == true || allNetworks.any { it.isVpn }
    val wifiCandidate = if (active != null && active.isWifi && !active.isVpn) {
        active
    } else {
        allNetworks.firstOrNull { it.isWifi && !it.isVpn }
    }
    val decision = decideRoute(
        hasWifi = wifiCandidate != null,
        hasVpn = hasVpn,
        wifiSubnets = wifiCandidate?.subnets.orEmpty(),
        targetAddress = targetAddress
    )
    return ResolvedRoute(decision = decision, wifiNetworkId = wifiCandidate?.id)
}

/**
 * 按「Wi-Fi 直连子网优先 + VPN 自动放行」策略处理 UDP socket 网卡绑定。
 *
 * 为什么不能一刀切绑定 Wi-Fi：
 * - 在家直连电台或连机内热点（无外网）+ 4G/5G 双通时，需要把 UDP socket 绑到物理 Wi-Fi；
 * - 在外通过 5G + WireGuard 或外部 Wi-Fi + WireGuard 远程回家时，强制绑 Wi-Fi 会直接失败或绕过 tun0。
 *
 * 用 per-socket 绑定而不是 `bindProcessToNetwork`：避免进程级全局副作用。
 */
class AndroidWifiSocketBinder(context: Context) : SocketBinder {

    private val appContext = context.applicationContext

    override fun bind(socket: DatagramSocket) = bind(socket, null)

    // allNetworks 在新 SDK 标了废弃，但替代品 registerNetworkCallback 是异步的，
    // 没法在“发一个包之前”同步拿到列表。连接电台热点或使用分流 VPN 时，需要同步枚举
    // 活跃 Wi-Fi 与 TRANSPORT_VPN，不能只看 activeNetwork。
    @Suppress("DEPRECATION")
    override fun bind(socket: DatagramSocket, targetAddress: InetAddress?) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val active = cm.activeNetwork
        val allNetworks = cm.allNetworks
        val networkById = LinkedHashMap<String, android.net.Network>()

        fun toCandidate(network: android.net.Network): CandidateNetwork {
            val id = network.toString()
            networkById[id] = network
            val caps = cm.getNetworkCapabilities(network)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val subnets = if (isWifi && !isVpn) {
                cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { linkAddr ->
                    linkAddr.address?.let { addr -> SubnetPrefix(addr, linkAddr.prefixLength) }
                }.orEmpty()
            } else {
                emptyList()
            }
            return CandidateNetwork(id = id, isWifi = isWifi, isVpn = isVpn, subnets = subnets)
        }

        val activeCandidate = active?.let(::toCandidate)
        val allCandidates = allNetworks.map(::toCandidate)
        val resolved = resolveNetworkRoute(activeCandidate, allCandidates, targetAddress)
        val wifiNetwork = resolved.wifiNetworkId?.let { networkById[it] }

        when (resolved.decision) {
            RouteDecision.USE_SYSTEM_VPN_ROUTE -> {
                Log.i(TAG, "检测到活跃 VPN 且目标不在当前 Wi-Fi 直连子网，交由系统路由表转发（hasWifi=${wifiNetwork != null}）")
            }
            RouteDecision.NO_WIFI_AVAILABLE -> {
                throw IOException("当前没有可用的 Wi-Fi 网络，已中止发送（不会退回蜂窝网络）")
            }
            RouteDecision.BIND_WIFI -> {
                val targetNetwork = wifiNetwork
                    ?: throw IOException("当前没有可用的 Wi-Fi 网络，已中止发送（不会退回蜂窝网络）")
                try {
                    targetNetwork.bindSocket(socket)
                } catch (e: IOException) {
                    throw IOException("绑定 Wi-Fi 网卡失败：${e.message}", e)
                } catch (e: SecurityException) {
                    throw IOException("绑定 Wi-Fi 网卡被拒绝：${e.message}", e)
                }
            }
        }
    }

    private companion object {
        const val TAG = "Ic705SocketBinder"
    }
}
