import gzip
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

    def test_merges_from_v5_gzip_backup_with_tdk_dedup_and_cap(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            backups = root / "backups"
            backups.mkdir()
            tdk = root / "tdk.txt"
            tdk.write_text("ELMA\tmeyve\nKİRAZ\tmeyve\n", encoding="utf-8")

            out = root / "icon_embeddings.bin"
            out.write_bytes(builder.build_binary_bytes([("elma", [1.0, 0.0, 0.0])]))

            payload = {
                "v": 5,
                "learnedIcons": {
                    "dim": 3,
                    "items": [
                        {"label": "elma", "vec": [0.999, 0.01, 0.0]},      # near-duplicate
                        {"label": "elma", "vec": [0.0, 1.0, 0.0]},        # distinct vector for ELMA
                        {"label": "kiraz", "vec": [0.0, 0.0, 3.0]},       # valid new label
                        {"label": "uydurma", "vec": [0.5, 0.5, 0.5]},     # filtered out by TDK
                        {"label": "kiraz", "vec": [1.0, 1.0]},            # wrong dim -> skipped safely
                    ],
                },
            }
            gz_path = backups / "crossup_backup.json.gz"
            gz_path.write_bytes(gzip.compress(json.dumps(payload).encode("utf-8")))

            rc = builder.main([
                "--from-backup", str(backups),
                "--merge-existing", str(out),
                "--tdk", str(tdk),
                "--max-per-label", "2",
                "--out", str(out),
                "--allow-empty",
            ])
            self.assertEqual(rc, 0)
            dim, merged = builder.read_binary_bytes(out.read_bytes())
            self.assertEqual(dim, 3)
            labels = [lbl for lbl, _ in merged]
            self.assertEqual(labels, ["ELMA", "ELMA", "KİRAZ"])

            # Idempotent re-run leaves binary untouched and returns 0
            mtime_before = out.stat().st_mtime_ns
            rc2 = builder.main([
                "--from-backup", str(backups),
                "--merge-existing", str(out),
                "--tdk", str(tdk),
                "--max-per-label", "2",
                "--out", str(out),
                "--allow-empty",
            ])
            self.assertEqual(rc2, 0)
            self.assertEqual(out.stat().st_mtime_ns, mtime_before)

    def test_allow_empty_exits_cleanly_when_backup_has_no_learned_icons(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            backup = root / "empty.json.gz"
            out = root / "icon_embeddings.bin"
            payload = {"v": 5, "learnedIcons": {"dim": 1000, "items": []}}
            backup.write_bytes(gzip.compress(json.dumps(payload).encode("utf-8")))

            rc = builder.main(["--from-backup", str(backup), "--out", str(out), "--allow-empty"])
            self.assertEqual(rc, 0)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
