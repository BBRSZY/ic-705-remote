"""IC-705 WLAN UDP / CI-V 线格式的 Python 参考实现。

与 android-app/core-protocol 的 Kotlin 实现逐字节对齐，用于虚拟电台自测。
所有偏移来自 docs/icom_udp_protocol.md 与 docs/civ_commands.md。
"""

from __future__ import annotations

import struct

CTRL = 0x10
PING = 0x15
OPEN_CLOSE = 0x16
TOKEN = 0x40
STATUS = 0x50
LOGIN_RESPONSE = 0x60
LOGIN = 0x80
CONNINFO = 0x90
AUDIO_HEAD = 0x18

TYPE_RETRANSMIT = 0x01
TYPE_ARE_YOU_THERE = 0x03
TYPE_I_AM_HERE = 0x04
TYPE_DISCONNECT = 0x05
TYPE_READY = 0x06
TYPE_PING = 0x07

ADDR_IC705 = 0xA4
ADDR_CONTROLLER = 0xE0

SAMPLE_RATE = 12000
SCOPE_POINTS = 475
SCOPE_MAX_AMPLITUDE = 160


def bcd_freq(hz: int, nbytes: int = 5) -> bytes:
    out = bytearray(nbytes)
    remaining = hz
    for i in range(nbytes):
        lo = remaining % 10
        remaining //= 10
        hi = remaining % 10
        remaining //= 10
        out[i] = (hi << 4) | lo
    if remaining:
        raise ValueError(f"frequency {hz} does not fit")
    return bytes(out)


def bcd_freq_decode(data: bytes, off: int = 0, n: int = 5) -> int:
    value = 0
    mult = 1
    for i in range(n):
        b = data[off + i]
        hi, lo = (b >> 4) & 0xF, b & 0xF
        if hi > 9 or lo > 9:
            raise ValueError("bad bcd nibble")
        value += lo * mult + hi * mult * 10
        mult *= 100
    return value


def bcd_level(value: int) -> bytes:
    """0..255 -> 02 55 形式的两字节大端 BCD（四位十进制）。"""
    if not 0 <= value <= 255:
        raise ValueError(f"level out of range: {value}")
    return bytes([
        (((value // 1000) % 10) << 4) | ((value // 100) % 10),
        (((value // 10) % 10) << 4) | (value % 10),
    ])


def bcd_level_decode(data: bytes, off: int = 0) -> int:
    hi, lo = data[off], data[off + 1]
    for b in (hi, lo):
        if (b >> 4) > 9 or (b & 0xF) > 9:
            raise ValueError("bad bcd nibble")
    hi_value = (hi >> 4) * 10 + (hi & 0xF)   # 千位/百位
    lo_value = (lo >> 4) * 10 + (lo & 0xF)   # 十位/个位
    return hi_value * 100 + lo_value


def bcd_byte(value: int) -> int:
    if not 0 <= value <= 99:
        raise ValueError(f"bcd byte out of range: {value}")
    return ((value // 10) << 4) | (value % 10)


def bcd_byte_decode(b: int) -> int:
    if (b >> 4) > 9 or (b & 0xF) > 9:
        raise ValueError("bad bcd nibble")
    return (b >> 4) * 10 + (b & 0xF)


_PASSCODE = [
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    71, 93, 76, 66, 102, 32, 35, 70, 78, 87, 69, 61, 103, 118, 96, 65, 98, 57,
    89, 45, 104, 126, 124, 101, 125, 73, 41, 114, 115, 120, 33, 110, 90, 94, 74, 62,
    113, 44, 42, 84, 60, 58, 99, 79, 67, 117, 39, 121, 91, 53, 112, 72, 107, 86,
    111, 52, 50, 108, 48, 97, 109, 123, 47, 75, 100, 56, 43, 46, 80, 64, 63, 85,
    51, 55, 37, 119, 36, 38, 116, 106, 40, 83, 77, 105, 34, 92, 68, 49, 54, 88,
    59, 122, 81, 95, 82,
]


def passcode(value: str) -> bytes:
    out = bytearray(16)
    for i, ch in enumerate(value[:16]):
        p = (ord(ch) + i) & 0xFF
        if p > 126:
            p = 32 + p % 127
        out[i] = _PASSCODE[p] if p < len(_PASSCODE) else 0
    return bytes(out)


def header(length: int, ptype: int, seq: int, local_id: int, remote_id: int) -> bytearray:
    p = bytearray(length)
    struct.pack_into("<IHHII", p, 0, length, ptype, seq, local_id, remote_id)
    return p


def are_you_there(seq: int, local_id: int) -> bytes:
    return bytes(header(CTRL, TYPE_ARE_YOU_THERE, seq, local_id, 0))


def ready(seq: int, local_id: int, remote_id: int) -> bytes:
    return bytes(header(CTRL, TYPE_READY, seq, local_id, remote_id))


def disconnect(seq: int, local_id: int, remote_id: int) -> bytes:
    return bytes(header(CTRL, TYPE_DISCONNECT, seq, local_id, remote_id))


def ping(seq: int, local_id: int, remote_id: int, timestamp: int) -> bytes:
    p = header(PING, TYPE_PING, seq, local_id, remote_id)
    p[0x10] = 0x00
    struct.pack_into("<I", p, 0x11, timestamp)
    return bytes(p)


def ping_reply(request: bytes, local_id: int, remote_id: int) -> bytes:
    p = header(PING, TYPE_PING, struct.unpack_from("<H", request, 6)[0], local_id, remote_id)
    p[0x10] = 0x01
    p[0x11:0x15] = request[0x11:0x15]
    return bytes(p)


def login(local_id: int, remote_id: int, inner_seq: int, local_token: int,
          rig_token: int, user: str, password: str, app_name: str) -> bytes:
    p = header(LOGIN, 0, 0, local_id, remote_id)
    struct.pack_into(">H", p, 18, LOGIN - 0x10)
    p[20] = 0x01
    p[21] = 0x00
    struct.pack_into(">H", p, 22, inner_seq)
    struct.pack_into(">H", p, 26, local_token)
    struct.pack_into(">I", p, 28, rig_token)
    p[64:80] = passcode(user)
    p[80:96] = passcode(password)
    name = app_name.encode("ascii")[:16]
    p[96:96 + len(name)] = name
    return bytes(p)


def login_response(local_id: int, remote_id: int, error: int, rig_token: int) -> bytes:
    p = header(LOGIN_RESPONSE, 0, 0, local_id, remote_id)
    struct.pack_into(">I", p, 0x30, error)
    struct.pack_into(">I", p, 0x1C, rig_token)
    return bytes(p)


def token(ptype: int, local_id: int, remote_id: int, inner_seq: int,
          local_token: int, rig_token: int) -> bytes:
    p = header(TOKEN, 0, 0, local_id, remote_id)
    struct.pack_into(">H", p, 18, TOKEN - 0x10)
    p[20] = 0x01
    p[21] = ptype
    struct.pack_into(">H", p, 22, inner_seq)
    struct.pack_into(">H", p, 26, local_token)
    struct.pack_into(">I", p, 28, rig_token)
    return bytes(p)


def conninfo(local_id: int, remote_id: int, inner_seq: int, local_token: int,
             rig_token: int, mac: bytes, rig_name: str, user: str,
             civ_port: int, audio_port: int) -> bytes:
    p = header(CONNINFO, 0, 0, local_id, remote_id)
    struct.pack_into(">H", p, 18, CONNINFO - 0x10)
    p[20] = 0x01
    p[21] = 0x03
    struct.pack_into(">H", p, 22, inner_seq)
    struct.pack_into(">H", p, 26, local_token)
    struct.pack_into(">I", p, 28, rig_token)
    p[0x26] = 0x10
    p[0x27] = 0x80
    p[0x28:0x2E] = mac
    name = rig_name.encode("ascii")[:32]
    p[64:64 + len(name)] = name
    p[96:112] = passcode(user)
    p[0x70] = 0x01
    p[0x71] = 0x01
    p[0x72] = 0x04
    p[0x73] = 0x04
    struct.pack_into(">I", p, 0x74, SAMPLE_RATE)
    struct.pack_into(">I", p, 0x78, SAMPLE_RATE)
    struct.pack_into(">I", p, 0x7C, civ_port)
    struct.pack_into(">I", p, 0x80, audio_port)
    struct.pack_into(">I", p, 0x84, 0xF0)
    p[0x88] = 0x01
    return bytes(p)


def rig_conninfo(local_id: int, remote_id: int, inner_seq: int, local_token: int,
                 rig_token: int, mac: bytes, rig_name: str, busy: int,
                 civ_port: int, audio_port: int) -> bytes:
    """电台 -> 客户端 的 ConnInfo（与客户端发的布局**不同**）。

    依据 reference/icom-udp-example/main.cpp:330-337：
      bool busy = buf[0x60] != 0;
      memcpy(rigMac, buf.data() + 0x2a, 6);
      memcpy(nameBuf, buf.data() + 0x40, 32);
    即电台包里 MAC 在 0x2a、电台名在 0x40、busy 在 0x60；而客户端发的包里
    MAC 在 0x28、名称在 64、用户名 passcode 在 96。**两种包不能共用一个构造函数**。
    """
    p = header(CONNINFO, 0, 0, local_id, remote_id)
    struct.pack_into(">H", p, 18, CONNINFO - 0x10)
    p[20] = 0x01
    p[21] = 0x03
    struct.pack_into(">H", p, 22, inner_seq)
    struct.pack_into(">H", p, 26, local_token)
    struct.pack_into(">I", p, 28, rig_token)
    p[0x26] = 0x10
    p[0x27] = 0x80
    p[0x2A:0x30] = mac
    name = rig_name.encode("ascii")[:32]
    p[0x40:0x40 + len(name)] = name
    p[0x60] = busy & 0xFF
    p[0x70] = 0x01
    p[0x71] = 0x01
    p[0x72] = 0x04
    p[0x73] = 0x04
    struct.pack_into(">I", p, 0x74, SAMPLE_RATE)
    struct.pack_into(">I", p, 0x78, SAMPLE_RATE)
    struct.pack_into(">I", p, 0x7C, civ_port)
    struct.pack_into(">I", p, 0x80, audio_port)
    struct.pack_into(">I", p, 0x84, 0xF0)
    p[0x88] = 0x01
    return bytes(p)


def status(local_id: int, remote_id: int, error: int, busy: int,
           civ_port: int, audio_port: int) -> bytes:
    p = header(STATUS, 0, 0, local_id, remote_id)
    struct.pack_into(">I", p, 0x30, error)
    p[0x40] = busy
    struct.pack_into(">H", p, 0x42, civ_port)
    struct.pack_into(">H", p, 0x46, audio_port)
    return bytes(p)


def wrap_civ(civ: bytes, local_id: int, remote_id: int, civ_seq: int) -> bytes:
    p = bytearray(0x15 + len(civ))
    struct.pack_into("<IHHII", p, 0, len(p), 0, 0, local_id, remote_id)
    p[0x10] = 0xC1
    struct.pack_into("<H", p, 0x11, len(civ))
    struct.pack_into(">H", p, 0x13, civ_seq)
    p[0x15:] = civ
    return bytes(p)


def open_close_civ(open_: bool, local_id: int, remote_id: int, civ_seq: int) -> bytes:
    p = bytearray(OPEN_CLOSE)
    struct.pack_into("<IHHII", p, 0, len(p), 0, 0, local_id, remote_id)
    p[0x10] = 0xC0
    struct.pack_into("<H", p, 0x11, 1)
    struct.pack_into(">H", p, 0x13, civ_seq)
    p[0x15] = 0x04 if open_ else 0x00
    return bytes(p)


def audio(pcm: bytes, seq: int, local_id: int, remote_id: int) -> bytes:
    p = bytearray(AUDIO_HEAD + len(pcm))
    struct.pack_into("<IHHII", p, 0, len(p), 0, seq, local_id, remote_id)
    p[0x10] = 0x00
    p[0x11] = 0x80
    struct.pack_into(">H", p, 0x12, seq)
    struct.pack_into(">H", p, 0x16, len(pcm))
    p[AUDIO_HEAD:] = pcm
    return bytes(p)


def parse_audio(packet: bytes) -> bytes | None:
    if len(packet) < AUDIO_HEAD:
        return None
    if struct.unpack_from("<I", packet, 0)[0] != len(packet):
        return None
    if len(packet) - AUDIO_HEAD != struct.unpack_from(">H", packet, 0x16)[0]:
        return None
    return packet[AUDIO_HEAD:]


def parse_civ(packet: bytes) -> bytes | None:
    if len(packet) <= 0x15 or packet[0x10] != 0xC1:
        return None
    if struct.unpack_from("<I", packet, 0)[0] != len(packet):
        return None
    if struct.unpack_from("<H", packet, 0x11)[0] != len(packet) - 0x15:
        return None
    return packet[0x15:]


def civ_frame(cmd: int, data: bytes = b"", sub: int | None = None,
              to_: int = ADDR_IC705, from_: int = ADDR_CONTROLLER) -> bytes:
    body = bytearray([0xFE, 0xFE, to_, from_, cmd])
    if sub is not None:
        body.append(sub)
    body += data
    body.append(0xFD)
    return bytes(body)


def parse_civ_stream(data: bytes) -> list[tuple[int, int | None, bytes]]:
    """把一段 CI-V 字节流切成 (cmd, sub, data)。非法半帧直接跳过。"""
    frames = []
    i = 0
    n = len(data)
    while i < n - 1:
        if data[i] == 0xFE and data[i + 1] == 0xFE and i + 4 < n:
            start = i
            j = i + 4  # 跳过 FE FE to from
            end = data.find(b"\xfd", j)
            if end < 0:
                break
            body = data[j:end]
            cmd = body[0]
            sub = None
            rest = body[1:]
            if cmd in (0x14, 0x15, 0x16, 0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x21, 0x25, 0x26, 0x27) and rest:
                sub = rest[0]
                rest = rest[1:]
            frames.append((cmd, sub, bytes(rest)))
            i = end + 1
            continue
        i += 1
    return frames


def scope_frame(points: list[int], center_hz: int, half_span_hz: int,
                mode: int = 0x00) -> bytes:
    payload = bytearray()
    payload.append(0x00)
    payload.append(bcd_byte(1))
    payload.append(bcd_byte(1))
    payload.append(bcd_byte(mode))
    payload += bcd_freq(center_hz)
    payload += bcd_freq(half_span_hz)
    payload.append(0x00)
    payload += bytes(max(0, min(SCOPE_MAX_AMPLITUDE, v)) for v in points)
    return civ_frame(0x27, bytes(payload), sub=0x00, to_=ADDR_CONTROLLER, from_=ADDR_IC705)
