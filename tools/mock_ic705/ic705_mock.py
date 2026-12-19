"""虚拟 IC-705：UDP 握手 + CI-V 状态机 + 0x27 频谱推送。

用途：在没有任何真机的情况下，把 core-transport / core-protocol / 后续 UI 的
网络、控制、频谱链路跑通。**它不是协议真相**——协议真相在 docs/ 里，本文件必须
跟着文档改，不能反过来。

运行：
    python tools/mock_ic705/ic705_mock.py            # 默认 0.0.0.0:50000
    python tools/mock_ic705/ic705_mock.py --port 50000 --verbose
"""

from __future__ import annotations

import argparse
import asyncio
import math
import random
import struct
import sys
from dataclasses import dataclass, field

import wire

DEFAULT_PORT = 50000
CIV_PORT = 50001
AUDIO_PORT = 50002


@dataclass
class RadioState:
    frequency: int = 14_074_000
    mode: int = 0x01  # USB
    data_mode: bool = False
    filter_slot: int = 1
    levels: dict[int, int] = field(default_factory=lambda: {
        0x01: 128,  # AF
        0x02: 128,  # RF gain
        0x03: 0,    # SQL
        0x0A: 100,  # RF power
    })
    functions: dict[int, int] = field(default_factory=lambda: {0x02: 0, 0x12: 1})
    attenuator: int = 0
    filter_width: int = 40
    split: bool = False
    duplex: int = 0x00  # 00=Simplex, 11=DUP-, 12=DUP+
    offset_hz: int = 0
    tone_tenths_hz: int = 885
    tsql_tenths_hz: int = 885
    dtcs_code: int = 23
    dtcs_polarity: int = 0x00
    memory_mode: bool = False
    memory_group: int = 0
    memory_channel: int = 1
    vfo_a: bool = True
    transmitting: bool = False
    scope_on: bool = False
    scope_data_out: bool = False
    scope_mode: int = 0x00
    scope_span: int = 200_000
    scope_ref_db: float = 0.0
    civ_address: int = wire.ADDR_IC705


class MockIc705:
    def __init__(self, host: str, port: int, verbose: bool = False,
                 civ_port: int = CIV_PORT, audio_port: int = AUDIO_PORT,
                 audio_loopback: bool = True) -> None:
        self.host = host
        self.port = port
        self.verbose = verbose
        self.civ_port = civ_port
        self.audio_port = audio_port
        self.audio_loopback = audio_loopback
        self.audio_seq = 0
        self.audio_frames_in = 0
        self.audio_frames_out = 0
        self.state = RadioState()
        self.local_id = random.randint(1, 0x7FFF_FFFF)
        self.remote_id = 0
        self.client_control: tuple[str, int] | None = None
        self.client_civ: tuple[str, int] | None = None
        self.client_audio: tuple[str, int] | None = None
        self.rig_token = random.randint(1, 0xFFFF_FFFF)
        self.local_token = 0
        self.civ_seq = 0
        self.scope_task: asyncio.Task | None = None
        self.ping_task: asyncio.Task | None = None
        self.client_ping_replies = 0
        self.last_client_ping = 0.0
        self.silent = False
        self.sweep_count = 0
        self.transport: asyncio.DatagramTransport | None = None

    # ---------- 日志 ----------
    def log(self, msg: str) -> None:
        if self.verbose:
            print(f"[mock] {msg}", flush=True)

    # ---------- 启动 ----------
    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        control = await loop.create_datagram_endpoint(
            lambda: _ControlProtocol(self),
            local_addr=(self.host, self.port),
        )
        civ = await loop.create_datagram_endpoint(
            lambda: _CivProtocol(self),
            local_addr=(self.host, self.civ_port),
        )
        audio = await loop.create_datagram_endpoint(
            lambda: _AudioProtocol(self),
            local_addr=(self.host, self.audio_port),
        )
        self._transports = [control[0], civ[0], audio[0]]
        print(f"mock IC-705 listening control={self.port} civ={self.civ_port} audio={self.audio_port}", flush=True)

    # ---------- 发送工具 ----------
    def send_control(self, packet: bytes) -> None:
        if self.client_control:
            self._transports[0].sendto(packet, self.client_control)

    def send_civ(self, civ_bytes: bytes) -> None:
        if not self.client_civ:
            return
        self.civ_seq = (self.civ_seq + 1) & 0xFFFF
        self._transports[1].sendto(
            wire.wrap_civ(civ_bytes, self.local_id, self.remote_id, self.civ_seq),
            self.client_civ,
        )

    def send_audio(self, pcm: bytes) -> None:
        """把一段 PCM 按 0x18 头打包下发（seq 自增）。"""
        if not self.client_audio:
            return
        self.audio_seq = (self.audio_seq + 1) & 0xFFFF
        self.audio_frames_out += 1
        self._transports[2].sendto(
            wire.audio(pcm, self.audio_seq, self.local_id, self.remote_id), self.client_audio
        )

    # ---------- 控制包分派 ----------
    def handle_control(self, data: bytes, addr: tuple[str, int]) -> None:
        if len(data) < 6 or struct.unpack_from("<I", data, 0)[0] != len(data):
            self.log(f"bad control packet len={len(data)}")
            return
        ptype = struct.unpack_from("<H", data, 4)[0]
        if ptype == wire.TYPE_ARE_YOU_THERE:
            self.client_control = addr
            self.remote_id = struct.unpack_from("<I", data, 8)[0]
            self.log(f"ARE_YOU_THERE from {addr} id={self.remote_id}")
            self.send_control(wire.header(wire.CTRL, wire.TYPE_I_AM_HERE,
                                         struct.unpack_from("<H", data, 6)[0],
                                         self.local_id, self.remote_id))
            return
        if ptype == wire.TYPE_READY:
            self.client_control = addr
            self.log("READY")
            self.send_control(wire.ready(struct.unpack_from("<H", data, 6)[0],
                                         self.local_id, self.remote_id))
            return
        if ptype == wire.TYPE_PING:
            # 0x10 == 0 是请求、== 1 是回复（与真实电台一致）。
            if data[0x10] == 0x01:
                self.client_ping_replies += 1
                self.last_client_ping = asyncio.get_running_loop().time()
                return
            if self.silent:
                self.log("client does not answer PING; stop answering heartbeat")
                return
            self.send_control(wire.ping_reply(data, self.local_id, self.remote_id))
            return
        if ptype == wire.TYPE_DISCONNECT:
            self.log("DISCONNECT")
            return

        if len(data) == wire.LOGIN:
            self.client_control = addr
            self.remote_id = struct.unpack_from("<I", data, 8)[0]
            self.local_token = struct.unpack_from(">H", data, 26)[0]
            user = data[64:80]
            self.log(f"LOGIN user={user.hex()} token={self.local_token:#x}")
            self.send_control(wire.login_response(self.local_id, self.remote_id, 0, self.rig_token))
            return

        if len(data) == wire.TOKEN:
            ptype2 = data[21]
            self.log(f"TOKEN type={ptype2}")
            if ptype2 == 0x05:
                self.rig_token = random.randint(1, 0xFFFF_FFFF)
            self.send_control(wire.token(0x02, self.local_id, self.remote_id, 1,
                                         self.local_token, self.rig_token))
            return

        if len(data) == wire.CONNINFO:
            self.client_control = addr
            rig_name = data[64:96].split(b"\x00")[0].decode("ascii", "replace")
            self.log(f"CONNINFO from client rig={rig_name!r}")
            self.send_control(wire.rig_conninfo(
                self.local_id, self.remote_id, 1, self.local_token, self.rig_token,
                b"\x00\x90\xc7\x11\x22\x33", "IC-705", 0, self.civ_port, self.audio_port,
            ))
            self.send_control(wire.status(self.local_id, self.remote_id, 0, 0,
                                          self.civ_port, self.audio_port))
            self.start_ping_watch()
            return

        self.log(f"unhandled control type={ptype} len={len(data)}")

    # ---------- CI-V 分派 ----------
    def handle_civ_packet(self, data: bytes, addr: tuple[str, int]) -> None:
        if len(data) < 6 or struct.unpack_from("<I", data, 0)[0] != len(data):
            return
        ptype = struct.unpack_from("<H", data, 4)[0]
        if ptype == wire.TYPE_ARE_YOU_THERE:
            self.client_civ = addr
            self.remote_id = struct.unpack_from("<I", data, 8)[0]
            self.sendto_civ_port(wire.header(wire.CTRL, wire.TYPE_I_AM_HERE,
                                             struct.unpack_from("<H", data, 6)[0],
                                             self.local_id, self.remote_id))
            return
        if ptype == wire.TYPE_READY:
            self.client_civ = addr
            self.sendto_civ_port(wire.ready(0, self.local_id, self.remote_id))
            return
        if ptype == wire.TYPE_PING:
            self.sendto_civ_port(wire.ping_reply(data, self.local_id, self.remote_id))
            return
        if len(data) == wire.OPEN_CLOSE:
            open_ = data[0x15] == 0x04
            self.log(f"CI-V stream {'open' if open_ else 'close'}")
            return
        civ = wire.parse_civ(data)
        if civ is None:
            return
        for cmd, sub, payload in wire.parse_civ_stream(civ):
            self.handle_civ_command(cmd, sub, payload)

    def sendto_civ_port(self, packet: bytes) -> None:
        if self.client_civ:
            self._transports[1].sendto(packet, self.client_civ)

    def handle_civ_command(self, cmd: int, sub: int | None, data: bytes) -> None:
        st = self.state
        radio = wire.ADDR_IC705
        ctrl = wire.ADDR_CONTROLLER
        self.log(f"CI-V cmd={cmd:02X} sub={sub} data={data.hex()}")

        if cmd == 0x03:
            self.send_civ(wire.civ_frame(0x03, wire.bcd_freq(st.frequency), to_=ctrl, from_=radio))
            return
        if cmd == 0x05:
            st.frequency = wire.bcd_freq_decode(data)
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd == 0x04:
            self.send_civ(wire.civ_frame(0x04, bytes([st.mode]), to_=ctrl, from_=radio))
            return
        if cmd == 0x06:
            st.mode = data[0] if data else st.mode
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd == 0x25:
            self.send_civ(wire.civ_frame(0x25, wire.bcd_freq(st.frequency), sub=sub,
                                         to_=ctrl, from_=radio))
            return
        if cmd == 0x26:
            if sub == 0x00 and len(data) >= 3:
                st.mode = data[0]
                st.data_mode = data[1] == 1
                st.filter_slot = data[2]
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                self.send_civ(wire.civ_frame(0x26, bytes([st.mode, 1 if st.data_mode else 0,
                                                          st.filter_slot]),
                                             sub=sub, to_=ctrl, from_=radio))
            return
        if cmd == 0x14:
            if len(data) >= 2:
                st.levels[sub or 0] = wire.bcd_level_decode(data)
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                value = st.levels.get(sub or 0, 0)
                self.send_civ(wire.civ_frame(0x14, wire.bcd_level(value), sub=sub,
                                             to_=ctrl, from_=radio))
            return
        if cmd == 0x15:
            value = self.meter_value(sub or 0)
            self.send_civ(wire.civ_frame(0x15, wire.bcd_level(value), sub=sub,
                                         to_=ctrl, from_=radio))
            return
        if cmd == 0x16:
            if len(data) >= 1:
                st.functions[sub or 0] = data[0]
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                self.send_civ(wire.civ_frame(0x16, bytes([st.functions.get(sub or 0, 0)]),
                                             sub=sub, to_=ctrl, from_=radio))
            return
        if cmd == 0x11:
            st.attenuator = wire.bcd_byte_decode(data[0]) if data else 0
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd == 0x1A:
            if sub == 0x00:
                if len(data) == 3:
                    group = wire.bcd_byte_decode(data[0])
                    ch = wire.bcd_byte_decode(data[1]) * 100 + wire.bcd_byte_decode(data[2])
                    self.send_civ(self._build_memory_reply(group, ch, ctrl, radio))
                else:
                    # 严格只读：拒绝写 1A 00
                    self.send_civ(wire.civ_frame(0xFA, to_=ctrl, from_=radio))
                return
            if sub == 0x03 and data:
                st.filter_width = wire.bcd_byte_decode(data[0])
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            elif sub == 0x03:
                self.send_civ(wire.civ_frame(0x1A, bytes([wire.bcd_byte(st.filter_width)]),
                                             sub=0x03, to_=ctrl, from_=radio))
            return
        if cmd == 0x1B:
            if sub in (0x00, 0x01):
                if len(data) >= 3:
                    val = wire.bcd_byte_decode(data[1]) * 100 + wire.bcd_byte_decode(data[2])
                    if sub == 0x00:
                        st.tone_tenths_hz = val
                    else:
                        st.tsql_tenths_hz = val
                    self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
                else:
                    val = st.tone_tenths_hz if sub == 0x00 else st.tsql_tenths_hz
                    payload = bytes([0x00, wire.bcd_byte(val // 100), wire.bcd_byte(val % 100)])
                    self.send_civ(wire.civ_frame(0x1B, payload, sub=sub, to_=ctrl, from_=radio))
                return
            if sub == 0x02:
                if len(data) >= 3:
                    st.dtcs_polarity = data[0]
                    st.dtcs_code = wire.bcd_byte_decode(data[1]) * 100 + wire.bcd_byte_decode(data[2])
                    self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
                else:
                    payload = bytes([st.dtcs_polarity, wire.bcd_byte(st.dtcs_code // 100), wire.bcd_byte(st.dtcs_code % 100)])
                    self.send_civ(wire.civ_frame(0x1B, payload, sub=0x02, to_=ctrl, from_=radio))
                return
        if cmd == 0x0C:
            self.send_civ(wire.civ_frame(0x0C, wire.bcd_freq(st.offset_hz), to_=ctrl, from_=radio))
            return
        if cmd == 0x0D:
            if len(data) >= 5:
                st.offset_hz = wire.bcd_freq_decode(data, 0, 5)
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                self.send_civ(wire.civ_frame(0xFA, to_=ctrl, from_=radio))
            return
        if cmd == 0x0F:
            if data:
                val = data[0]
                st.split = (val == 1)
                if val in (0x00, 0x11, 0x12):
                    st.duplex = val
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                self.send_civ(wire.civ_frame(0x0F, bytes([st.duplex]), to_=ctrl, from_=radio))
            return
        if cmd == 0x07:
            st.memory_mode = False
            if data:
                st.vfo_a = data[0] == 0
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd == 0x08:
            st.memory_mode = True
            if len(data) >= 2 and data[0] == 0xA0:
                st.memory_group = wire.bcd_byte_decode(data[1])
            elif len(data) >= 2:
                st.memory_channel = wire.bcd_byte_decode(data[0]) * 100 + wire.bcd_byte_decode(data[1])
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd in (0x09, 0x0A, 0x0B):
            # 严禁写/改/清存储信道
            self.send_civ(wire.civ_frame(0xFA, to_=ctrl, from_=radio))
            return
        if cmd == 0x1C and sub == 0x00:
            st.transmitting = data[0] == 1
            self.log(f"PTT={'TX' if st.transmitting else 'RX'}")
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            return
        if cmd == 0x27:
            self.handle_scope(sub, data, ctrl, radio)
            return
        if cmd == 0x19:
            self.send_civ(wire.civ_frame(0x19, bytes([0x01, 0x00, st.civ_address]), sub=0x00,
                                         to_=ctrl, from_=radio))
            return
        self.log(f"unsupported cmd {cmd:02X}")
        self.send_civ(wire.civ_frame(0xFA, to_=ctrl, from_=radio))

    def _build_memory_reply(self, group: int, ch: int, ctrl: int, radio: int) -> bytes:
        hdr = bytes([wire.bcd_byte(group), wire.bcd_byte(ch // 100), wire.bcd_byte(ch % 100)])
        presets = {
            (0, 1): (439_460_000, 0x01, 0x01, 885, b"UHF-RPT "),
            (0, 2): (145_600_000, 0x01, 0x02, 1000, b"VHF-RPT "),
            (0, 3): (438_500_000, 0x00, 0x03, 885, b"DIRECT  "),
        }
        entry = presets.get((group, ch))
        if entry is None:
            return wire.civ_frame(0x1A, hdr + b"\xff", sub=0x00, to_=ctrl, from_=radio)
        freq_hz, dup, tone_type, tone_val, name = entry
        tone_bytes = bytes([0x00, wire.bcd_byte(tone_val // 100), wire.bcd_byte(tone_val % 100)])
        dtcs_bytes = bytes([0x00, 0x00, 0x23])
        payload = (
            hdr
            + bytes([dup])
            + wire.bcd_freq(freq_hz)
            + bytes([0x05, 0x01, tone_type])
            + tone_bytes
            + tone_bytes
            + dtcs_bytes
            + name
        )
        return wire.civ_frame(0x1A, payload, sub=0x00, to_=ctrl, from_=radio)

    # ---------- 频谱 ----------
    def handle_scope(self, sub: int | None, data: bytes, ctrl: int, radio: int) -> None:
        st = self.state
        if sub == 0x10:
            st.scope_on = bool(data and data[0] == 1)
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x11:
            st.scope_data_out = bool(data and data[0] == 1)
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x14:
            if len(data) >= 2:
                st.scope_mode = wire.bcd_level_decode(data[:2])
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x15:
            if len(data) >= 6:
                st.scope_span = wire.bcd_freq_decode(data, 1, 5)
                self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
            else:
                # 少前导 0x00 时真实电台静默忽略；mock 也照做，让客户端早点暴露 bug。
                self.log(f"scope span ignored: expected 6 bytes, got {len(data)}")
        elif sub == 0x19:
            if len(data) >= 4:
                magnitude = wire.bcd_level_decode(data[1:3]) if len(data) >= 3 else 0
                sign = -1 if data[3] == 0x01 else 1
                st.scope_ref_db = sign * magnitude / 100.0
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x16:
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x17:
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        elif sub == 0x1A:
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        else:
            self.send_civ(wire.civ_frame(0xFB, to_=ctrl, from_=radio))
        self.update_scope_task()

    def update_scope_task(self) -> None:
        want = self.state.scope_on and self.state.scope_data_out
        if want and (self.scope_task is None or self.scope_task.done()):
            self.scope_task = asyncio.create_task(self.scope_loop())
            self.log("scope stream started")
        elif not want and self.scope_task is not None:
            self.scope_task.cancel()
            self.scope_task = None
            self.log("scope stream stopped")

    async def scope_loop(self) -> None:
        try:
            while True:
                self.send_civ(self.build_scope_frame())
                self.sweep_count += 1
                await asyncio.sleep(0.1)
        except asyncio.CancelledError:
            raise

    def start_ping_watch(self) -> None:
        """主动下发 PING 请求，并检查客户端是否按时回复。

        真实 IC-705 会自己发 PING，客户端不回应就会被判定离线。这里把同样的
        行为做出来：连续 2 秒收不到客户端回复，就不再回应客户端的心跳，
        这样“客户端不回 PING”会表现为链路失效而不是悄悄通过。
        """
        if self.ping_task is not None and not self.ping_task.done():
            return
        loop = asyncio.get_running_loop()
        self.last_client_ping = loop.time()
        self.ping_task = asyncio.create_task(self.ping_loop())

    async def ping_loop(self) -> None:
        seq = 700
        loop = asyncio.get_running_loop()
        try:
            while self.client_control:
                if self.silent:
                    await asyncio.sleep(0.5)
                    continue
                self.send_control(wire.ping(seq, self.local_id, self.remote_id,
                                            int(loop.time() * 1000)))
                seq = (seq + 1) & 0xFFFF
                if loop.time() - self.last_client_ping > 2.0:
                    self.silent = True
                    self.log("no client PING reply for 2s; stop answering heartbeat")
                await asyncio.sleep(0.5)
        except asyncio.CancelledError:
            raise

    def build_scope_frame(self) -> bytes:
        st = self.state
        if st.scope_mode == 0x01:
            center = st.frequency
            half = st.scope_span // 2
        else:
            center = st.frequency
            half = st.scope_span // 2
        points = []
        for i in range(wire.SCOPE_POINTS):
            x = i / (wire.SCOPE_POINTS - 1)
            # 一个随中心频率移动的“信号峰”，方便肉眼确认横轴跟频率对齐。
            peak = math.exp(-((x - 0.5) ** 2) / 0.002)
            base = 20 + 10 * math.sin(x * 12)
            points.append(int(min(wire.SCOPE_MAX_AMPLITUDE, base + 130 * peak)))
        return wire.scope_frame(points, center, half, mode=st.scope_mode)

    # ---------- 表值 ----------
    def meter_value(self, sub: int) -> int:
        st = self.state
        if sub == 0x02:
            return max(0, min(255, 40 + int(30 * math.sin(st.frequency % 1000))))
        if not st.transmitting:
            return 0
        return {
            0x11: 120,  # Po
            0x12: 20,   # SWR 正常
            0x13: 60,   # ALC
            0x14: 30,   # COMP
            0x15: 180,  # Vd ~13.8V 编码待标定
            0x16: 70,   # Id
        }.get(sub, 0)

    # ---------- 音频 ----------
    def handle_audio(self, data: bytes, addr: tuple[str, int]) -> None:
        self.client_audio = addr
        if len(data) == wire.CTRL:
            ptype = struct.unpack_from("<H", data, 4)[0]
            if ptype == wire.TYPE_ARE_YOU_THERE:
                self.sendto_audio(wire.header(wire.CTRL, wire.TYPE_I_AM_HERE,
                                              struct.unpack_from("<H", data, 6)[0],
                                              self.local_id, self.remote_id))
            elif ptype == wire.TYPE_READY:
                self.sendto_audio(wire.ready(0, self.local_id, self.remote_id))
            elif ptype == wire.TYPE_PING:
                self.sendto_audio(wire.ping_reply(data, self.local_id, self.remote_id))
            return
        pcm = wire.parse_audio(data)
        if pcm is None:
            self.log(f"bad audio packet len={len(data)}")
            return
        self.audio_frames_in += 1
        self.log(f"audio in {len(pcm)} bytes")
        if self.audio_loopback:
            # 回环：把收到的 PCM 原样按音频包下发。真实电台是“麦→射频→喇叭”的
            # 通路，模拟器里换成回环，目的就是让客户端能验证双向收发真的通。
            self.send_audio(pcm)

    def sendto_audio(self, packet: bytes) -> None:
        if self.client_audio:
            self._transports[2].sendto(packet, self.client_audio)


class _ControlProtocol(asyncio.DatagramProtocol):
    def __init__(self, mock: MockIc705) -> None:
        self.mock = mock

    def datagram_received(self, data: bytes, addr) -> None:
        self.mock.handle_control(data, addr)

    def error_received(self, exc) -> None:
        print(f"[mock] control error: {exc}", file=sys.stderr, flush=True)


class _CivProtocol(asyncio.DatagramProtocol):
    def __init__(self, mock: MockIc705) -> None:
        self.mock = mock

    def datagram_received(self, data: bytes, addr) -> None:
        self.mock.handle_civ_packet(data, addr)


class _AudioProtocol(asyncio.DatagramProtocol):
    def __init__(self, mock: MockIc705) -> None:
        self.mock = mock

    def datagram_received(self, data: bytes, addr) -> None:
        self.mock.handle_audio(data, addr)


async def main_async(args: argparse.Namespace) -> None:
    mock = MockIc705(args.host, args.port, verbose=args.verbose,
                     civ_port=args.civ_port, audio_port=args.audio_port,
                     audio_loopback=args.audio_loopback)
    await mock.start()
    if args.exit_after:
        await asyncio.sleep(args.exit_after)
        for t in mock._transports:
            t.close()
        return
    await asyncio.Event().wait()


def main() -> None:
    parser = argparse.ArgumentParser(description="virtual IC-705 for protocol tests")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--civ-port", type=int, default=CIV_PORT,
                        help="CI-V UDP port advertised to the client (default 50001)")
    parser.add_argument("--audio-port", type=int, default=AUDIO_PORT,
                        help="audio UDP port advertised to the client (default 50002)")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--no-audio-loopback", dest="audio_loopback", action="store_false",
                        help="disable echoing received PCM back to the client")
    parser.set_defaults(audio_loopback=True)
    parser.add_argument("--exit-after", type=float, default=0.0,
                        help="seconds to run then exit (for scripted checks)")
    args = parser.parse_args()
    try:
        asyncio.run(main_async(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
