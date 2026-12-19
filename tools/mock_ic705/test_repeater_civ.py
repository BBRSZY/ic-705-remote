import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import wire
from ic705_mock import MockIc705


class RepeaterCivTests(unittest.TestCase):

    def _run_cmd(self, mock: MockIc705, cmd: int, sub: int | None = None, data: bytes = b""):
        sent = []
        mock.send_civ = lambda b: sent.append(b)
        mock.handle_civ_command(cmd, sub, data)
        self.assertTrue(sent, f"expected reply for {cmd:02X}")
        return wire.parse_civ_stream(sent[-1])[0]

    def test_vhf_uhf_offsets_and_duplex(self) -> None:
        mock = MockIc705("127.0.0.1", 51600)
        c, s, d = self._run_cmd(mock, 0x0F, data=bytes([0x11]))
        self.assertEqual(c, 0xFB)
        c, s, d = self._run_cmd(mock, 0x0F)
        self.assertEqual((c, d), (0x0F, bytes([0x11])))

        for offset in (600_000, 5_000_000):
            c, _, _ = self._run_cmd(mock, 0x0D, data=wire.bcd_freq(offset))
            self.assertEqual(c, 0xFB)
            c, _, d = self._run_cmd(mock, 0x0C)
            self.assertEqual(c, 0x0C)
            self.assertEqual(wire.bcd_freq_decode(d, 0, 5), offset)

    def test_four_tone_modes_and_subcommands(self) -> None:
        mock = MockIc705("127.0.0.1", 51600)
        for sub, val in ((0x42, 1), (0x43, 1), (0x4B, 1), (0x42, 0)):
            c, _, _ = self._run_cmd(mock, 0x16, sub=sub, data=bytes([val]))
            self.assertEqual(c, 0xFB)
            c, rs, d = self._run_cmd(mock, 0x16, sub=sub)
            self.assertEqual((c, rs, d), (0x16, sub, bytes([val])))

        # 0x1B 00/01 (TONE/TSQL 88.5 Hz -> 00 08 85) & 0x1B 02 (DTCS 023 N/R -> 01 00 23)
        self.assertEqual(self._run_cmd(mock, 0x1B, sub=0x00, data=bytes([0x00, 0x08, 0x85]))[0], 0xFB)
        self.assertEqual(self._run_cmd(mock, 0x1B, sub=0x00), (0x1B, 0x00, bytes([0x00, 0x08, 0x85])))

        self.assertEqual(self._run_cmd(mock, 0x1B, sub=0x02, data=bytes([0x01, 0x00, 0x23]))[0], 0xFB)
        self.assertEqual(self._run_cmd(mock, 0x1B, sub=0x02), (0x1B, 0x02, bytes([0x01, 0x00, 0x23])))

    def test_readonly_memory_channel_and_reject_writes(self) -> None:
        mock = MockIc705("127.0.0.1", 51600)
        # 正常信道 0/1
        c, sub, d = self._run_cmd(mock, 0x1A, sub=0x00, data=bytes([0x00, 0x00, 0x01]))
        self.assertEqual((c, sub), (0x1A, 0x00))
        self.assertEqual(wire.bcd_freq_decode(d, 4, 5), 439_460_000)

        # 空信道 0/9 -> 0xFF
        c, sub, d = self._run_cmd(mock, 0x1A, sub=0x00, data=bytes([0x00, 0x00, 0x09]))
        self.assertEqual((c, sub), (0x1A, 0x00))
        self.assertEqual(d[3], 0xFF)

        # 写存储信道或 0x09/0x0A/0x0B 必须被拒绝 (0xFA)
        self.assertEqual(self._run_cmd(mock, 0x1A, sub=0x00, data=bytes([0x00, 0x00, 0x01, 0x00]))[0], 0xFA)
        for forbidden in (0x09, 0x0A, 0x0B):
            self.assertEqual(self._run_cmd(mock, forbidden)[0], 0xFA)


if __name__ == "__main__":
    unittest.main()
