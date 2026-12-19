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

import java.io.File
import java.util.Properties

/**
 * 对着真实 IC-705 的只读联调测试（不发射 PTT）：
 * 握手 → 读频率 → 保活 4 秒 → 再读频率 → 干净断开。
 *
 * 参数读取优先级：JVM 系统属性 (-Dreal.*) > 环境变量 (IC705_*) > local.properties (real.*) > 默认占位值。
 * 默认跳过；运行方式示例：
 *   gradle :core-transport:testDebugUnitTest \
 *     -Dreal.host=192.168.59.1 -Dreal.port=50001 -Dreal.user=ic705 -Dreal.password=<YOUR_PASSWORD>
 */
class RealRadioIntegrationTest {

    private fun loadLocalProperties(): Properties {
        val props = Properties()
        val candidates = listOf(
            File("local.properties"),
            File("../local.properties"),
            File("android-app/local.properties"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: return props
        file.inputStream().use { props.load(it) }
        return props
    }

    private fun resolveConfig(
        propKey: String,
        envKey: String,
        localProps: Properties,
        defaultValue: String? = null,
    ): String? {
        return System.getProperty(propKey)?.takeIf { it.isNotBlank() }
            ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
            ?: localProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
            ?: defaultValue
    }

    @Test
    fun connectsToRealRadioAndReadsFrequency() {
        val localProps = loadLocalProperties()
        val configuredHost = resolveConfig("real.host", "IC705_HOST", localProps, null)
        assumeTrue("未配置 real.host / IC705_HOST，跳过真机联调测试", !configuredHost.isNullOrBlank())

        val host = configuredHost ?: "192.168.59.1"
        val port = resolveConfig("real.port", "IC705_PORT", localProps, "50001")?.toIntOrNull() ?: 50001
        val user = resolveConfig("real.user", "IC705_USER", localProps, "ic705") ?: "ic705"
        val password = resolveConfig("real.password", "IC705_PASSWORD", localProps, "<YOUR_PASSWORD>")
            ?: "<YOUR_PASSWORD>"
        @Suppress("UNUSED_VARIABLE")
        val btMac = resolveConfig("real.btMac", "IC705_BT_MAC", localProps, "00:11:22:33:44:55")
            ?: "00:11:22:33:44:55"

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
