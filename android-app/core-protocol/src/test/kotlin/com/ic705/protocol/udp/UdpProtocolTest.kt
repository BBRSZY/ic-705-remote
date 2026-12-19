package com.ic705.protocol.udp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UdpProtocolTest {

    private fun ByteArray.u(off: Int) = this[off].toInt() and 0xFF

    @Test
    fun `control packet layout`() {
        val p = UdpProtocol.areYouThere(seq = 1, localId = 0x11223344)
        assertEquals(0x10, p.size)
        assertEquals(0x10L, UdpProtocol.readLe32(p, 0))
        assertEquals(0x03, UdpProtocol.type(p))
        assertEquals(1, UdpProtocol.sequence(p))
        assertEquals(0x11223344L, UdpProtocol.sentId(p))
        assertEquals(0L, UdpProtocol.recvId(p))
    }

    @Test
    fun `ping request and reply`() {
        val request = UdpProtocol.ping(seq = 7, localId = 1, remoteId = 2, timestampMs = 123_456)
        assertEquals(0x15, request.size)
        val parsed = UdpProtocol.parsePing(request)!!
        assertFalse(parsed.isReply)
        assertEquals(7, parsed.seq)
        assertEquals(123_456L, parsed.timestamp)

        val reply = UdpProtocol.pingReply(request, localId = 2, remoteId = 1)
        val parsedReply = UdpProtocol.parsePing(reply)!!
        assertTrue(parsedReply.isReply)
        assertEquals(7, parsedReply.seq)
        assertEquals(123_456L, parsedReply.timestamp)
        assertEquals(2L, parsedReply.localId)
    }

    @Test
    fun `login has big endian magic and passcode fields`() {
        val p = UdpProtocol.login(
            UdpProtocol.LoginRequest(
                localId = 0x01020304,
                remoteId = 0x05060708,
                innerSeq = 3,
                localToken = 0x1111,
                rigToken = 0x2222,
                user = "user",
                password = "pass",
                appName = "IC705Android"
            )
        )
        assertEquals(0x80, p.size)
        assertEquals(0L, UdpProtocol.readLe32(p, 0) - 0x80)
        assertEquals(0, UdpProtocol.type(p))
        assertEquals(0x0070, UdpProtocol.readBe16(p, 18))
        assertEquals(1, p.u(20))
        assertEquals(0, p.u(21))
        assertEquals(3, UdpProtocol.readBe16(p, 22))
        assertEquals(0x1111, UdpProtocol.readBe16(p, 26))
        assertEquals(0x2222L, UdpProtocol.readBe32(p, 28))
        assertContentEquals(PassCode.encode("user"), p.copyOfRange(64, 80))
        assertContentEquals(PassCode.encode("pass"), p.copyOfRange(80, 96))
        assertEquals("IC705Android", String(p, 96, 12, Charsets.US_ASCII))
    }

    @Test
    fun `login response parses error and rig token`() {
        val p = ByteArray(0x60)
        UdpProtocol.writeLe32(p, 0, 0x60)
        UdpProtocol.writeBe32(p, 0x30, 0)
        UdpProtocol.writeBe32(p, 0x1C, 0xDEADBEEF)
        val r = UdpProtocol.parseLoginResponse(p)!!
        assertEquals(0L, r.error)
        assertEquals(0xDEADBEEFL, r.rigToken)
        assertNull(UdpProtocol.parseLoginResponse(ByteArray(0x60)))
    }

    @Test
    fun `conninfo layout`() {
        val p = UdpProtocol.connInfo(
            UdpProtocol.ConnInfo(
                localId = 1,
                remoteId = 2,
                innerSeq = 1,
                localToken = 0x1234,
                rigToken = 0x99,
                mac = byteArrayOf(1, 2, 3, 4, 5, 6),
                rigName = "IC-705",
                user = "u",
                civPort = 50001,
                audioPort = 50002
            )
        )
        assertEquals(0x90, p.size)
        assertEquals(0x10, p.u(0x26))
        assertEquals(0x80, p.u(0x27))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), p.copyOfRange(0x28, 0x2E))
        assertEquals("IC-705", String(p, 64, 6, Charsets.US_ASCII))
        assertEquals(0x04, p.u(0x72))
        assertEquals(12000L, UdpProtocol.readBe32(p, 0x74))
        assertEquals(50001L, UdpProtocol.readBe32(p, 0x7C))
        assertEquals(50002L, UdpProtocol.readBe32(p, 0x80))
        assertEquals(0xF0L, UdpProtocol.readBe32(p, 0x84))

        p[0x60] = 0x01
        val reply = UdpProtocol.parseConnInfo(p)!!
        assertEquals(1, reply.busy)
        assertEquals("IC-705", reply.rigName)
    }

    @Test
    fun `status layout`() {
        val p = ByteArray(0x50)
        UdpProtocol.writeLe32(p, 0, 0x50)
        UdpProtocol.writeBe32(p, 0x30, 0)
        p[0x40] = 0x00
        UdpProtocol.writeBe16(p, 0x42, 50001)
        UdpProtocol.writeBe16(p, 0x46, 50002)
        val s = UdpProtocol.parseStatus(p)!!
        assertEquals(0L, s.error)
        assertEquals(0, s.busy)
        assertEquals(50001, s.civPort)
        assertEquals(50002, s.audioPort)
    }

    @Test
    fun `civ wrap and parse round trip`() {
        val civ = byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(), 0x03, 0xFD.toByte())
        val p = UdpProtocol.wrapCiv(civ, localId = 0x11, remoteId = 0x22, civSeq = 0x0102)
        assertEquals(0xC1, p.u(0x10))
        assertEquals(civ.size, UdpProtocol.readLe16(p, 0x11))
        assertEquals(0x0102, UdpProtocol.readBe16(p, 0x13))
        assertEquals(0, UdpProtocol.type(p))

        val parsed = UdpProtocol.parseCiv(p)!!
        assertEquals(0x0102, parsed.civSeq)
        assertContentEquals(civ, parsed.civ)
    }

    @Test
    fun `retransmit is not treated as fresh civ`() {
        val p = UdpProtocol.wrapCiv(byteArrayOf(0xFE.toByte(), 0xFD.toByte()), 1, 2, 1)
        UdpProtocol.writeLe16(p, 4, UdpProtocol.TYPE_RETRANSMIT)
        assertNull(UdpProtocol.parseCiv(p))
    }

    @Test
    fun `civ length mismatch is rejected`() {
        val p = UdpProtocol.wrapCiv(byteArrayOf(0xFE.toByte(), 0xFD.toByte()), 1, 2, 1)
        UdpProtocol.writeLe16(p, 0x11, 99)
        assertNull(UdpProtocol.parseCiv(p))
    }

    @Test
    fun `open close civ stream`() {
        val open = UdpProtocol.openCloseCiv(true, 1, 2, 9)
        assertEquals(0x16, open.size)
        assertEquals(0xC0, open.u(0x10))
        assertEquals(0x04, open.u(0x15))
        assertEquals(0x00, UdpProtocol.openCloseCiv(false, 1, 2, 9).u(0x15))
    }

    @Test
    fun `audio packet uses big endian pcm length`() {
        val pcm = ByteArray(240) { it.toByte() }
        val p = UdpProtocol.audio(pcm, seq = 5, localId = 1, remoteId = 2)
        assertEquals(0x18 + 240, p.size)
        assertEquals(240, UdpProtocol.readBe16(p, 0x16))
        assertContentEquals(pcm, UdpProtocol.parseAudio(p))
    }

    @Test
    fun `audio rejects wrong length`() {
        val pcm = ByteArray(10)
        val p = UdpProtocol.audio(pcm, 1, 1, 2)
        p[0x17] = 0x09 // pcmLen 变成 9，与剩余 10 字节不符
        assertNull(UdpProtocol.parseAudio(p))
    }

    @Test
    fun `well formed requires length field to equal size`() {
        assertTrue(UdpProtocol.isWellFormed(UdpProtocol.areYouThere(1, 1)))
        assertFalse(UdpProtocol.isWellFormed(byteArrayOf(0x20, 0, 0, 0, 3, 0, 0, 0)))
        assertFalse(UdpProtocol.isWellFormed(ByteArray(0)))
    }

    @Test
    fun `civ address falls back to ic705 default`() {
        assertEquals(0xA4, UdpProtocol.civAddress(ByteArray(0)))
        val p = ByteArray(0xA0)
        UdpProtocol.writeLe32(p, 0, 0xA0)
        p[0x94] = 0xB4.toByte()
        assertEquals(0xB4, UdpProtocol.civAddress(p))
    }

    @Test
    fun `passcode output is 16 bytes and deterministic`() {
        val a = PassCode.encode("secret")
        val b = PassCode.encode("secret")
        assertEquals(16, a.size)
        assertContentEquals(a, b)
        assertFalse(a.all { it == 0.toByte() })
        assertEquals(0, PassCode.encode("").count { it != 0.toByte() })
    }

    @Test
    fun `real radio ping with zero length field is accepted`() {
        val raw = UdpProtocol.ping(seq = 42, localId = 10, remoteId = 20, timestampMs = 9999)
        // 真机 IC-705 实测 PING 包头 len 字段为 0x00000000
        UdpProtocol.writeLe32(raw, 0, 0L)
        assertTrue(UdpProtocol.isPingPacket(raw))
        assertEquals(UdpProtocol.TYPE_PING, UdpProtocol.type(raw))
        val parsed = UdpProtocol.parsePing(raw)
        assertNotNull(parsed)
        assertEquals(42, parsed.seq)
        assertEquals(9999L, parsed.timestamp)
        assertFalse(parsed.isReply)

        val reply = UdpProtocol.pingReply(raw, localId = 20, remoteId = 10)
        val parsedReply = UdpProtocol.parsePing(reply)
        assertNotNull(parsedReply)
        assertTrue(parsedReply.isReply)
        assertEquals(42, parsedReply.seq)
        assertEquals(9999L, parsedReply.timestamp)
    }

    @Test
    fun `withSequence copies and patches le16 seq`() {
        val orig = UdpProtocol.openCloseCiv(true, 1, 2, 0)
        val tracked = UdpProtocol.withSequence(orig, 0x0102)
        assertEquals(0, UdpProtocol.sequence(orig))
        assertEquals(0x0102, UdpProtocol.sequence(tracked))
    }

    @Test
    fun `parseRetransmitRequests supports 16B and extended packets`() {
        val single = UdpProtocol.control(UdpProtocol.TYPE_RETRANSMIT, seq = 7, localId = 1, remoteId = 2)
        assertEquals(listOf(7), UdpProtocol.parseRetransmitRequests(single))

        val multi = ByteArray(0x14)
        UdpProtocol.writeLe32(multi, 0, 0x14)
        UdpProtocol.writeLe16(multi, 4, UdpProtocol.TYPE_RETRANSMIT)
        UdpProtocol.writeLe16(multi, 0x10, 3)
        UdpProtocol.writeLe16(multi, 0x12, 4)
        assertEquals(listOf(3, 4), UdpProtocol.parseRetransmitRequests(multi))
    }

    @Test
    fun `connInfoReply copies bytes 32 to 63 verbatim from rig packet`() {
        val rig = ByteArray(UdpProtocol.CONNINFO_SIZE)
        UdpProtocol.writeLe32(rig, 0, UdpProtocol.CONNINFO_SIZE.toLong())
        for (i in 32 until 64) rig[i] = (i and 0xFF).toByte()
        val reply = UdpProtocol.connInfoReply(
            rig,
            UdpProtocol.ConnInfo(
                localId = 1, remoteId = 2, innerSeq = 5, localToken = 10, rigToken = 20,
                mac = ByteArray(6), rigName = "IC-705", user = "ic705", civPort = 5000, audioPort = 5001
            )
        )
        assertContentEquals(rig.copyOfRange(32, 64), reply.copyOfRange(32, 64))
    }

    @Test
    fun `token remove puts 0x01 at offset 21`() {
        val pkt = UdpProtocol.token(
            type = UdpProtocol.TOKEN_REMOVE,
            localId = 0x11223344L,
            remoteId = 0x55667788L,
            innerSeq = 9,
            localToken = 0x1234,
            rigToken = 0xAABBCCDDL
        )
        assertEquals(UdpProtocol.TOKEN_SIZE, pkt.size)
        assertEquals(0x01, pkt.u(20))
        assertEquals(0x01, pkt.u(21))
        assertEquals(9, UdpProtocol.readBe16(pkt, 22))
        assertEquals(0x1234, UdpProtocol.readBe16(pkt, 26))
        assertEquals(0xAABBCCDDL, UdpProtocol.readBe32(pkt, 28))
    }
}
