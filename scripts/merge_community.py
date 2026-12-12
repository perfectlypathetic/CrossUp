#!/usr/bin/env python3
"""
Topluluk ipucu moderasyon ve birleştirme betiği.

- community/submissions/*.json dosyalarını okur,
- İpucu anahtarı biçimini, kelime uzunluğunu (1..12), Türkçe büyük harf alfabesini ve
  (varsa) TDK sözlüğünü (3+ harfli kelimeler için) doğrular,
- Kötü biçimli, aşırı büyük veya geçersiz kayıtları community/quarantine/ altına ayırır,
- Geçerli yeni kelimeleri community/clues.json ile birleştirip sıralı yazar.
"""

from __future__ import annotations

import argparse
import datetime
import glob
import json
import os
import re
import sys
from typing import Dict, List, Optional, Set, Tuple

BITS = 256
MIN_WORD_LEN = 1
MAX_WORD_LEN = 12
MAX_CLUES_PER_SUBMISSION = 25000
MAX_WORDS_PER_SUBMISSION = 40000
MAX_WORDS_PER_CLUE = 20

TR_UPPER_RE = re.compile(r"^[A-ZÇĞİÖŞÜÂÎÛ]+$")
VISUAL_KEY_RE = re.compile(r"^[01]{256}@[0-9]+(?:#[0-9]{400})?$")

TR_LOWER_MAP = str.maketrans("ABCÇDEFGĞHIİJKLMNOÖPRSŞTUÜVYZÂÎÛ", "abcçdefgğhıijklmnoöprsştuüvyzâîû")
TR_FOLD_MAP = str.maketrans("çğıöşüâîû", "cgiosuaiu")


def fold_tr(word: str) -> str:
    return word.translate(TR_LOWER_MAP).lower().translate(TR_FOLD_MAP)


def load_tdk_words(tdk_path: str) -> Set[str]:
    valid: Set[str] = set()
    if not tdk_path or not os.path.isfile(tdk_path):
        return valid
    with open(tdk_path, "r", encoding="utf-8") as f:
        for line in f:
            if not line or line.startswith("#"):
                continue
            tab = line.find("\t")
            if tab <= 0:
                continue
            w = line[:tab].strip()
            if MIN_WORD_LEN <= len(w) <= MAX_WORD_LEN:
                valid.add(fold_tr(w))
    return valid


def is_valid_key(k: object) -> bool:
    if not isinstance(k, str):
        return False
    if k.startswith("TXT:"):
        letters = sum(1 for ch in k[4:] if ch.isalpha())
        return letters >= 3
    return bool(VISUAL_KEY_RE.match(k))


def is_valid_word(w: object, tdk_words: Set[str]) -> Tuple[bool, str, str]:
    if not isinstance(w, str):
        return False, "", "not_string"
    norm = w.strip()
    if not (MIN_WORD_LEN <= len(norm) <= MAX_WORD_LEN):
        return False, norm, "bad_length"
    if not TR_UPPER_RE.match(norm):
        return False, norm, "bad_charset"
    if len(norm) >= 3 and tdk_words and fold_tr(norm) not in tdk_words:
        return False, norm, "not_in_tdk"
    return True, norm, ""


def merge_directory(
    main_path: str = "community/clues.json",
    sub_glob: str = "community/submissions/*.json",
    quarantine_dir: str = "community/quarantine",
    tdk_path: str = "app/src/main/assets/tdk.txt",
    dry_run: bool = False,
) -> Dict[str, int]:
    tdk_words = load_tdk_words(tdk_path)
    merged: Dict[str, Set[str]] = {}

    if os.path.exists(main_path):
        with open(main_path, "r", encoding="utf-8") as f:
            obj = json.load(f)
        clues = obj.get("clues", obj) if isinstance(obj, dict) else {}
        if isinstance(clues, dict):
            for k, words in clues.items():
                if not is_valid_key(k) or not isinstance(words, list):
                    continue
                bucket = merged.setdefault(k, set())
                for w in words:
                    if isinstance(w, str):
                        s = w.strip()
                        if s:
                            bucket.add(s)

    sub_files = sorted(glob.glob(sub_glob))
    total_added = 0
    quarantined_files = 0
    rejected_words = 0

    for path in sub_files:
        file_reasons: List[str] = []
        rejected_entries: List[Dict[str, str]] = []
        accepted_in_file = 0

        try:
            with open(path, "r", encoding="utf-8") as f:
                raw_obj = json.load(f)
        except Exception as exc:
            raw_obj = None
            file_reasons.append(f"invalid_json: {exc}")

        clues = raw_obj.get("clues", raw_obj) if isinstance(raw_obj, dict) else None
        if raw_obj is not None and not isinstance(clues, dict):
            file_reasons.append("clues_not_object")

        if not file_reasons and isinstance(clues, dict):
            if len(clues) > MAX_CLUES_PER_SUBMISSION:
                file_reasons.append(f"too_many_clues:{len(clues)}")
            total_sub_words = sum(len(v) for v in clues.values() if isinstance(v, list))
            if total_sub_words > MAX_WORDS_PER_SUBMISSION:
                file_reasons.append(f"too_many_words:{total_sub_words}")

        if not file_reasons and isinstance(clues, dict):
            for k, words in clues.items():
                if not is_valid_key(k):
                    rejected_entries.append({"key": str(k)[:80], "word": "", "reason": "invalid_key"})
                    continue
                if not isinstance(words, list):
                    rejected_entries.append({"key": k[:80], "word": "", "reason": "words_not_list"})
                    continue
                if len(words) > MAX_WORDS_PER_CLUE:
                    rejected_entries.append({"key": k[:80], "word": "", "reason": "too_many_words_for_clue"})
                    continue
                for w in words:
                    ok, norm, reason = is_valid_word(w, tdk_words)
                    if not ok:
                        rejected_entries.append({"key": k[:80], "word": norm[:40], "reason": reason})
                        rejected_words += 1
                        continue
                    bucket = merged.setdefault(k, set())
                    if norm not in bucket:
                        bucket.add(norm)
                        total_added += 1
                    accepted_in_file += 1

        if (file_reasons or rejected_entries) and not dry_run:
            os.makedirs(quarantine_dir, exist_ok=True)
            base = os.path.basename(path)
            stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
            q_path = os.path.join(quarantine_dir, f"{stamp}_{base}")
            report = {
                "source": path,
                "quarantinedAt": stamp,
                "fileErrors": file_reasons,
                "acceptedWords": accepted_in_file,
                "rejectedEntries": rejected_entries[:200],
            }
            with open(q_path, "w", encoding="utf-8") as qf:
                json.dump(report, qf, ensure_ascii=False, indent=2)
            quarantined_files += 1

        if not dry_run:
            os.remove(path)

    if sub_files or not os.path.exists(main_path):
        sorted_clues = {k: sorted(merged[k]) for k in sorted(merged.keys()) if merged[k]}
        word_count = sum(len(v) for v in sorted_clues.values())
        out = {
            "v": 3,
            "updatedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "clueCount": len(sorted_clues),
            "wordCount": word_count,
            "clues": sorted_clues,
        }
        if not dry_run:
            os.makedirs(os.path.dirname(main_path) or ".", exist_ok=True)
            with open(main_path, "w", encoding="utf-8") as f:
                json.dump(out, f, ensure_ascii=False, separators=(",", ":"))
    else:
        word_count = sum(len(v) for v in merged.values())

    return {
        "submissions": len(sub_files),
        "added": total_added,
        "rejectedWords": rejected_words,
        "quarantinedFiles": quarantined_files,
        "clueCount": len([k for k, v in merged.items() if v]),
        "wordCount": word_count,
    }


def main(argv: Optional[List[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Validate and merge CrossUp community clue submissions.")
    p.add_argument("--main", default="community/clues.json")
    p.add_argument("--submissions", default="community/submissions/*.json")
    p.add_argument("--quarantine", default="community/quarantine")
    p.add_argument("--tdk-path", default="app/src/main/assets/tdk.txt")
    p.add_argument("--dry-run", action="store_true")
    args = p.parse_args(argv)

    stats = merge_directory(
        main_path=args.main,
        sub_glob=args.submissions,
        quarantine_dir=args.quarantine,
        tdk_path=args.tdk_path,
        dry_run=args.dry_run,
    )
    print(
        f"Merged {stats['submissions']} submission(s): +{stats['added']} new words, "
        f"rejected={stats['rejectedWords']}, quarantined={stats['quarantinedFiles']} "
        f"(total {stats['wordCount']} words, {stats['clueCount']} clues)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
