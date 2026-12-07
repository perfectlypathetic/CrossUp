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


V292_SAMPLE_LOG = """\
12-06 18:14:09.801 I [w-4] ====: [A#31] ========== ANALİZ #31 (GameController) ==========
12-06 18:14:09.808 D [w-4] GridParser: [A#31] parse başladı: ekran 1440x2304
12-06 18:14:10.115 I [w-4] GridParser: [A#31] ızgara sınırları (çizgi): üst=427 sol=230 sağ=1210 alt=1687 hücre=140.00px satır=4 sütun=5 küme=5
12-06 18:14:10.156 I [w-4] GridParser: [A#31] Izgara okundu: 4 satır x 5 sütun, 4 yuva
             1  2  3  4  5
        r1  [#][#][#][#][#]
        r2  [#] ?  .  .  .
        r3  [#] . [#] ?  ?
        r4  [#] .  .  .  .
        yuva ipucu(1,2) ↓ uzunluk=3 hücreler=(2,2)..(4,2)
        yuva ipucu(2,1) → uzunluk=4 hücreler=(2,2)..(2,5)
        yuva ipucu(3,3) → uzunluk=2 hücreler=(3,4)..(3,5)
        yuva ipucu(4,1) → uzunluk=4 hücreler=(4,2)..(4,5)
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

    def test_parses_v292_log_with_question_tiles_and_overlays(self) -> None:
        fixture = extractor.parse_board_from_log(
            V292_SAMPLE_LOG,
            name="tablet_v292",
            analysis_id=31,
            occurrence_index=0,
        )
        self.assertEqual(fixture["left"], 230)
        self.assertEqual(fixture["top"], 427)
        self.assertEqual(fixture["cellSize"], 140)
        self.assertEqual(fixture["grid"], ["CCCCC", "CF...", "C.CFF", "C...."])
        slots = {(s["dir"], s["r"], s["c"], s["len"]) for s in fixture["expectedSlots"]}
        self.assertEqual(
            slots,
            {
                ("DOWN", 0, 1, 3),
                ("ACROSS", 1, 0, 4),
                ("ACROSS", 2, 2, 2),
                ("ACROSS", 3, 0, 4),
            },
        )

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            log_file = root / "v292.txt"
            out_file = root / "v292.json"
            log_file.write_text(V292_SAMPLE_LOG, encoding="utf-8")
            rc = extractor.main([
                "--from-log", str(log_file),
                "--analysis-id", "31",
                "--first",
                "--name", "tablet_v292",
                "--top-banner", '{"topOffPx":18,"coverPct":80,"color":"0xF4E4C8"}',
                "--out", str(out_file),
            ])
            self.assertEqual(rc, 0)
            loaded = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(loaded["topBanner"]["coverPct"], 80)


if __name__ == "__main__":
    unittest.main()
