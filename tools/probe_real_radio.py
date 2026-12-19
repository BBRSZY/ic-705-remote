"""对着真机 IC-705 做握手探针：按 Icom RS-BA1 UDP 协议的受追踪发包、
PING 应答、RETRANSMIT 重传逻辑逐包验证真机握手与 CI-V 读频。

参数优先级：命令行参数 > 环境变量 (IC705_HOST / IC705_PORT / IC705_USER / IC705_PASSWORD / IC705_BT_MAC)
> android-app/local.properties (real.host / real.port / real.user / real.password / real.btMac) > 默认占位值。

用法：
    python -X utf8 tools/probe_real_radio.py --host 192.168.59.1 --port 50001 \
        --user ic705 --password <YOUR_PASSWORD>
"""

from __future__ import annotations

import argparse
import os
import random
import select
import socket
import struct
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "mock_ic705"))
import wire  # noqa: E402

LOCAL_ID_MAX = 0xFFFFFFFE
TOKEN_TYPE_CONFIRM = 0x02
TOKEN_TYPE_RENEWAL = 0x05


def packet_type(packet: bytes) -> int:
    if len(packet) < 6:
        return -1
    return struct.unpack_from("<H", packet, 4)[0]


def dump(title: str, data: bytes) -> None:
    head = data[:64]
    hexed = " ".join(f"{b:02X}" for b in head)
    tail = " ..." if len(data) > 64 else ""
    print(f"  {title}: {len(data)}B  {hexed}{tail}")


class UdpStream:
    def __init__(self, name: str, local_id: int) -> None:
        self.name = name
        self.local_id = local_id
        self.remote_id = 0
        self.tracked_seq = 1
        self.ping_seq = 0
        self.inner_seq = 0x30
        self.civ_seq = 0
        self.ready = False
        self.ping_active = False
        self.tx_history: dict[int, bytes] = {}
        self.last_ayt = 0.0
        self.last_ping = 0.0
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("", 0))
        self.sock.setblocking(False)
        self.local_port = self.sock.getsockname()[1]

    def close(self) -> None:
        self.sock.close()

    def send_untracked(self, addr: tuple[str, int], pkt: bytes, label: str = "", verbose: bool = True) -> None:
        if verbose and label:
            print(f"[{self.name}] -> {label} (untracked, seq={struct.unpack_from('<H', pkt, 6)[0]})")
            dump("TX", pkt)
        self.sock.sendto(pkt, addr)

    def send_tracked(self, addr: tuple[str, int], pkt: bytes, label: str = "", verbose: bool = True) -> None:
        buf = bytearray(pkt)
        seq = self.tracked_seq & 0xFFFF
        struct.pack_into("<H", buf, 6, seq)
        out = bytes(buf)
        self.tx_history[seq] = out
        if len(self.tx_history) > 256:
            oldest = next(iter(self.tx_history))
            del self.tx_history[oldest]
        self.tracked_seq = (self.tracked_seq + 1) & 0xFFFF
        if verbose and label:
            print(f"[{self.name}] -> {label} (tracked, seq={seq})")
            dump("TX", out)
        self.sock.sendto(out, addr)

    def handle_retransmit(self, addr: tuple[str, int], data: bytes, verbose: bool = True) -> None:
        if len(data) == wire.CTRL:
            req = struct.unpack_from("<H", data, 6)[0]
            pkt = self.tx_history.get(req)
            if pkt is not None:
                if verbose:
                    print(f"[{self.name}] RETRANSMIT(16B) req={req} -> 重发 {len(pkt)}B")
                self.sock.sendto(pkt, addr)
            else:
                if verbose:
                    print(f"[{self.name}] RETRANSMIT(16B) req={req} 未命中 -> 发 NULL")
                self.sock.sendto(bytes(wire.header(wire.CTRL, 0, 0, self.local_id, self.remote_id)), addr)
        elif len(data) > wire.CTRL:
            reqs = [struct.unpack_from("<H", data, i)[0] for i in range(0x10, len(data) - 1, 2)]
            if verbose:
                print(f"[{self.name}] RETRANSMIT({len(data)}B) reqs={reqs}")
            for req in reqs:
                pkt = self.tx_history.get(req)
                if pkt is not None:
                    self.sock.sendto(pkt, addr)

    def handle_common(self, addr: tuple[str, int], data: bytes, verbose: bool = True) -> bool:
        if len(data) < wire.CTRL:
            return False
        rcvd_id = struct.unpack_from("<I", data, 12)[0]
        if rcvd_id != self.local_id:
            return False

        ptype = packet_type(data)
        if len(data) == wire.CTRL:
            if ptype == wire.TYPE_I_AM_HERE:
                self.remote_id = struct.unpack_from("<I", data, 8)[0]
                self.ping_active = True
                print(f"[{self.name}] <- I_AM_HERE remoteId=0x{self.remote_id:08X}")
                self.send_untracked(
                    addr,
                    wire.ready(1, self.local_id, self.remote_id),
                    label="ARE_YOU_READY",
                    verbose=verbose,
                )
                return True
            if ptype == wire.TYPE_READY:
                self.ready = True
                print(f"[{self.name}] <- I_AM_READY")
                return True
            if ptype == wire.TYPE_RETRANSMIT:
                self.handle_retransmit(addr, data, verbose=verbose)
                return True

        if len(data) == wire.PING and ptype == wire.TYPE_PING:
            if data[0x10] == 0x00:
                self.sock.sendto(wire.ping_reply(data, self.local_id, self.remote_id), addr)
            elif struct.unpack_from("<H", data, 6)[0] == self.ping_seq:
                self.ping_seq = (self.ping_seq + 1) & 0xFFFF
            return True

        if len(data) != wire.CTRL and ptype == wire.TYPE_RETRANSMIT:
            self.handle_retransmit(addr, data, verbose=verbose)
            return True

        return False


def build_conninfo_reply(
    rig_data: bytes,
    local_id: int,
    remote_id: int,
    inner_seq: int,
    local_token: int,
    rig_token: int,
    rig_name: str,
    user: str,
    civ_port: int,
    audio_port: int,
) -> bytes:
    """参考 reference/icom-udp-example/icom_protocol.hpp:224-253：原样复制 rig_data[32:64]。"""
    p = bytearray(wire.conninfo(
        local_id, remote_id, inner_seq, local_token, rig_token,
        b"\x00" * 6, rig_name, user, civ_port, audio_port,
    ))
    p[32:64] = rig_data[32:64]
    return bytes(p)


def load_local_properties() -> dict[str, str]:
    props: dict[str, str] = {}
    repo_root = Path(__file__).resolve().parent.parent
    candidates = [
        repo_root / "android-app" / "local.properties",
        Path("local.properties"),
    ]
    for path in candidates:
        if path.is_file():
            for raw_line in path.read_text(encoding="utf-8", errors="ignore").splitlines():
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                props[k.strip()] = v.strip()
            break
    return props


def resolve_param(env_key: str, prop_key: str, local_props: dict[str, str], default: str) -> str:
    return os.environ.get(env_key) or local_props.get(prop_key) or default


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

    local_props = load_local_properties()
    default_host = resolve_param("IC705_HOST", "real.host", local_props, "192.168.59.1")
    default_port = int(resolve_param("IC705_PORT", "real.port", local_props, "50001"))
    default_user = resolve_param("IC705_USER", "real.user", local_props, "ic705")
    default_password = resolve_param("IC705_PASSWORD", "real.password", local_props, "<YOUR_PASSWORD>")
    default_bt_mac = resolve_param("IC705_BT_MAC", "real.btMac", local_props, "00:11:22:33:44:55")

    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=default_host)
    ap.add_argument("--port", type=int, default=default_port)
    ap.add_argument("--user", default=default_user)
    ap.add_argument("--password", default=default_password)
    ap.add_argument("--bt-mac", default=default_bt_mac, help="可选蓝牙 MAC 占位（优先读环境变量/local.properties）")
    ap.add_argument("--app-name", default="IC705-Android")
    ap.add_argument("--timeout", type=float, default=20.0)
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    ctrl_addr = (args.host, args.port)
    ctrl = UdpStream("control", random.randrange(1, LOCAL_ID_MAX))
    civ = UdpStream("civ", random.randrange(1, LOCAL_ID_MAX))
    audio = UdpStream("audio", random.randrange(1, LOCAL_ID_MAX))

    local_token = random.randrange(1, 0xFFFF)
    rig_token = 0
    rig_mac = b"\x00" * 6
    rig_name = ""
    rig_civ_port = 0
    rig_audio_port = 0
    civ_addr = wire.ADDR_IC705

    state = "DISCOVER"
    authenticated = False
    conninfo_replied = False
    civ_opened = False
    last_freq_query = 0.0
    freq_hz: int | None = None

    print(
        f"目标 {args.host}:{args.port} | 本地端口 ctrl={ctrl.local_port} "
        f"civ={civ.local_port} audio={audio.local_port}"
    )

    deadline = time.monotonic() + args.timeout
    try:
        while time.monotonic() < deadline:
            now = time.monotonic()

            if state == "DISCOVER" and now - ctrl.last_ayt >= 0.5:
                ctrl.send_untracked(
                    ctrl_addr,
                    wire.are_you_there(0, ctrl.local_id),
                    label="ARE_YOU_THERE",
                    verbose=args.verbose,
                )
                ctrl.last_ayt = now

            if ctrl.ping_active and now - ctrl.last_ping >= 0.5:
                ts = int(time.time() * 1000) & 0xFFFFFFFF
                ctrl.send_untracked(
                    ctrl_addr,
                    wire.ping(ctrl.ping_seq, ctrl.local_id, ctrl.remote_id, ts),
                )
                ctrl.last_ping = now

            if state == "DONE" and rig_civ_port > 0 and not civ.ready and now - civ.last_ayt >= 0.5:
                civ.send_untracked(
                    (args.host, rig_civ_port),
                    wire.are_you_there(0, civ.local_id),
                    label="ARE_YOU_THERE",
                    verbose=args.verbose,
                )
                civ.last_ayt = now

            if civ.ready and civ.ping_active and now - civ.last_ping >= 0.5:
                ts = int(time.time() * 1000) & 0xFFFFFFFF
                civ.send_untracked(
                    (args.host, rig_civ_port),
                    wire.ping(civ.ping_seq, civ.local_id, civ.remote_id, ts),
                )
                civ.last_ping = now

            if civ_opened and now - last_freq_query >= 0.8:
                cmd = wire.civ_frame(0x03, to_=civ_addr)
                pkt = wire.wrap_civ(cmd, civ.local_id, civ.remote_id, civ.civ_seq)
                civ.civ_seq = (civ.civ_seq + 1) & 0xFFFF
                civ.send_tracked((args.host, rig_civ_port), pkt, label="CIV_READ_FREQ", verbose=args.verbose)
                last_freq_query = now

            rlist, _, _ = select.select([ctrl.sock, civ.sock], [], [], 0.1)
            for sock in rlist:
                try:
                    data, _ = sock.recvfrom(4096)
                except BlockingIOError:
                    continue

                if sock is ctrl.sock:
                    if ctrl.handle_common(ctrl_addr, data, verbose=args.verbose):
                        if len(data) == wire.CTRL and packet_type(data) == wire.TYPE_READY and state == "DISCOVER":
                            pkt = wire.login(
                                ctrl.local_id, ctrl.remote_id, ctrl.inner_seq,
                                local_token, 0, args.user, args.password, args.app_name,
                            )
                            ctrl.inner_seq += 1
                            ctrl.send_tracked(ctrl_addr, pkt, label="LOGIN(0x80)", verbose=True)
                            state = "WAIT_LOGIN"
                        continue

                    if args.verbose:
                        print(f"[control] <- {len(data)}B type={packet_type(data)}")
                        dump("RX", data)

                    if len(data) == wire.LOGIN_RESPONSE and struct.unpack_from("<I", data, 0)[0] == wire.LOGIN_RESPONSE:
                        error = struct.unpack_from(">I", data, 0x30)[0]
                        rig_token = struct.unpack_from(">I", data, 0x1C)[0]
                        print(f"[control] <- LOGIN_RESPONSE error=0x{error:08X} rigToken=0x{rig_token:08X}")
                        if error != 0:
                            return 5
                        authenticated = True
                        ctrl.send_tracked(
                            ctrl_addr,
                            wire.token(TOKEN_TYPE_CONFIRM, ctrl.local_id, ctrl.remote_id, ctrl.inner_seq, local_token, rig_token),
                            label="TOKEN_CONFIRM",
                            verbose=True,
                        )
                        ctrl.inner_seq += 1
                        ctrl.send_tracked(
                            ctrl_addr,
                            wire.token(TOKEN_TYPE_RENEWAL, ctrl.local_id, ctrl.remote_id, ctrl.inner_seq, local_token, rig_token),
                            label="TOKEN_RENEWAL",
                            verbose=True,
                        )
                        ctrl.inner_seq += 1
                        state = "WAIT_STATUS"
                    elif len(data) == wire.TOKEN and authenticated:
                        req_reply = data[20]
                        req_type = data[21]
                        resp = struct.unpack_from(">I", data, 0x30)[0]
                        print(f"[control] <- TOKEN reqReply=0x{req_reply:02X} reqType=0x{req_type:02X} resp=0x{resp:08X}")
                        if req_type == TOKEN_TYPE_RENEWAL and req_reply == 0x02 and resp == 0xFFFFFFFF:
                            ctrl.send_tracked(
                                ctrl_addr,
                                wire.conninfo(
                                    ctrl.local_id, ctrl.remote_id, ctrl.inner_seq,
                                    local_token, rig_token, b"\x00" * 6,
                                    rig_name or args.app_name, args.user,
                                    civ.local_port, audio.local_port,
                                ),
                                label="CONNINFO_REQ_AFTER_TOKEN(0x90)",
                                verbose=True,
                            )
                            ctrl.inner_seq += 1
                    elif len(data) == wire.CONNINFO and struct.unpack_from("<I", data, 0)[0] == wire.CONNINFO:
                        busy = data[0x60] != 0
                        if data[0x27] == 0x80 and data[0x26] == 0x10:
                            rig_mac = data[0x2A:0x30]
                        rig_name = data[0x40:0x60].split(b"\x00", 1)[0].decode("ascii", errors="ignore")
                        print(f"[control] <- CONNINFO rig='{rig_name}' busy={busy} mac={rig_mac.hex(':')}")
                        if not busy and not conninfo_replied:
                            ctrl.send_tracked(
                                ctrl_addr,
                                build_conninfo_reply(
                                    data, ctrl.local_id, ctrl.remote_id, ctrl.inner_seq,
                                    local_token, rig_token, rig_name, args.user,
                                    civ.local_port, audio.local_port,
                                ),
                                label="CONNINFO_REPLY(0x90)",
                                verbose=True,
                            )
                            ctrl.inner_seq += 1
                            conninfo_replied = True
                    elif len(data) == wire.STATUS and struct.unpack_from("<I", data, 0)[0] == wire.STATUS:
                        error = struct.unpack_from(">I", data, 0x30)[0]
                        busy = data[0x40]
                        parsed_civ_port = struct.unpack_from(">H", data, 0x42)[0]
                        parsed_audio_port = struct.unpack_from(">H", data, 0x46)[0]
                        print(
                            f"[control] <- STATUS error=0x{error:08X} busy={busy} "
                            f"civPort={parsed_civ_port} audioPort={parsed_audio_port}"
                        )
                        if error == 0 and busy == 0 and parsed_civ_port > 0:
                            rig_civ_port = parsed_civ_port
                            rig_audio_port = parsed_audio_port
                            state = "DONE"
                            civ.last_ayt = 0.0
                    elif len(data) >= 0xA8 and len(data) > 0x94:
                        civ_addr = data[0x42 + 0x52]
                        print(f"[control] <- CAPABILITIES({len(data)}B) civAddr=0x{civ_addr:02X}")

                elif sock is civ.sock and rig_civ_port > 0:
                    civ_addr_tuple = (args.host, rig_civ_port)
                    if civ.handle_common(civ_addr_tuple, data, verbose=args.verbose):
                        if civ.ready and not civ_opened:
                            pkt = wire.open_close_civ(True, civ.local_id, civ.remote_id, civ.civ_seq)
                            civ.civ_seq = (civ.civ_seq + 1) & 0xFFFF
                            civ.send_tracked(civ_addr_tuple, pkt, label="OPEN_CIV", verbose=True)
                            civ_opened = True
                            civ.ping_active = True
                            last_freq_query = 0.0
                        continue

                    payload = wire.parse_civ(data)
                    if payload is not None:
                        for cmd, sub, body in wire.parse_civ_stream(payload):
                            if cmd in (0x00, 0x03) and len(body) >= 5:
                                freq_hz = wire.bcd_freq_decode(body, 0, 5)
                                print(f"[civ] <- 实机频率 = {freq_hz:,} Hz ({freq_hz / 1_000_000:.6f} MHz)")
                                return 0
                            elif args.verbose:
                                print(f"[civ] <- cmd=0x{cmd:02X} sub={sub} body={body.hex(' ')}")

        print(f"超时未完成（当前状态 state={state} civ_opened={civ_opened}）")
        return 4
    finally:
        if civ_opened and rig_civ_port > 0:
            civ.send_tracked(
                (args.host, rig_civ_port),
                wire.open_close_civ(False, civ.local_id, civ.remote_id, civ.civ_seq),
                verbose=False,
            )
        if civ.remote_id and rig_civ_port > 0:
            civ.send_untracked(
                (args.host, rig_civ_port),
                wire.disconnect(0, civ.local_id, civ.remote_id),
                verbose=False,
            )
        if ctrl.remote_id:
            ctrl.send_untracked(ctrl_addr, wire.disconnect(0, ctrl.local_id, ctrl.remote_id), verbose=False)
        ctrl.close()
        civ.close()
        audio.close()


if __name__ == "__main__":
    raise SystemExit(main())
