import json
import math
import tempfile
import unittest
from pathlib import Path

import build_icon_embeddings as builder


class BuildIconEmbeddingsTests(unittest.TestCase):
    def test_round_trip_binary_and_l2_normalization(self) -> None:
        raw = [
            ("karpuz", [3.0, 4.0, 0.0]),
            ("üzüm", [0.0, 0.0, 5.0]),
        ]
        blob = builder.build_binary_bytes(raw)
        self.assertEqual(blob[:4], b"ICN1")

        dim, items = builder.read_binary_bytes(blob)
        self.assertEqual(dim, 3)
        self.assertEqual([lbl for lbl, _ in items], ["KARPUZ", "ÜZÜM"])
        k_vec = items[0][1]
        self.assertAlmostEqual(k_vec[0], 0.6, places=5)
        self.assertAlmostEqual(k_vec[1], 0.8, places=5)
        norm = math.sqrt(sum(v * v for v in k_vec))
        self.assertAlmostEqual(norm, 1.0, places=5)

    def test_rejects_mismatched_dimensions(self) -> None:
        with self.assertRaises(ValueError):
            builder.build_binary_bytes([("ELMA", [1.0, 0.0]), ("ARMUT", [1.0, 0.0, 0.0])])

    def test_cli_builds_and_inspects_icn1(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "emb.json"
            out = root / "icon_embeddings.bin"
            src.write_text(json.dumps({"elma": [1.0, 0.0], "çilek": [0.0, 2.0]}), encoding="utf-8")
            self.assertEqual(builder.main(["--from-json", str(src), "--out", str(out)]), 0)
            self.assertTrue(out.is_file())
            self.assertEqual(builder.main(["--inspect", str(out)]), 0)


if __name__ == "__main__":
    unittest.main()
