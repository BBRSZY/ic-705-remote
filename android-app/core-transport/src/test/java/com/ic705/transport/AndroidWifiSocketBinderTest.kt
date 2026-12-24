package com.ic705.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * 覆盖纯 JVM 子网前缀匹配、5 类路由决策及 bind 失败时 socket 关闭防 FD 泄漏。
 * 所有测试 IP 均采用 RFC 5737 / RFC 3849 文档保留段。
 */
class AndroidWifiSocketBinderTest {

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    // ---------- 子网前缀匹配边界 ----------

    @Test
    fun subnetMatch_ipv4Slash24() {
        val prefix = SubnetPrefix(ip("192.0.2.15"), 24)
        assertTrue(isInSubnet(ip("192.0.2.1"), prefix))
        assertTrue(isInSubnet(ip("192.0.2.254"), prefix))
        assertFalse(isInSubnet(ip("198.51.100.15"), prefix))
        assertFalse(isInSubnet(ip("192.0.3.15"), prefix))
    }

    @Test
    fun subnetMatch_ipv4Slash16() {
        val prefix = SubnetPrefix(ip("198.51.10.20"), 16)
        assertTrue(isInSubnet(ip("198.51.0.1"), prefix))
        assertTrue(isInSubnet(ip("198.51.255.254"), prefix))
        assertFalse(isInSubnet(ip("198.52.10.20"), prefix))
    }

    @Test
    fun subnetMatch_ipv4NonByteAlignedPrefix() {
        val prefix = SubnetPrefix(ip("203.0.113.10"), 25)
        assertTrue(isInSubnet(ip("203.0.113.0"), prefix))
        assertTrue(isInSubnet(ip("203.0.113.127"), prefix))
        assertFalse(isInSubnet(ip("203.0.113.128"), prefix))
    }

    @Test
    fun subnetMatch_ipv6AndMixedFamilyDoNotFalseMatch() {
        val v4Prefix = SubnetPrefix(ip("192.0.2.10"), 24)
        val v6Prefix = SubnetPrefix(ip("2001:db8:1::1"), 64)

        assertTrue(isInSubnet(ip("2001:db8:1::abcd"), v6Prefix))
        assertFalse(isInSubnet(ip("2001:db8:2::abcd"), v6Prefix))

        // 地址族不一致必须返回 false
        assertFalse(isInSubnet(ip("2001:db8:1::1"), v4Prefix))
        assertFalse(isInSubnet(ip("192.0.2.10"), v6Prefix))
    }

    @Test
    fun subnetMatch_rejectsInvalidAndZeroPrefixLengths() {
        val zero = SubnetPrefix(ip("192.0.2.1"), 0)
        val negative = SubnetPrefix(ip("192.0.2.1"), -1)
        val overflowV4 = SubnetPrefix(ip("192.0.2.1"), 33)
        val overflowV6 = SubnetPrefix(ip("2001:db8::1"), 129)

        assertFalse(isInSubnet(ip("198.51.100.1"), zero))
        assertFalse(isInSubnet(ip("192.0.2.1"), negative))
        assertFalse(isInSubnet(ip("192.0.2.1"), overflowV4))
        assertFalse(isInSubnet(ip("2001:db8::1"), overflowV6))
    }

    // ---------- 5 类路由决策 ----------

    @Test
    fun route_cellularAndActiveVpn_usesSystemVpnRoute() {
        val vpn = CandidateNetwork(id = "vpn0", isWifi = false, isVpn = true)
        val cell = CandidateNetwork(id = "cell0", isWifi = false, isVpn = false)

        val resolved = resolveNetworkRoute(
            active = vpn,
            allNetworks = listOf(cell, vpn),
            targetAddress = ip("198.51.100.20")
        )
        assertEquals(RouteDecision.USE_SYSTEM_VPN_ROUTE, resolved.decision)
        assertNull(resolved.wifiNetworkId)
    }

    @Test
    fun route_cellularAndSplitTunnelVpnOnlyInAllNetworks_usesSystemVpnRoute() {
        val cell = CandidateNetwork(id = "cell0", isWifi = false, isVpn = false)
        val splitVpn = CandidateNetwork(id = "vpn_split", isWifi = false, isVpn = true)

        val resolved = resolveNetworkRoute(
            active = cell,
            allNetworks = listOf(cell, splitVpn),
            targetAddress = ip("198.51.100.20")
        )
        assertEquals(RouteDecision.USE_SYSTEM_VPN_ROUTE, resolved.decision)
        assertNull(resolved.wifiNetworkId)
    }

    @Test
    fun route_externalWifiAndVpn_targetOutsideWifiSubnet_usesSystemVpnRoute() {
        val externalWifi = CandidateNetwork(
            id = "wifi_ext",
            isWifi = true,
            isVpn = false,
            subnets = listOf(SubnetPrefix(ip("203.0.113.5"), 24))
        )
        // 模拟部分 Android 版本：VPN activeNetwork 同时带有 TRANSPORT_WIFI 能力位
        val vpnWithWifiFlag = CandidateNetwork(
            id = "vpn0",
            isWifi = true,
            isVpn = true,
            subnets = listOf(SubnetPrefix(ip("198.51.100.1"), 24))
        )

        val resolved = resolveNetworkRoute(
            active = vpnWithWifiFlag,
            allNetworks = listOf(externalWifi, vpnWithWifiFlag),
            targetAddress = ip("198.51.100.20")
        )
        assertEquals(RouteDecision.USE_SYSTEM_VPN_ROUTE, resolved.decision)
        // 选中物理 Wi-Fi 而非 VPN 虚拟网络
        assertEquals("wifi_ext", resolved.wifiNetworkId)
    }

    @Test
    fun route_localWifiAndVpn_targetInsideWifiSubnet_bindsWifi() {
        val localWifi = CandidateNetwork(
            id = "wifi_local",
            isWifi = true,
            isVpn = false,
            subnets = listOf(SubnetPrefix(ip("192.0.2.50"), 24))
        )
        val globalVpn = CandidateNetwork(id = "vpn_global", isWifi = false, isVpn = true)

        val resolved = resolveNetworkRoute(
            active = globalVpn,
            allNetworks = listOf(localWifi, globalVpn),
            targetAddress = ip("192.0.2.99")
        )
        assertEquals(RouteDecision.BIND_WIFI, resolved.decision)
        assertEquals("wifi_local", resolved.wifiNetworkId)
    }

    @Test
    fun route_noVpnWithWifi_bindsWifiEvenWhenTargetOutsideOrNull() {
        val localWifi = CandidateNetwork(
            id = "wifi_ap",
            isWifi = true,
            isVpn = false,
            subnets = listOf(SubnetPrefix(ip("192.0.2.2"), 24))
        )
        val cell = CandidateNetwork(id = "cell0", isWifi = false, isVpn = false)

        val resolvedOutside = resolveNetworkRoute(
            active = cell,
            allNetworks = listOf(cell, localWifi),
            targetAddress = ip("198.51.100.10")
        )
        assertEquals(RouteDecision.BIND_WIFI, resolvedOutside.decision)
        assertEquals("wifi_ap", resolvedOutside.wifiNetworkId)

        val resolvedNull = resolveNetworkRoute(
            active = localWifi,
            allNetworks = listOf(localWifi),
            targetAddress = null
        )
        assertEquals(RouteDecision.BIND_WIFI, resolvedNull.decision)
        assertEquals("wifi_ap", resolvedNull.wifiNetworkId)
    }

    @Test
    fun route_noVpnNoWifi_returnsNoWifiAvailableAndClosesSocketOnBindFailure() {
        val cell = CandidateNetwork(id = "cell0", isWifi = false, isVpn = false)
        val resolved = resolveNetworkRoute(
            active = cell,
            allNetworks = listOf(cell),
            targetAddress = ip("192.0.2.10")
        )
        assertEquals(RouteDecision.NO_WIFI_AVAILABLE, resolved.decision)
        assertNull(resolved.wifiNetworkId)

        val capturedSocket = AtomicReference<DatagramSocket>()
        val capturedTarget = AtomicReference<InetAddress?>()
        val failingBinder = object : SocketBinder {
            override fun bind(socket: DatagramSocket) = bind(socket, null)
            override fun bind(socket: DatagramSocket, targetAddress: InetAddress?) {
                capturedSocket.set(socket)
                capturedTarget.set(targetAddress)
                throw IOException("当前没有可用的 Wi-Fi 网络，已中止发送（不会退回蜂窝网络）")
            }
        }
        val transport = WifiUdpTransport(failingBinder)
        val target = ip("192.0.2.10")
        try {
            transport.newSocket(target)
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("Wi-Fi"))
        }
        assertEquals(target, capturedTarget.get())
        assertTrue("bind 失败后 socket 必须已关闭以防 FD 泄漏", capturedSocket.get().isClosed)
    }
}
