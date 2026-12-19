package com.ic705.transport

import com.ic705.protocol.civ.CivCommands
import com.ic705.protocol.civ.CivLink
import com.ic705.protocol.civ.CivReplies
import com.ic705.protocol.state.PttRequestResult
import com.ic705.protocol.state.PttSource
import com.ic705.protocol.state.TxController
import com.ic705.protocol.state.TxSafetyConfig
import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 对着 `tools/mock_ic705/` 的真实 UDP 握手 + CI-V 读频率 + 心跳保活。
 *
 * 默认跳过（没有 mock 在跑时不能假装通过）。跑法：
 *   python tools/mock_ic705/ic705_mock.py --port 50800 --civ-port 50801 --audio-port 50802
 *   gradle :core-transport:test -Dmock.port=50800
 */
class MockRadioIntegrationTest {

    @Test
    fun connectsToMockRadioAndReadsFrequency() {
        val host = System.getProperty("mock.host") ?: "127.0.0.1"
        val port = System.getProperty("mock.port")?.toIntOrNull()
        assumeTrue("没有指定 -Dmock.port=<控制端口>，跳过对 mock 的集成测试", port != null)

        runBlocking {
            val transport = WifiUdpTransport(NoopSocketBinder)
            val logs = mutableListOf<String>()
            val frames = mutableListOf<String>()
            val collector = launch { transport.logs.collect { logs += "[${it.level}] ${it.message}" } }
            val frameCollector = launch {
                transport.incoming.collect {
                    frames += "cmd=${it.command} sub=${it.subCommand} from=${it.from} " +
                        "data=${it.data.joinToString(" ") { b -> "%02X".format(b) }}"
                }
            }
            try {
                val connected = transport.connect(
                    TransportConfig.Wifi(host = host, controlPort = port!!, user = "ic705", password = "ic705")
                )
                assertTrue("握手失败，日志：\n" + logs.joinToString("\n"), connected)
                assertEquals(LinkState.READY, transport.state.value)

                val link = CivLink({ frame -> transport.send(frame) }, transport.incoming)
                val reply = withTimeout(5_000) { link.request(CivCommands.readFrequency(), timeoutMs = 2_000) }
                assertNotNull(
                    "读频率没有得到应答。日志：\n" + logs.joinToString("\n") +
                        "\n收到的帧：\n" + frames.joinToString("\n"),
                    reply
                )
                assertEquals(14_074_000L, CivReplies.frequency(reply!!))

                // 心跳保活：mock 每 500ms 发一次 PING 请求，连续 2 秒收不到我们的回复
                // 就不再回应我们的心跳（模拟真实电台踢掉失联客户端）。
                // 所以“4 秒后仍然是 READY”同时证明了两件事：我们会回 PING，也会发 PING。
                delay(4_000)
                assertEquals(
                    "心跳没保住，日志：\n" + logs.joinToString("\n"),
                    LinkState.READY,
                    transport.state.value
                )
                val again = withTimeout(5_000) { link.request(CivCommands.readFrequency(), timeoutMs = 2_000) }
                assertNotNull("心跳之后读频率失败。日志：\n" + logs.joinToString("\n"), again)
                assertEquals(14_074_000L, CivReplies.frequency(again!!))
            } finally {
                frameCollector.cancel()
                collector.cancel()
                transport.disconnect()
            }
        }
    }

    @Test
    fun pttRoundTripUsesTheSameCommandId() {
        val host = System.getProperty("mock.host") ?: "127.0.0.1"
        val port = System.getProperty("mock.port")?.toIntOrNull()
        assumeTrue("没有指定 -Dmock.port=<控制端口>，跳过对 mock 的集成测试", port != null)

        runBlocking {
            val transport = WifiUdpTransport(NoopSocketBinder)
            val logs = mutableListOf<String>()
            val collector = launch { transport.logs.collect { logs += "[${it.level}] ${it.message}" } }
            try {
                val connected = transport.connect(
                    TransportConfig.Wifi(host = host, controlPort = port!!, user = "ic705", password = "ic705")
                )
                assertTrue("握手失败，日志：\n" + logs.joinToString("\n"), connected)

                val tx = TxController(TxSafetyConfig(), System::currentTimeMillis)
                transport.pttResultListener = tx
                tx.onHeartbeat()

                assertEquals(PttRequestResult.STARTED, tx.onPttPressed(PttSource.PTT_BUTTON))
                tx.drainCommands().forEach { transport.dispatch(it) }
                delay(600)
                assertTrue("PTT 按下后没有进入发射态，日志：\n" + logs.joinToString("\n"), tx.isTransmitting)
                assertTrue("发射时必须静音本地喇叭（半双工防啸叫）", tx.shouldMuteSpeaker)

                tx.onPttReleased()
                tx.drainCommands().forEach { transport.dispatch(it) }
                delay(800)
                assertFalse("松手后没有回到接收态，日志：\n" + logs.joinToString("\n"), tx.isTransmitting)
                assertFalse("OFF 已确认后应恢复喇叭", tx.shouldMuteSpeaker)
            } finally {
                collector.cancel()
                transport.disconnect()
            }
        }
    }

    @Test
    fun audioLoopbackRoundTripDeliversIntactPcmFrames() {
        val host = System.getProperty("mock.host") ?: "127.0.0.1"
        val port = System.getProperty("mock.port")?.toIntOrNull()
        assumeTrue("没有指定 -Dmock.port=<控制端口>，跳过对 mock 的集成测试", port != null)

        runBlocking {
            val transport = WifiUdpTransport(NoopSocketBinder)
            try {
                val connected = transport.connect(
                    TransportConfig.Wifi(host = host, controlPort = port!!, user = "ic705", password = "ic705")
                )
                assertTrue("握手失败", connected)

                val received = mutableListOf<ByteArray>()
                val collectJob = launch {
                    transport.incomingAudio.take(3).toList(received)
                }
                delay(50)
                val samples = (1..3).map { idx -> ByteArray(480) { (idx * 17 + it).toByte() } }
                for (pcm in samples) {
                    assertTrue(transport.sendAudio(pcm))
                    delay(25)
                }
                withTimeout(3_000) { collectJob.join() }
                assertEquals(3, received.size)
                for (i in samples.indices) {
                    assertArrayEquals(samples[i], received[i])
                }
            } finally {
                transport.disconnect()
            }
        }
    }
}
