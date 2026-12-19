package com.ic705.protocol.udp

/**
 * RS-BA1 / IC-705 WLAN UDP 包编解码（纯 Kotlin，无 Android 依赖）。
 *
 * 每个字段的偏移都来自 reference/icom-udp-example/icom_protocol.hpp，并已写进
 * docs/icom_udp_protocol.md。注意三个最容易写错的字节序：
 *  - 包头里的长度/类型/seq/id 全是 **小端**；
 *  - 登录包里的 0x70 魔数与 innerSeq/localToken/rigToken 是 **大端**；
 *  - CI-V 封装里 civLen 是 **小端**、civSeq 是 **大端**；
 *  - 音频包 pcmLen 是 **大端**（参考实现用 readBe16(d, 0x16)）。
 */
object UdpProtocol {

    const val CONTROL_SIZE = 0x10
    const val PING_SIZE = 0x15
    const val OPEN_CLOSE_SIZE = 0x16
    const val TOKEN_SIZE = 0x40
    const val STATUS_SIZE = 0x50
    const val LOGIN_RESPONSE_SIZE = 0x60
    const val LOGIN_SIZE = 0x80
    const val CONNINFO_SIZE = 0x90
    const val AUDIO_HEAD_SIZE = 0x18
    const val TX_BUFFER_SIZE = 0xF0
    const val AUDIO_SAMPLE_RATE = 12000
    const val LPCM_16BIT = 0x04

    const val TYPE_NULL = 0x00
    const val TYPE_RETRANSMIT = 0x01
    const val TYPE_ARE_YOU_THERE = 0x03
    const val TYPE_I_AM_HERE = 0x04
    const val TYPE_DISCONNECT = 0x05

    /** ARE_YOU_READY 与 I_AM_READY 在线上是同一个值，靠方向区分。 */
    const val TYPE_READY = 0x06
    const val TYPE_PING = 0x07

    const val TOKEN_REMOVE = 0x01
    const val TOKEN_CONFIRM = 0x02
    const val TOKEN_RENEWAL = 0x05

    // ---------- 小工具 ----------

    internal fun writeLe32(buf: ByteArray, off: Int, v: Long) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    internal fun writeLe16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    internal fun writeBe32(buf: ByteArray, off: Int, v: Long) {
        buf[off] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 3] = (v and 0xFF).toByte()
    }

    internal fun writeBe16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 1] = (v and 0xFF).toByte()
    }

    internal fun readLe32(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFF) or
            ((buf[off + 1].toLong() and 0xFF) shl 8) or
            ((buf[off + 2].toLong() and 0xFF) shl 16) or
            ((buf[off + 3].toLong() and 0xFF) shl 24)

    internal fun readLe16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    internal fun readBe32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    internal fun readBe16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    /**
     * 校验包：长度字段必须等于实际长度。不等说明截断/粘包，必须整包丢弃——
     * 拿一个长度自相矛盾的包去解析字段，比丢包危险得多。
     */
    fun isWellFormed(packet: ByteArray): Boolean {
        if (packet.size < 4) return false
        return readLe32(packet, 0) == packet.size.toLong()
    }

    /**
     * 真机 IC-705 发出的 21 字节 PING 包长度字段实测为 0x00000000（而非 0x15），
     * 参考实现 icom_protocol.hpp:80 也只按 len==0x15 && type==0x07 判定。
     */
    fun isPingPacket(packet: ByteArray): Boolean {
        if (packet.size != PING_SIZE) return false
        if (readLe16(packet, 4) != TYPE_PING) return false
        val lenField = readLe32(packet, 0)
        return lenField == PING_SIZE.toLong() || lenField == 0L
    }

    /** 包头类型；包非法或 < 6 字节返回 null。真机 PING 包允许长度字段为 0。 */
    fun type(packet: ByteArray): Int? {
        if (isPingPacket(packet)) return TYPE_PING
        if (!isWellFormed(packet) || packet.size < 6) return null
        return readLe16(packet, 4)
    }

    /** 复制一份包并写入小端 16 位 seq（偏移 6），用于受追踪发送（sendTracked）。 */
    fun withSequence(packet: ByteArray, seq: Int): ByteArray {
        require(packet.size >= 8) { "packet too short for sequence: ${packet.size}" }
        val copy = packet.copyOf()
        writeLe16(copy, 6, seq and 0xFFFF)
        return copy
    }

    /**
     * 解析电台发来的 0x01 RETRANSMIT 请求（参考 main.cpp:87-104）：
     * - 16 字节形式：请求重发偏移 6 的单个小端 seq；
     * - >16 字节形式：从偏移 0x10 起每 2 字节一个小端 seq。
     */
    fun parseRetransmitRequests(packet: ByteArray): List<Int> {
        if (type(packet) != TYPE_RETRANSMIT) return emptyList()
        if (packet.size == CONTROL_SIZE) {
            return listOf(readLe16(packet, 6))
        }
        if (packet.size > CONTROL_SIZE) {
            val out = ArrayList<Int>((packet.size - CONTROL_SIZE) / 2)
            var i = CONTROL_SIZE
            while (i + 1 < packet.size) {
                out.add(readLe16(packet, i))
                i += 2
            }
            return out
        }
        return emptyList()
    }

    fun sequence(packet: ByteArray): Int? {
        if (!isWellFormed(packet) || packet.size < 8) return null
        return readLe16(packet, 6)
    }

    fun sentId(packet: ByteArray): Long? {
        if (!isWellFormed(packet) || packet.size < 12) return null
        return readLe32(packet, 8)
    }

    fun recvId(packet: ByteArray): Long? {
        if (!isWellFormed(packet) || packet.size < 16) return null
        return readLe32(packet, 12)
    }

    // ---------- 控制包 ----------

    fun control(type: Int, seq: Int, localId: Long, remoteId: Long): ByteArray {
        val p = ByteArray(CONTROL_SIZE)
        writeLe32(p, 0, CONTROL_SIZE.toLong())
        writeLe16(p, 4, type)
        writeLe16(p, 6, seq)
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        return p
    }

    fun areYouThere(seq: Int, localId: Long) = control(TYPE_ARE_YOU_THERE, seq, localId, 0)

    fun disconnect(seq: Int, localId: Long, remoteId: Long) =
        control(TYPE_DISCONNECT, seq, localId, remoteId)

    // ---------- PING ----------

    data class Ping(
        val seq: Int,
        val localId: Long,
        val remoteId: Long,
        val isReply: Boolean,
        val timestamp: Long
    )

    fun ping(seq: Int, localId: Long, remoteId: Long, timestampMs: Long): ByteArray {
        val p = ByteArray(PING_SIZE)
        writeLe32(p, 0, PING_SIZE.toLong())
        writeLe16(p, 4, TYPE_PING)
        writeLe16(p, 6, seq)
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        p[0x10] = 0x00
        writeLe32(p, 0x11, timestampMs)
        return p
    }

    /** 回复必须原样带回请求的 seq 与时间戳，否则对端无法计算 RTT。 */
    fun pingReply(request: ByteArray, localId: Long, remoteId: Long): ByteArray {
        require(isPingPacket(request)) {
            "not a ping packet"
        }
        val p = ByteArray(PING_SIZE)
        writeLe32(p, 0, PING_SIZE.toLong())
        writeLe16(p, 4, TYPE_PING)
        writeLe16(p, 6, readLe16(request, 6))
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        p[0x10] = 0x01
        p[0x11] = request[0x11]
        p[0x12] = request[0x12]
        p[0x13] = request[0x13]
        p[0x14] = request[0x14]
        return p
    }

    fun parsePing(packet: ByteArray): Ping? {
        if (!isPingPacket(packet)) return null
        return Ping(
            seq = readLe16(packet, 6),
            localId = readLe32(packet, 8),
            remoteId = readLe32(packet, 12),
            isReply = (packet[0x10].toInt() and 0xFF) == 0x01,
            timestamp = readLe32(packet, 0x11)
        )
    }

    // ---------- 登录 / Token ----------

    data class LoginRequest(
        val localId: Long,
        val remoteId: Long,
        val innerSeq: Int,
        val localToken: Int,
        val rigToken: Long,
        val user: String,
        val password: String,
        val appName: String
    )

    fun login(request: LoginRequest): ByteArray {
        val p = ByteArray(LOGIN_SIZE)
        writeLe32(p, 0, LOGIN_SIZE.toLong())
        writeLe32(p, 8, request.localId)
        writeLe32(p, 12, request.remoteId)
        writeBe16(p, 18, LOGIN_SIZE - 0x10) // 固定 0x70
        p[20] = 0x01
        p[21] = 0x00
        writeBe16(p, 22, request.innerSeq)
        writeBe16(p, 26, request.localToken)
        writeBe32(p, 28, request.rigToken)
        PassCode.encode(request.user).copyInto(p, 64)
        PassCode.encode(request.password).copyInto(p, 80)
        val name = request.appName.toByteArray(Charsets.US_ASCII)
        name.copyInto(p, 96, 0, minOf(name.size, 16))
        return p
    }

    data class LoginResponse(val error: Long, val rigToken: Long)

    fun parseLoginResponse(packet: ByteArray): LoginResponse? {
        if (!isWellFormed(packet) || packet.size < LOGIN_RESPONSE_SIZE) return null
        if (type(packet) != TYPE_NULL) return null
        return LoginResponse(
            error = readBe32(packet, 0x30),
            rigToken = readBe32(packet, 0x1C)
        )
    }

    fun token(
        type: Int,
        localId: Long,
        remoteId: Long,
        innerSeq: Int,
        localToken: Int,
        rigToken: Long
    ): ByteArray {
        require(type == TOKEN_REMOVE || type == TOKEN_CONFIRM || type == TOKEN_RENEWAL) {
            "bad token type: $type"
        }
        val p = ByteArray(TOKEN_SIZE)
        writeLe32(p, 0, TOKEN_SIZE.toLong())
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        writeBe16(p, 18, TOKEN_SIZE - 0x10)
        p[20] = 0x01
        p[21] = type.toByte()
        writeBe16(p, 22, innerSeq)
        writeBe16(p, 26, localToken)
        writeBe32(p, 28, rigToken)
        return p
    }

    // ---------- ConnInfo ----------

    data class ConnInfo(
        val localId: Long,
        val remoteId: Long,
        val innerSeq: Int,
        val localToken: Int,
        val rigToken: Long,
        val mac: ByteArray,
        val rigName: String,
        val user: String,
        val civPort: Int,
        val audioPort: Int
    )

    fun connInfo(info: ConnInfo): ByteArray {
        require(info.mac.size == 6) { "MAC must be 6 bytes" }
        val p = ByteArray(CONNINFO_SIZE)
        writeLe32(p, 0, CONNINFO_SIZE.toLong())
        writeLe32(p, 8, info.localId)
        writeLe32(p, 12, info.remoteId)
        writeBe16(p, 18, CONNINFO_SIZE - 0x10)
        p[20] = 0x01
        p[21] = 0x03
        writeBe16(p, 22, info.innerSeq)
        writeBe16(p, 26, info.localToken)
        writeBe32(p, 28, info.rigToken)
        p[0x26] = 0x10
        p[0x27] = 0x80.toByte()
        info.mac.copyInto(p, 0x28)
        val name = info.rigName.toByteArray(Charsets.US_ASCII)
        name.copyInto(p, 64, 0, minOf(name.size, 32))
        PassCode.encode(info.user).copyInto(p, 96)
        p[0x70] = 0x01
        p[0x71] = 0x01
        p[0x72] = LPCM_16BIT.toByte()
        p[0x73] = LPCM_16BIT.toByte()
        writeBe32(p, 0x74, AUDIO_SAMPLE_RATE.toLong())
        writeBe32(p, 0x78, AUDIO_SAMPLE_RATE.toLong())
        writeBe32(p, 0x7C, info.civPort.toLong())
        writeBe32(p, 0x80, info.audioPort.toLong())
        writeBe32(p, 0x84, TX_BUFFER_SIZE.toLong())
        p[0x88] = 0x01
        return p
    }

    /**
     * 针对电台下发的 0x90 ConnInfo 构造回复（参考 icom_protocol.hpp:224-253）：
     * 字节 32..63 原样复制电台包（含电台 GUID/MAC 标识），其余与 [connInfo] 相同。
     */
    fun connInfoReply(rigPacket: ByteArray, info: ConnInfo): ByteArray {
        require(rigPacket.size >= 64) { "rig conninfo packet too short: ${rigPacket.size}" }
        val p = connInfo(info)
        rigPacket.copyInto(p, destinationOffset = 32, startIndex = 32, endIndex = 64)
        return p
    }

    data class ConnInfoReply(val busy: Int, val rigName: String)

    fun parseConnInfo(packet: ByteArray): ConnInfoReply? {
        if (!isWellFormed(packet) || packet.size < CONNINFO_SIZE) return null
        val name = packet.copyOfRange(64, 96)
        val end = name.indexOf(0).let { if (it < 0) name.size else it }
        return ConnInfoReply(
            busy = packet[0x60].toInt() and 0xFF,
            rigName = String(name, 0, end, Charsets.US_ASCII)
        )
    }

    // ---------- Status ----------

    data class Status(val error: Long, val busy: Int, val civPort: Int, val audioPort: Int)

    fun parseStatus(packet: ByteArray): Status? {
        if (!isWellFormed(packet) || packet.size < STATUS_SIZE) return null
        return Status(
            error = readBe32(packet, 0x30),
            busy = packet[0x40].toInt() and 0xFF,
            civPort = readBe16(packet, 0x42),
            audioPort = readBe16(packet, 0x46)
        )
    }

    // ---------- CI-V 封装 ----------

    fun wrapCiv(civ: ByteArray, localId: Long, remoteId: Long, civSeq: Int): ByteArray {
        val p = ByteArray(0x15 + civ.size)
        writeLe32(p, 0, p.size.toLong())
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        p[0x10] = 0xC1.toByte()
        writeLe16(p, 0x11, civ.size)
        writeBe16(p, 0x13, civSeq)
        civ.copyInto(p, 0x15)
        return p
    }

    fun openCloseCiv(open: Boolean, localId: Long, remoteId: Long, civSeq: Int): ByteArray {
        val p = ByteArray(OPEN_CLOSE_SIZE)
        writeLe32(p, 0, OPEN_CLOSE_SIZE.toLong())
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        p[0x10] = 0xC0.toByte()
        writeLe16(p, 0x11, 1)
        writeBe16(p, 0x13, civSeq)
        p[0x15] = if (open) 0x04 else 0x00
        return p
    }

    data class CivPayload(val civSeq: Int, val civ: ByteArray)

    /** 判定并解出 CI-V 载荷；不是 CI-V 包返回 null。 */
    fun parseCiv(packet: ByteArray): CivPayload? {
        if (!isWellFormed(packet) || packet.size <= 0x15) return null
        if ((packet[0x10].toInt() and 0xFF) != 0xC1) return null
        if (type(packet) == TYPE_RETRANSMIT) return null
        val civLen = readLe16(packet, 0x11)
        if (packet.size - 0x15 != civLen) return null
        return CivPayload(
            civSeq = readBe16(packet, 0x13),
            civ = packet.copyOfRange(0x15, packet.size)
        )
    }

    // ---------- 音频 ----------

    fun audio(pcm: ByteArray, seq: Int, localId: Long, remoteId: Long): ByteArray {
        val p = ByteArray(AUDIO_HEAD_SIZE + pcm.size)
        writeLe32(p, 0, p.size.toLong())
        writeLe32(p, 8, localId)
        writeLe32(p, 12, remoteId)
        writeLe16(p, 6, seq)
        // 真机 IC-705 音频头实测：[0x10..0x11] 固定为 00 80 标志，[0x12..0x13] 为 BE16 sendseq
        p[0x10] = 0x00
        p[0x11] = 0x80.toByte()
        writeBe16(p, 0x12, seq)
        writeBe16(p, 0x16, pcm.size)
        pcm.copyInto(p, AUDIO_HEAD_SIZE)
        return p
    }

    /**
     * 判定音频包：长度字段对得上，且 `len - 0x18 == BE16@0x16`。
     * 参考实现只靠这一条判定，因为音频包没有独立 type 值。
     */
    fun parseAudio(packet: ByteArray): ByteArray? {
        if (!isWellFormed(packet) || packet.size < AUDIO_HEAD_SIZE) return null
        val pcmLen = readBe16(packet, 0x16)
        if (packet.size - AUDIO_HEAD_SIZE != pcmLen) return null
        return packet.copyOfRange(AUDIO_HEAD_SIZE, packet.size)
    }

    // ---------- 能力包 ----------

    /**
     * 0xA8 能力包里的 CI-V 地址：offset 0x42 + 0x52 = 0x94。
     * 参考示例按这个固定偏移取，取不到就退回 IC-705 默认 0xA4。
     */
    fun civAddress(packet: ByteArray): Int {
        if (isWellFormed(packet) && packet.size > 0x94) return packet[0x94].toInt() and 0xFF
        return 0xA4
    }
}
