package com.ic705.transport

import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivLink
import com.ic705.protocol.civ.CivReplies
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 对着真实 IC-705 的只读联调测试（不发射 PTT）：
 * 握手 → 读频率 → 保活 4 秒 → 再读频率 → 干净断开。
 *
 * 默认跳过；运行方式：
 *   gradle :core-transport:testDebugUnitTest -Dreal.host=192.0.2.10 -Dreal.port=50001 -Dreal.user=ic705 -Dreal.password=testpass
 */
class RealRadioIntegrationTest {

    @Test
    fun connectsToRealRadioAndReadsFrequency() {
        val host = System.getProperty("real.host")
        assumeTrue("未指定 -Dreal.host，跳过真机联调测试", !host.isNullOrBlank())

        val port = System.getProperty("real.port")?.toIntOrNull() ?: 50001
        val user = System.getProperty("real.user") ?: "ic705"
        val password = System.getProperty("real.password") ?: "testpass"

        runBlocking {
            val transport = WifiUdpTransport(NoopSocketBinder)
            val logs = mutableListOf<String>()
            val collector = launch { transport.logs.collect { logs += "[${it.level}] ${it.message}" } }
            try {
                val connected = transport.connect(
                    TransportConfig.Wifi(host = host!!, controlPort = port, user = user, password = password)
                )
                assertTrue("真机握手失败，日志：\n" + logs.joinToString("\n"), connected)
                assertEquals(LinkState.READY, transport.state.value)

                val link = CivLink({ frame -> transport.send(frame) }, transport.incoming)
                val reply = withTimeout(5_000) { link.request(CivCommands.readFrequency(), timeoutMs = 2_000) }
                assertNotNull("真机读频率无应答，日志：\n" + logs.joinToString("\n"), reply)
                val freq1 = CivReplies.frequency(reply!!)
                assertNotNull("真机频率帧无法解码", freq1)
                assertTrue("真机频率超出合理范围：$freq1", freq1!! in 30_000L..470_000_000L)
                println("REAL_IC705_FREQ_1=$freq1 Hz rig=${transport.rigName}")

                delay(4_000)
                assertEquals(
                    "真机保活 4 秒后断线，日志：\n" + logs.joinToString("\n"),
                    LinkState.READY,
                    transport.state.value
                )
                val reply2 = withTimeout(5_000) { link.request(CivCommands.readFrequency(), timeoutMs = 2_000) }
                assertNotNull("保活后读频率无应答，日志：\n" + logs.joinToString("\n"), reply2)
                val freq2 = CivReplies.frequency(reply2!!)
                assertNotNull("保活后频率帧无法解码", freq2)
                println("REAL_IC705_FREQ_2=$freq2 Hz")
            } finally {
                collector.cancel()
                transport.disconnect()
            }
        }
    }
}
