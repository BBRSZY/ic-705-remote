package com.ic705.protocol.udp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * 跨语言黄金包：这里的每一串十六进制都由 `tools/mock_ic705/gen_golden.py`
 * （独立的 Python 实现，逐字节对照 reference/icom-udp-example 源码写成）生成。
 *
 * 目的不是重复单测，而是抓“两套独立实现开始不一致”这件事——字节序写反这类
 * 错误在单侧往返测试里永远是绿的（自己编、自己解当然对得上），只有对着另一套
 * 实现比对才会暴露。
 *
 * 重新生成：`python tools/mock_ic705/gen_golden.py`
 */
class WireGoldenTest {

    private val localId = 0x11223344L
    private val remoteId = 0x55667788L
    private val rigToken = 0x0A0B0C0DL

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun loginMatchesGolden() {
        val packet = UdpProtocol.login(
            UdpProtocol.LoginRequest(
                localId = localId,
                remoteId = remoteId,
                innerSeq = 9,
                localToken = 0x1234,
                rigToken = rigToken,
                user = "user",
                password = "pass",
                appName = "IC705Android"
            )
        )
        assertEquals(
            "800000000000000044332211887766550000007001000009000012340a0b0c0d" +
                "0000000000000000000000000000000000000000000000000000000000000000" +
                "5c22555c000000000000000000000000282b5c44000000000000000000000000" +
                "4943373035416e64726f69640000000000000000000000000000000000000000",
            packet.hex()
        )
    }

    @Test
    fun tokenConfirmMatchesGolden() {
        val packet = UdpProtocol.token(UdpProtocol.TOKEN_CONFIRM, localId, remoteId, 3, 0x1234, rigToken)
        assertEquals(
            "400000000000000044332211887766550000003001020003000012340a0b0c0d" +
                "0000000000000000000000000000000000000000000000000000000000000000",
            packet.hex()
        )
    }

    @Test
    fun connInfoMatchesGolden() {
        val packet = UdpProtocol.connInfo(
            UdpProtocol.ConnInfo(
                localId = localId,
                remoteId = remoteId,
                innerSeq = 1,
                localToken = 0x1234,
                rigToken = rigToken,
                mac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55),
                rigName = "phone",
                user = "user",
                civPort = 50001,
                audioPort = 50002
            )
        )
        assertEquals(0x90, packet.size)
        assertEquals(
            "900000000000000044332211887766550000008001030001000012340a0b0c0d" +
                "0000000000001080001122334455000000000000000000000000000000000000" +
                "70686f6e65000000000000000000000000000000000000000000000000000000" +
                "5c22555c0000000000000000000000000101040400002ee000002ee00000c351" +
                "0000c352000000f00100000000000000",
            packet.hex()
        )
    }

    @Test
    fun statusGoldenParses() {
        val golden =
            "5000000000000000443322118877665500000000000000000000000000000000" +
                "0000000000000000000000000000000000000000000000000000000000000000" +
                "0100c3510000c3520000000000000000"
        val packet = golden.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val status = UdpProtocol.parseStatus(packet)!!
        assertEquals(0L, status.error)
        assertEquals(1, status.busy)
        assertEquals(50001, status.civPort)
        assertEquals(50002, status.audioPort)
    }

    @Test
    fun wrapCivMatchesGolden() {
        val civ = byteArrayOf(
            0xFE.toByte(), 0xFE.toByte(), 0xA4.toByte(), 0xE0.toByte(),
            0x05, 0x00, 0x40, 0x07, 0x14, 0x00, 0xFD.toByte()
        )
        val packet = UdpProtocol.wrapCiv(civ, localId, remoteId, 0xBEEF)
        assertEquals(
            "20000000000000004433221188776655c10b00beeffefea4e0050040071400fd",
            packet.hex()
        )
        assertContentEquals(civ, UdpProtocol.parseCiv(packet)!!.civ)
    }

    @Test
    fun audioMatchesGolden() {
        val pcm = ByteArray(16) { it.toByte() }
        val packet = UdpProtocol.audio(pcm, 3, localId, remoteId)
        assertEquals(
            "280000000000030044332211887766550080000300000010000102030405060708090a0b0c0d0e0f",
            packet.hex()
        )
        assertContentEquals(pcm, UdpProtocol.parseAudio(packet)!!)
    }

    @Test
    fun openCloseCivMatchesGolden() {
        assertEquals(
            "16000000000000004433221188776655c00100000404",
            UdpProtocol.openCloseCiv(true, localId, remoteId, 4).hex()
        )
        assertEquals(
            "16000000000000004433221188776655c00100000500",
            UdpProtocol.openCloseCiv(false, localId, remoteId, 5).hex()
        )
    }

    @Test
    fun passCodeMatchesGolden() {
        assertEquals(
            "282b5c44000000000000000000000000",
            PassCode.encode("pass").hex()
        )
    }
}
