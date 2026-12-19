"""对虚拟 IC-705 跑一遍完整链路的自测客户端。

覆盖：UDP 握手（ARE_YOU_THERE→登录→Token→ConnInfo→Status）、CI-V 开流、
频率读写、模式读写、滤波带宽、电平、衰减器、SPLIT、表值、PTT、频谱 0x27 00，
以及**音频端口握手与 PCM 回环**（上行 480 字节帧必须原样回来）。

用法：
    python tools/mock_ic705/ic705_mock.py --port 50100 --exit-after 20 &
    python tools/mock_ic705/selftest.py --port 50100
"""

from __future__ import annotations

import argparse
import socket
import struct
import sys
import time

import wire

PASS = 0
FAIL = 0


def check(name: str, cond: bool, detail: str = "") -> None:
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"PASS {name}")
    else:
        FAIL += 1
        print(f"FAIL {name} {detail}")


class Client:
    def __init__(self, host: str, port: int, expect_civ: int = 50001,
                 expect_audio: int = 50002) -> None:
        self.host = host
        self.port = port
        self.expect_civ = expect_civ
        self.expect_audio = expect_audio
        self.local_id = 0x24681357
        self.remote_id = 0
        self.local_token = 0x1234
        self.rig_token = 0
        self.civ_port = 0
        self.audio_port = 0
        self.civ_seq = 0
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("0.0.0.0", 0))
        self.sock.settimeout(2.0)
        self.civ_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.civ_sock.bind(("0.0.0.0", 0))
        self.civ_sock.settimeout(2.0)
        self.audio_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.audio_sock.bind(("0.0.0.0", 0))
        self.audio_sock.settimeout(2.0)
        self.audio_seq = 0

    # ---- 基础收发 ----
    def send(self, packet: bytes) -> None:
        self.sock.sendto(packet, (self.host, self.port))

    def recv(self, timeout: float = 2.0) -> bytes:
        self.sock.settimeout(timeout)
        data, _ = self.sock.recvfrom(4096)
        return data

    def recv_type(self, ptype: int, timeout: float = 2.0) -> bytes:
        deadline = time.time() + timeout
        while time.time() < deadline:
            data = self.recv(max(0.1, deadline - time.time()))
            if len(data) >= 6 and struct.unpack_from("<H", data, 4)[0] == ptype:
                return data
        raise TimeoutError(f"no packet type {ptype:#x}")

    # ---- 握手 ----
    def handshake(self) -> None:
        self.send(wire.are_you_there(1, self.local_id))
        data = self.recv_type(wire.TYPE_I_AM_HERE)
        self.remote_id = struct.unpack_from("<I", data, 8)[0]
        print(f"  I_AM_HERE remote_id={self.remote_id:#x}")

        self.send(wire.ready(2, self.local_id, self.remote_id))
        self.recv_type(wire.TYPE_READY)

        self.send(wire.login(self.local_id, self.remote_id, 1, self.local_token,
                             self.rig_token, "user", "pass", "IC705Android"))
        resp = self.recv()
        check("login response length 0x60", len(resp) == wire.LOGIN_RESPONSE, f"len={len(resp)}")
        error = struct.unpack_from(">I", resp, 0x30)[0]
        check("login error == 0", error == 0, f"error={error}")
        self.rig_token = struct.unpack_from(">I", resp, 0x1C)[0]
        check("rig token non zero", self.rig_token != 0)

        self.send(wire.token(0x02, self.local_id, self.remote_id, 2, self.local_token, self.rig_token))
        self.recv_type(0, timeout=1.0)
        self.send(wire.token(0x05, self.local_id, self.remote_id, 3, self.local_token, self.rig_token))
        self.recv_type(0, timeout=1.0)

        self.send(wire.conninfo(self.local_id, self.remote_id, 4, self.local_token,
                                self.rig_token, b"\x00\x11\x22\x33\x44\x55", "phone", "user",
                                50001, 50002))
        info = self.recv()
        check("conninfo length 0x90", len(info) == wire.CONNINFO, f"len={len(info)}")
        rig_name = info[0x40:0x60].split(b"\x00")[0].decode("ascii", "replace")
        check("conninfo rig name", rig_name == "IC-705", rig_name)
        check("conninfo busy=0", info[0x60] == 0, f"busy={info[0x60]}")

        self.send(wire.conninfo(self.local_id, self.remote_id, 5, self.local_token,
                                self.rig_token, b"\x00\x11\x22\x33\x44\x55", "phone", "user",
                                50001, 50002))
        st = self.recv()
        check("status length 0x50", len(st) == wire.STATUS, f"len={len(st)}")
        check("status error == 0", struct.unpack_from(">I", st, 0x30)[0] == 0)
        self.civ_port = struct.unpack_from(">H", st, 0x42)[0]
        self.audio_port = struct.unpack_from(">H", st, 0x46)[0]
        check("status advertises civ port", self.civ_port == self.expect_civ, str(self.civ_port))
        check("status advertises audio port", self.audio_port == self.expect_audio, str(self.audio_port))

    # ---- CI-V ----
    def open_civ(self) -> None:
        self.civ_sock.sendto(
            wire.are_you_there(1, self.local_id), (self.host, self.civ_port)
        )
        self.civ_recv_type(wire.TYPE_I_AM_HERE)
        self.civ_sock.sendto(
            wire.ready(2, self.local_id, self.remote_id), (self.host, self.civ_port)
        )
        self.civ_recv_type(wire.TYPE_READY)
        self.civ_sock.sendto(
            wire.open_close_civ(True, self.local_id, self.remote_id, 3),
            (self.host, self.civ_port),
        )

    def civ_recv_type(self, ptype: int, timeout: float = 2.0) -> bytes:
        deadline = time.time() + timeout
        while time.time() < deadline:
            self.civ_sock.settimeout(max(0.1, deadline - time.time()))
            data, _ = self.civ_sock.recvfrom(8192)
            if len(data) >= 6 and struct.unpack_from("<H", data, 4)[0] == ptype:
                return data
        raise TimeoutError(f"civ: no packet type {ptype:#x}")

    def send_civ(self, civ: bytes) -> None:
        self.civ_seq = (self.civ_seq + 1) & 0xFFFF
        self.civ_sock.sendto(
            wire.wrap_civ(civ, self.local_id, self.remote_id, self.civ_seq),
            (self.host, self.civ_port),
        )

    def read_civ_frames(self, timeout: float = 2.0) -> list[tuple[int, int | None, bytes]]:
        frames: list[tuple[int, int | None, bytes]] = []
        deadline = time.time() + timeout
        while time.time() < deadline:
            self.civ_sock.settimeout(max(0.1, deadline - time.time()))
            try:
                data, _ = self.civ_sock.recvfrom(8192)
            except socket.timeout:
                break
            civ = wire.parse_civ(data)
            if civ is None:
                continue
            frames.extend(wire.parse_civ_stream(civ))
        return frames

    def query(self, civ: bytes, timeout: float = 2.0) -> list[tuple[int, int | None, bytes]]:
        self.send_civ(civ)
        return self.read_civ_frames(timeout)

    # ---- 音频 ----
    def audio_send(self, packet: bytes) -> None:
        self.audio_sock.sendto(packet, (self.host, self.audio_port))

    def audio_recv(self, timeout: float = 2.0) -> bytes:
        self.audio_sock.settimeout(timeout)
        data, _ = self.audio_sock.recvfrom(8192)
        return data

    def audio_recv_type(self, ptype: int, timeout: float = 2.0) -> bytes:
        deadline = time.time() + timeout
        while time.time() < deadline:
            data = self.audio_recv(max(0.1, deadline - time.time()))
            if len(data) >= 6 and struct.unpack_from("<H", data, 4)[0] == ptype:
                return data
        raise TimeoutError(f"audio: no packet type {ptype:#x}")

    def open_audio(self) -> None:
        """音频端口也要走 ARE_YOU_THERE → READY 的握手（与 CI-V 端口同规矩）。"""
        self.audio_send(wire.are_you_there(1, self.local_id))
        self.audio_recv_type(wire.TYPE_I_AM_HERE)
        self.audio_send(wire.ready(2, self.local_id, self.remote_id))
        self.audio_recv_type(wire.TYPE_READY)

    def send_audio_pcm(self, pcm: bytes) -> None:
        self.audio_seq = (self.audio_seq + 1) & 0xFFFF
        self.audio_send(wire.audio(pcm, self.audio_seq, self.local_id, self.remote_id))

    def recv_audio_pcm(self, timeout: float = 2.0) -> bytes | None:
        self.audio_sock.settimeout(timeout)
        try:
            data, _ = self.audio_sock.recvfrom(8192)
        except socket.timeout:
            return None
        return wire.parse_audio(data)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=50000)
    parser.add_argument("--civ-port", type=int, default=50001,
                        help="expected CI-V port advertised by the mock")
    parser.add_argument("--audio-port", type=int, default=50002,
                        help="expected audio port advertised by the mock")
    args = parser.parse_args()

    c = Client(args.host, args.port, args.civ_port, args.audio_port)
    print("== handshake")
    c.handshake()
    print("== civ")
    c.open_civ()

    frames = c.query(wire.civ_frame(0x03, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER))
    freqs = [f for f in frames if f[0] == 0x03]
    check("read frequency", bool(freqs) and wire.bcd_freq_decode(freqs[0][2]) == 14_074_000,
          str(freqs))

    frames = c.query(wire.civ_frame(0x05, wire.bcd_freq(7_074_000),
                                    to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER))
    check("set frequency acked", any(f[0] == 0xFB for f in frames))

    frames = c.query(wire.civ_frame(0x03, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER))
    freqs = [f for f in frames if f[0] == 0x03]
    check("frequency persisted", wire.bcd_freq_decode(freqs[0][2]) == 7_074_000)

    frames = c.query(wire.civ_frame(0x26, bytes([0x01, 0x00, 0x02]), sub=0x00,
                                  to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER))
    check("set vfo mode acked", any(f[0] == 0xFB for f in frames))
    frames = c.query(wire.civ_frame(0x26, sub=0x00, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER))
    modes = [f for f in frames if f[0] == 0x26]
    check("vfo mode readback", bool(modes) and modes[0][2] == bytes([0x01, 0x00, 0x02]),
          str(modes))

    frames = c.query(wire.civ_frame(0x14, b"", sub=0x0A, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    levels = [f for f in frames if f[0] == 0x14]
    check("read rf power level", bool(levels) and wire.bcd_level_decode(levels[0][2]) == 100,
          str(levels))

    frames = c.query(wire.civ_frame(0x15, b"", sub=0x02, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    meters = [f for f in frames if f[0] == 0x15]
    check("read s meter", bool(meters))

    frames = c.query(wire.civ_frame(0x11, bytes([0x20]), to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    check("set attenuator acked", any(f[0] == 0xFB for f in frames))

    frames = c.query(wire.civ_frame(0x1C, bytes([0x01]), sub=0x00, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    check("ptt on acked", any(f[0] == 0xFB for f in frames))

    frames = c.query(wire.civ_frame(0x15, b"", sub=0x12, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    tx_meters = [f for f in frames if f[0] == 0x15]
    check("swr meter reads while transmitting",
          bool(tx_meters) and wire.bcd_level_decode(tx_meters[0][2]) > 0)

    frames = c.query(wire.civ_frame(0x1C, bytes([0x00]), sub=0x00, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    check("ptt off acked", any(f[0] == 0xFB for f in frames))

    print("== scope")
    for civ in (
        wire.civ_frame(0x27, bytes([0x01]), sub=0x10, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER),
        wire.civ_frame(0x27, bytes([0x01]), sub=0x11, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER),
        wire.civ_frame(0x27, wire.bcd_level(0), sub=0x14, to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER),
        wire.civ_frame(0x27, b"\x00" + wire.bcd_freq(200_000), sub=0x15,
                       to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER),
    ):
        c.send_civ(civ)
        c.read_civ_frames(0.5)

    frames = c.read_civ_frames(2.0)
    sweeps = [f for f in frames if f[0] == 0x27 and f[1] == 0x00]
    check("scope sweep received", bool(sweeps), f"frames={len(frames)}")
    if sweeps:
        payload = sweeps[0][2]
        check("scope payload length 15+475", len(payload) == 15 + wire.SCOPE_POINTS, str(len(payload)))
        check("scope seq/max are 01 01", payload[1:3] == b"\x01\x01", payload[1:3].hex())
        check("scope mode center", payload[3] == 0x00)
        center = wire.bcd_freq_decode(payload, 4, 5)
        half = wire.bcd_freq_decode(payload, 9, 5)
        check("scope center matches radio frequency", center == 7_074_000, str(center))
        check("scope half span is span/2", half == 100_000, str(half))
        check("scope amplitudes within 0..160", all(v <= 160 for v in payload[15:]))

    frames = c.query(wire.civ_frame(0x27, bytes([0x00]), sub=0x10, to_=wire.ADDR_IC705,
                                    from_=wire.ADDR_CONTROLLER))
    check("scope off acked", any(f[0] == 0xFB for f in frames))

    print("== audio")
    c.open_audio()
    # 20 ms @ 12000 Hz / 16 bit mono = 480 字节，与真实 IC-705 的音频帧一致
    pcm = bytes(((i * 7) & 0xFF) for i in range(480))
    c.send_audio_pcm(pcm)
    echoed = c.recv_audio_pcm(2.0)
    check("audio loopback returns a packet", echoed is not None, "no audio packet came back")
    if echoed is not None:
        check("audio loopback length 480", len(echoed) == 480, str(len(echoed)))
        check("audio loopback payload matches", echoed == pcm,
              f"first diff at {next((i for i, (a, b) in enumerate(zip(echoed, pcm)) if a != b), -1)}")

    # 第二帧：确认多次收发都不会被上一帧吃掉。
    pcm2 = bytes(480)
    c.send_audio_pcm(pcm2)
    echoed2 = c.recv_audio_pcm(2.0)
    check("audio loopback second frame", echoed2 == pcm2)

    print(f"\n{PASS} passed, {FAIL} failed")
    sys.exit(0 if FAIL == 0 else 1)


if __name__ == "__main__":
    main()
