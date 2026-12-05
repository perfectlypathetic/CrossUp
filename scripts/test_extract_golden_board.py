import json
import tempfile
import unittest
from pathlib import Path

import extract_golden_board as extractor


SAMPLE_LOG = """\
Ekran       : 1440x2304 dpi=320 yoğunluk=2.0
==================== ANALİZ #1 (GameController) ====================
05-05 10:12:00.000 I [Default] Game: tahta (okunan harflerle):
      1  2  3  4  5
r1   [#][#][#][#][#]
r2   [#] K  A  .  . 
r3   [#] . [#] .  . 
r4   [#] .  .  .  . 
05-05 10:12:00.100 I [Default] Clue: →(2,1) desen=KA?? → çözdü
05-05 10:12:00.110 I [Default] Clue: ↓(1,2) desen=K?? → çözdü
"""


class ExtractGoldenBoardTests(unittest.TestCase):
    def test_parses_log_board_and_slots(self) -> None:
        fixture = extractor.parse_board_from_log(SAMPLE_LOG, name="tablet_sample")
        self.assertEqual(fixture["name"], "tablet_sample")
        self.assertEqual(fixture["rows"], 4)
        self.assertEqual(fixture["cols"], 5)
        self.assertEqual(fixture["srcWidth"], 1440)
        self.assertEqual(fixture["srcHeight"], 2304)
        self.assertEqual(fixture["grid"], ["CCCCC", "CFF..", "C.C..", "C...."])
        slots = {(s["dir"], s["r"], s["c"], s["len"]) for s in fixture["expectedSlots"]}
        self.assertIn(("ACROSS", 1, 0, 4), slots)
        self.assertIn(("DOWN", 0, 1, 3), slots)

    def test_cli_writes_valid_json(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            log_file = root / "crossup_log.txt"
            out_file = root / "out" / "board.json"
            log_file.write_text(SAMPLE_LOG, encoding="utf-8")
            rc = extractor.main([
                "--from-log", str(log_file),
                "--name", "cli_board",
                "--out", str(out_file),
            ])
            self.assertEqual(rc, 0)
            loaded = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(loaded["name"], "cli_board")
            self.assertEqual(len(loaded["grid"]), 4)


if __name__ == "__main__":
    unittest.main()
