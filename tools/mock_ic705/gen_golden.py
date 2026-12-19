"""生成跨语言黄金包：Kotlin 侧 WireGoldenTest 断言同一份字节。

跑法：python tools/mock_ic705/gen_golden.py
"""

from __future__ import annotations

import wire

L, R, T = 0x11223344, 0x55667788, 0x0A0B0C0D
civ = wire.civ_frame(0x05, wire.bcd_freq(14_074_000),
                     to_=wire.ADDR_IC705, from_=wire.ADDR_CONTROLLER)

print("login     ", wire.login(L, R, 9, 0x1234, T, "user", "pass", "IC705Android").hex())
print("token_cfm ", wire.token(0x02, L, R, 3, 0x1234, T).hex())
print("conninfo  ", wire.conninfo(L, R, 1, 0x1234, T, bytes([0, 0x11, 0x22, 0x33, 0x44, 0x55]),
                                    "phone", "user", 50001, 50002).hex())
print("status    ", wire.status(L, R, 0, 1, 50001, 50002).hex())
print("wrap_civ  ", wire.wrap_civ(civ, L, R, 0xBEEF).hex())
print("audio     ", wire.audio(bytes(range(16)), 3, L, R).hex())
print("open_civ  ", wire.open_close_civ(True, L, R, 4).hex())
print("close_civ ", wire.open_close_civ(False, L, R, 5).hex())
print("passcode  ", wire.passcode("pass").hex())
