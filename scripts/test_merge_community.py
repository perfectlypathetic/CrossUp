import json
import os
import tempfile
import unittest

import merge_community as mc


class MergeCommunityTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.main_path = os.path.join(self.root, "clues.json")
        self.sub_dir = os.path.join(self.root, "submissions")
        self.quar_dir = os.path.join(self.root, "quarantine")
        self.tdk_path = os.path.join(self.root, "tdk.txt")
        os.makedirs(self.sub_dir, exist_ok=True)
        with open(self.tdk_path, "w", encoding="utf-8") as f:
            f.write("KALEM\tyazma araci\nEV\tmesken\nDENİZ\tbuyuk su\n")

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_merges_valid_words_and_filters_invalid_and_unknown_tdk(self) -> None:
        sub_file = os.path.join(self.sub_dir, "dev1.json")
        visual_key = ("10" * 128) + "@100"
        with open(sub_file, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "v": 3,
                    "clues": {
                        "TXT:YAZMA ARACI": ["KALEM", "SAHTEKELİME", "123", "A".repeat(15) if False else "AAAAAAAAAAAAAAA"],
                        visual_key: ["EV", "DENİZ"],
                        "BAD_KEY": ["KALEM"],
                    },
                },
                f,
                ensure_ascii=False,
            )

        stats = mc.merge_directory(
            main_path=self.main_path,
            sub_glob=os.path.join(self.sub_dir, "*.json"),
            quarantine_dir=self.quar_dir,
            tdk_path=self.tdk_path,
        )

        self.assertEqual(stats["submissions"], 1)
        self.assertEqual(stats["added"], 3)
        self.assertEqual(stats["rejectedWords"], 3)
        self.assertEqual(stats["quarantinedFiles"], 1)
        self.assertFalse(os.path.exists(sub_file))
        self.assertEqual(len(os.listdir(self.quar_dir)), 1)

        with open(self.main_path, "r", encoding="utf-8") as f:
            merged = json.load(f)
        self.assertEqual(merged["clues"]["TXT:YAZMA ARACI"], ["KALEM"])
        self.assertEqual(merged["clues"][visual_key], ["DENİZ", "EV"])

    def test_quarantines_corrupt_json_and_oversized_submission(self) -> None:
        corrupt = os.path.join(self.sub_dir, "bad.json")
        with open(corrupt, "w", encoding="utf-8") as f:
            f.write("{corrupt")

        oversized = os.path.join(self.sub_dir, "spam.json")
        clues = {f"TXT:CLUE {i}": ["EV"] for i in range(mc.MAX_CLUES_PER_SUBMISSION + 5)}
        with open(oversized, "w", encoding="utf-8") as f:
            json.dump({"v": 3, "clues": clues}, f)

        stats = mc.merge_directory(
            main_path=self.main_path,
            sub_glob=os.path.join(self.sub_dir, "*.json"),
            quarantine_dir=self.quar_dir,
            tdk_path=self.tdk_path,
        )

        self.assertEqual(stats["submissions"], 2)
        self.assertEqual(stats["added"], 0)
        self.assertEqual(stats["quarantinedFiles"], 2)
        self.assertEqual(len(os.listdir(self.quar_dir)), 2)

    def test_accepts_large_real_submission_over_old_500_limit(self) -> None:
        large_sub = os.path.join(self.sub_dir, "real_device.json")
        clues = {f"TXT:CLUE {i}": ["EV"] for i in range(6000)}
        with open(large_sub, "w", encoding="utf-8") as f:
            json.dump({"v": 3, "clues": clues}, f)

        stats = mc.merge_directory(
            main_path=self.main_path,
            sub_glob=os.path.join(self.sub_dir, "*.json"),
            quarantine_dir=self.quar_dir,
            tdk_path=self.tdk_path,
        )

        self.assertEqual(stats["submissions"], 1)
        self.assertEqual(stats["quarantinedFiles"], 0)
        self.assertEqual(stats["clueCount"], 6000)


if __name__ == "__main__":
    unittest.main()
