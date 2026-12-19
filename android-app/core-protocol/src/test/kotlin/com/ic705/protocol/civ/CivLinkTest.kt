package com.ic705.protocol.civ

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CivLinkTest {

    private val frequencyReply = CivFrame(
        to = CivFrame.ADDRESS_CONTROLLER,
        from = CivFrame.ADDRESS_IC705,
        command = 0x03,
        subCommand = null,
        data = byteArrayOf(0x00, 0x40, 0x07, 0x14, 0x00)
    )

    @Test
    fun `request returns the matching reply`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ true }, incoming, defaultTimeoutMs = 1_000)

        val pending = async { link.request(CivCommands.readFrequency()) }
        delay(80)
        incoming.emit(frequencyReply)

        val reply = pending.await()
        assertNotNull(reply)
        assertEquals(0x03, reply.command)
    }

    @Test
    fun `request ignores replies to other commands`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ true }, incoming, defaultTimeoutMs = 300)

        val pending = async { link.request(CivCommands.readFrequency()) }
        delay(60)
        incoming.emit(
            CivFrame(
                to = CivFrame.ADDRESS_CONTROLLER,
                from = CivFrame.ADDRESS_IC705,
                command = 0x15,
                subCommand = CivCommands.METER_S_METER,
                data = byteArrayOf(0x01, 0x02)
            )
        )

        assertNull(pending.await())
    }

    @Test
    fun `request returns null on timeout`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ true }, incoming, defaultTimeoutMs = 150)
        assertNull(link.request(CivCommands.readFrequency()))
    }

    @Test
    fun `request returns null when the sender fails`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ false }, incoming, defaultTimeoutMs = 150)
        assertNull(link.request(CivCommands.readFrequency()))
    }

    @Test
    fun `write returns true only for FB`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ true }, incoming, defaultTimeoutMs = 500)

        val accepted = async { link.write(CivCommands.setFrequency(14_074_000)) }
        delay(60)
        incoming.emit(
            CivFrame(
                to = CivFrame.ADDRESS_CONTROLLER,
                from = CivFrame.ADDRESS_IC705,
                command = CivLink.ACK,
                subCommand = null,
                data = ByteArray(0)
            )
        )
        assertTrue(accepted.await())

        val rejected = async { link.write(CivCommands.setFrequency(14_074_000)) }
        delay(60)
        incoming.emit(
            CivFrame(
                to = CivFrame.ADDRESS_CONTROLLER,
                from = CivFrame.ADDRESS_IC705,
                command = CivLink.NAK,
                subCommand = null,
                data = ByteArray(0)
            )
        )
        assertFalse(rejected.await())
    }

    @Test
    fun `write returns false on timeout`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val link = CivLink({ true }, incoming, defaultTimeoutMs = 120)
        assertFalse(link.write(CivCommands.setPtt(false)))
    }

    @Test
    fun `concurrent requests are serialized and each gets its own reply`() = runBlocking {
        val incoming = MutableSharedFlow<CivFrame>(extraBufferCapacity = 8)
        val sent = mutableListOf<Int>()
        // 这正是“指令队列”的语义：CI-V 没有事务号，只能一问一答。
        val link = CivLink(
            sender = { frame ->
                sent += frame.command
                true
            },
            incoming = incoming,
            defaultTimeoutMs = 1_000
        )

        val firstReply = frequencyReply
        val secondReply = CivFrame(
            to = CivFrame.ADDRESS_CONTROLLER,
            from = CivFrame.ADDRESS_IC705,
            command = 0x15,
            subCommand = CivCommands.METER_S_METER,
            data = byteArrayOf(0x58)
        )

        val a = async { link.request(CivCommands.readFrequency()) }
        val b = async {
            delay(30) // 确保 b 在 a 之后发起，队形是确定的
            link.request(CivCommands.readMeter(CivCommands.METER_S_METER))
        }

        delay(120)
        // 第一条发出后第二条不能抢跑：此时只应看到一条命令。
        assertEquals(1, sent.size)
        incoming.emit(firstReply)
        delay(120)
        assertEquals(2, sent.size)
        incoming.emit(secondReply)

        assertEquals(0x03, a.await()?.command)
        assertEquals(0x15, b.await()?.command)
    }
}
