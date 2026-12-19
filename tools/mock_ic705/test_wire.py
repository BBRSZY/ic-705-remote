"""wire.py 的逐字节断言：这些字节一旦错，真实电台会静默错误或直接不理。

跑法：python tools/mock_ic705/test_wire.py
"""

from __future__ import annotations

import struct
import unittest

import wire


class BcdTest(unittest.TestCase):
    def test_frequency_14074000(self) -> None:
        self.assertEqual(wire.bcd_freq(14_074_000), bytes([0x00, 0x40, 0x07, 0x14, 0x00]))
        self.assertEqual(wire.bcd_freq_decode(bytes([0x00, 0x40, 0x07, 0x14, 0x00])), 14_074_000)

    def test_level_is_four_decimal_digits(self) -> None:
        self.assertEqual(wire.bcd_level(255), bytes([0x02, 0x55]))
        self.assertEqual(wire.bcd_level(100), bytes([0x01, 0x00]))
        self.assertEqual(wire.bcd_level(7), bytes([0x00, 0x07]))
        self.assertEqual(wire.bcd_level_decode(bytes([0x02, 0x55])), 255)
        self.assertEqual(wire.bcd_level_decode(bytes([0x01, 0x00])), 100)

    def test_level_rejects_bad_nibble(self) -> None:
        with self.assertRaises(ValueError):
            wire.bcd_level_decode(bytes([0x0A, 0x00]))


class PacketLayoutTest(unittest.TestCase):
    def test_wrap_civ_header(self) -> None:
        civ = bytes([0xFE, 0xFE, 0xA4, 0xE0, 0x03, 0xFD])
        packet = wire.wrap_civ(civ, 0x11223344, 0x55667788, 0xBEEF)
        self.assertEqual(len(packet), 0x15 + len(civ))
        self.assertEqual(struct.unpack_from("<I", packet, 0)[0], len(packet))
        self.assertEqual(packet[0x10], 0xC1)
        self.assertEqual(struct.unpack_from("<H", packet, 0x11)[0], len(civ))  # civLen 小端
        self.assertEqual(struct.unpack_from(">H", packet, 0x13)[0], 0xBEEF)   # seq 大端
        self.assertEqual(packet[0x15:], civ)

    def test_audio_length_is_big_endian(self) -> None:
        pcm = bytes(480)
        packet = wire.audio(pcm, 7, 0x11223344, 0x55667788)
        self.assertEqual(len(packet), 0x18 + len(pcm))
        self.assertEqual(struct.unpack_from(">H", packet, 0x16)[0], len(pcm))
        self.assertEqual(wire.parse_audio(packet), pcm)

    def test_login_has_0x70_length_field(self) -> None:
        packet = wire.login(0x11223344, 0x55667788, 9, 0x1234, 0, "user", "pass", "IC705Android")
        self.assertEqual(len(packet), wire.LOGIN)
        self.assertEqual(struct.unpack_from(">H", packet, 18)[0], 0x70)

    def test_conninfo_ports(self) -> None:
        packet = wire.conninfo(0x11223344, 0x55667788, 1, 0x1234, 0,
                               b"\x00\x11\x22\x33\x44\x55", "phone", "user", 50001, 50002)
        self.assertEqual(len(packet), wire.CONNINFO)
        self.assertEqual(struct.unpack_from(">I", packet, 0x7C)[0], 50001)
        self.assertEqual(struct.unpack_from(">I", packet, 0x80)[0], 50002)
        self.assertEqual(struct.unpack_from(">I", packet, 0x74)[0], wire.SAMPLE_RATE)

    def test_status_ports(self) -> None:
        packet = wire.status(0x11223344, 0x55667788, 0, 2, 50001, 50002)
        self.assertEqual(struct.unpack_from(">I", packet, 0x30)[0], 0)
        self.assertEqual(struct.unpack_from(">H", packet, 0x42)[0], 50001)
        self.assertEqual(struct.unpack_from(">H", packet, 0x46)[0], 50002)

    def test_scope_frame_payload(self) -> None:
        amplitudes = bytes([80] * wire.SCOPE_POINTS)
        frame = wire.scope_frame(list(amplitudes), 7_074_000, 100_000)
        self.assertEqual(frame[:6], bytes([0xFE, 0xFE, wire.ADDR_CONTROLLER, wire.ADDR_IC705,
                                          0x27, 0x00]))
        payload = frame[6:-1]
        self.assertEqual(len(payload), 15 + wire.SCOPE_POINTS)
        self.assertEqual(payload[1:3], bytes([0x01, 0x01]))
        self.assertEqual(wire.bcd_freq_decode(payload, 4, 5), 7_074_000)
        self.assertEqual(wire.bcd_freq_decode(payload, 9, 5), 100_000)
        self.assertEqual(payload[15:], amplitudes)


if __name__ == "__main__":
    unittest.main()
