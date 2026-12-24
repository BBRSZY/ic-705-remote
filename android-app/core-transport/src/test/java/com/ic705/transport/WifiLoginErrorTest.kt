package com.ic705.transport

import com.ic705.protocol.transport.LinkState
import com.ic705.protocol.transport.TransportConfig
import com.ic705.protocol.transport.TransportLog
import com.ic705.protocol.udp.UdpProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WifiLoginErrorTest {

    @Test
    fun bigEndianAuthRejectedCodeIsParsedAndClassifiedAsFatal() {
        val pkt = ByteArray(UdpProtocol.LOGIN_RESPONSE_SIZE)
        ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN).putInt(0, pkt.size)
        // offset 0x30 大端写入 0xFFFFFFFE
        ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN).putInt(0x30, 0xFFFFFFFE.toInt())

        val parsed = UdpProtocol.parseLoginResponse(pkt)
        assertEquals(0xFFFFFFFEL, parsed?.error)
        assertTrue(WifiUdpTransport.isFatalLoginError(WifiUdpTransport.LOGIN_ERROR_AUTH_REJECTED))
        assertTrue(WifiUdpTransport.isFatalLoginError(WifiUdpTransport.LOGIN_ERROR_REJECTED_GENERIC))
        assertFalse(WifiUdpTransport.isFatalLoginError(0xFEFFFFFFL))
        assertFalse(WifiUdpTransport.isFatalLoginError(0L))
    }

    @Test
    fun authRejected0xFFFFFFFEStopsRetryAndLogsEmptyUserExplicitly() = runBlocking {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 200
        }
        val port = server.localPort
        val loginAttempts = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val serverThread = Thread {
            val buf = ByteArray(2048)
            while (running.get()) {
                try {
                    val req = DatagramPacket(buf, buf.size)
                    server.receive(req)
                    val data = req.data.copyOfRange(req.offset, req.offset + req.length)
                    val type = UdpProtocol.type(data)
                    val clientId = UdpProtocol.sentId(data) ?: 0L
                    val rigId = 0x12345678L
                    val reply: ByteArray? = when {
                        type == UdpProtocol.TYPE_ARE_YOU_THERE ->
                            UdpProtocol.control(UdpProtocol.TYPE_I_AM_HERE, 0, rigId, clientId)
                        type == UdpProtocol.TYPE_READY ->
                            UdpProtocol.control(UdpProtocol.TYPE_READY, 1, rigId, clientId)
                        data.size == UdpProtocol.LOGIN_SIZE -> {
                            loginAttempts.incrementAndGet()
                            ByteArray(UdpProtocol.LOGIN_RESPONSE_SIZE).also { resp ->
                                ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN)
                                    .putInt(0, resp.size)
                                    .putInt(8, rigId.toInt())
                                    .putInt(12, clientId.toInt())
                                ByteBuffer.wrap(resp).order(ByteOrder.BIG_ENDIAN)
                                    .putInt(0x30, 0xFFFFFFFE.toInt())
                            }
                        }
                        else -> null
                    }
                    if (reply != null) {
                        server.send(DatagramPacket(reply, reply.size, req.address, req.port))
                    }
                } catch (_: Exception) {
                    // timeout / closed
                }
            }
        }.apply { isDaemon = true; start() }

        val logs = CopyOnWriteArrayList<TransportLog>()
        val transport = WifiUdpTransport(SocketBinder { })
        val logJob = launch(start = CoroutineStart.UNDISPATCHED) { transport.logs.collect { logs.add(it) } }
        try {
            val ok = transport.connect(
                TransportConfig.Wifi(
                    host = "127.0.0.1",
                    controlPort = port,
                    user = "",
                    password = ""
                )
            )
            assertFalse(ok)
            assertEquals(LinkState.FAILED, transport.state.value)
            assertEquals(1, loginAttempts.get())
            assertTrue(logs.any { it.message.contains("开始新连接会话") })
            assertTrue(logs.any { it.message.contains("用户 <空>") })
            assertTrue(logs.any { it.message.contains("FFFFFFFE") })
        } finally {
            transport.disconnect()
            logJob.cancel()
            running.set(false)
            server.close()
            serverThread.join(1_000)
        }
    }
}
