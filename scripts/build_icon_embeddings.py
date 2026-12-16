#!/usr/bin/env python3
"""
CrossUp TFLite / MobileCLIP resimli ipucu gömü indeksi (ICN1) oluşturucu.

Kullanım:
  1) Önceden çıkarılmış JSON gömü sözlüğünden ikili indeks derleme:
     python3 scripts/build_icon_embeddings.py --from-json embeddings.json --out app/src/main/assets/icon_embeddings.bin
  2) v5 topluluk yedeklerinden (.json / .json.gz) öğrenilen gömüleri mevcut ICN1 ile birleştirme:
     python3 scripts/build_icon_embeddings.py --from-backup community/backups \\
       --merge-existing app/src/main/assets/icon_embeddings.bin \\
       --tdk app/src/main/assets/tdk.txt --out app/src/main/assets/icon_embeddings.bin --allow-empty
  3) Mevcut ikili indeksi inceleme / doğrulama:
     python3 scripts/build_icon_embeddings.py --inspect app/src/main/assets/icon_embeddings.bin
"""

from __future__ import annotations

import argparse
import gzip
import json
import math
import struct
import sys
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

MAGIC = b"ICN1"
FORMAT_VERSION = 1
DEFAULT_MAX_PER_LABEL = 8
DEFAULT_DUP_COSINE = 0.96


def normalize_label(label: str) -> str:
    return (
        label.strip()
        .replace("i", "İ")
        .replace("ı", "I")
        .upper()
    )


def l2_normalize(vec: List[float]) -> List[float]:
    if not vec:
        raise ValueError("Boş vektör L2-normalize edilemez")
    sq = sum(float(v) * float(v) for v in vec)
    if sq <= 1e-12 or not math.isfinite(sq):
        raise ValueError("Sıfır veya sonsuz vektör L2-normalize edilemez")
    inv = 1.0 / math.sqrt(sq)
    return [float(v) * inv for v in vec]


def dot(a: List[float], b: List[float]) -> float:
    return sum(x * y for x, y in zip(a, b))


def is_gzip_bytes(blob: bytes) -> bool:
    return len(blob) >= 2 and blob[0] == 0x1F and blob[1] == 0x8B


def read_json_payload(path: Path) -> object:
    raw = path.read_bytes()
    text = gzip.decompress(raw).decode("utf-8") if is_gzip_bytes(raw) else raw.decode("utf-8")
    return json.loads(text)


def load_tdk_words(path: Path) -> Set[str]:
    words: Set[str] = set()
    with path.open("r", encoding="utf-8") as fh:
        for line in fh:
            word = line.split("\t", 1)[0].strip()
            norm = normalize_label(word)
            if len(norm) >= 2:
                words.add(norm)
    return words


def collect_backup_files(paths: List[Path]) -> List[Path]:
    collected: List[Path] = []
    for p in paths:
        if p.is_dir():
            for child in sorted(p.iterdir()):
                if child.is_file() and (child.name.endswith(".json") or child.name.endswith(".json.gz")):
                    collected.append(child)
        elif p.is_file():
            collected.append(p)
    return collected


def items_from_backup_file(path: Path) -> List[Tuple[str, List[float]]]:
    """v5 yedek/bulut JSON(.gz) dosyasından `learnedIcons.items` gömülerini okur."""
    data = read_json_payload(path)
    if not isinstance(data, dict):
        return []
    learned = data.get("learnedIcons")
    if not isinstance(learned, dict):
        return []
    items = learned.get("items")
    if not isinstance(items, list):
        return []
    out: List[Tuple[str, List[float]]] = []
    for x in items:
        if isinstance(x, dict) and "label" in x and isinstance(x.get("vec"), list):
            out.append((str(x["label"]), list(x["vec"])))
    return out


def build_binary_bytes(items: List[Tuple[str, List[float]]]) -> bytes:
    """Etiket + vektör çiftlerini VectorIconIndex ICN1 ikili biçiminde kodlar."""
    clean: List[Tuple[str, List[float]]] = []
    dim: int | None = None
    for raw_label, raw_vec in items:
        label = normalize_label(raw_label)
        if len(label) < 2:
            continue
        vec = l2_normalize([float(x) for x in raw_vec])
        if dim is None:
            dim = len(vec)
        elif len(vec) != dim:
            raise ValueError(
                f"Vektör boyutu uyuşmuyor: '{label}' için {len(vec)}, beklenen {dim}"
            )
        clean.append((label, vec))

    if dim is None or not clean:
        raise ValueError("İndekslenecek geçerli gömü girdisi bulunamadı")

    chunks = [MAGIC, struct.pack(">III", FORMAT_VERSION, dim, len(clean))]
    for label, vec in clean:
        encoded = label.encode("utf-8")
        if len(encoded) > 65535:
            raise ValueError(f"Etiket UTF-8 uzunluğu 65535 byte sınırını aşıyor: {label}")
        chunks.append(struct.pack(">H", len(encoded)))
        chunks.append(encoded)
        chunks.append(struct.pack(f">{dim}f", *vec))
    return b"".join(chunks)


def read_binary_bytes(blob: bytes) -> Tuple[int, List[Tuple[str, List[float]]]]:
    """ICN1 ikili indeksini okur ve (dim, [(label, vec), ...]) döndürür."""
    if len(blob) < 16 or blob[:4] != MAGIC:
        raise ValueError("Geçersiz ICN1 başlığı")
    version, dim, count = struct.unpack(">III", blob[4:16])
    if version != FORMAT_VERSION:
        raise ValueError(f"Desteklenmeyen ICN1 sürümü: {version}")
    if dim <= 0 or count < 0:
        raise ValueError(f"Geçersiz başlık değerleri: dim={dim}, count={count}")

    pos = 16
    items: List[Tuple[str, List[float]]] = []
    vec_size = dim * 4
    for _ in range(count):
        if pos + 2 > len(blob):
            raise ValueError("Beklenmeyen dosya sonu (etiket uzunluğu)")
        (slen,) = struct.unpack(">H", blob[pos : pos + 2])
        pos += 2
        if pos + slen + vec_size > len(blob):
            raise ValueError("Beklenmeyen dosya sonu (gömü verisi)")
        label = blob[pos : pos + slen].decode("utf-8")
        pos += slen
        vec = list(struct.unpack(f">{dim}f", blob[pos : pos + vec_size]))
        pos += vec_size
        items.append((label, vec))
    return dim, items


def items_from_json_file(path: Path) -> List[Tuple[str, List[float]]]:
    data = read_json_payload(path)
    if isinstance(data, dict):
        if "items" in data and isinstance(data["items"], list):
            return [(str(x["label"]), list(x["vec"])) for x in data["items"]]
        return [(str(k), list(v)) for k, v in data.items()]
    if isinstance(data, list):
        return [(str(x["label"]), list(x["vec"])) for x in data]
    raise ValueError("Desteklenmeyen JSON yapısı; nesne veya liste bekleniyor")


def merge_embeddings(
    existing: List[Tuple[str, List[float]]],
    incoming: List[Tuple[str, List[float]]],
    dup_cosine: float = DEFAULT_DUP_COSINE,
    max_per_label: int = DEFAULT_MAX_PER_LABEL,
    allowed_labels: Optional[Set[str]] = None,
) -> Tuple[List[Tuple[str, List[float]]], int, Dict[str, int]]:
    """Mevcut ICN1 girdilerini koruyarak yeni öğrenilen gömüleri tekilleştirip birleştirir."""
    stats = {
        "added": 0,
        "skipped_tdk": 0,
        "skipped_dim": 0,
        "skipped_dup": 0,
        "skipped_invalid": 0,
    }
    merged: List[Tuple[str, List[float]]] = []
    target_dim: Optional[int] = None

    for raw_label, raw_vec in existing:
        label = normalize_label(raw_label)
        if len(label) < 2:
            continue
        try:
            vec = l2_normalize([float(x) for x in raw_vec])
        except (ValueError, TypeError):
            continue
        if target_dim is None:
            target_dim = len(vec)
        elif len(vec) != target_dim:
            continue
        merged.append((label, vec))

    for raw_label, raw_vec in incoming:
        label = normalize_label(raw_label)
        if len(label) < 2:
            stats["skipped_invalid"] += 1
            continue
        if allowed_labels is not None and label not in allowed_labels:
            stats["skipped_tdk"] += 1
            continue
        try:
            vec = l2_normalize([float(x) for x in raw_vec])
        except (ValueError, TypeError):
            stats["skipped_invalid"] += 1
            continue
        if target_dim is None:
            target_dim = len(vec)
        elif len(vec) != target_dim:
            stats["skipped_dim"] += 1
            continue

        same_indices = [idx for idx, (lbl, _) in enumerate(merged) if lbl == label]
        if any(dot(vec, merged[idx][1]) >= dup_cosine for idx in same_indices):
            stats["skipped_dup"] += 1
            continue
        if max_per_label > 0 and len(same_indices) >= max_per_label:
            merged.pop(same_indices[0])
        merged.append((label, vec))
        stats["added"] += 1

    return merged, stats["added"], stats


def _resolve_existing(merge_existing: Optional[Path]) -> List[Tuple[str, List[float]]]:
    if not merge_existing or not merge_existing.is_file():
        return []
    _, existing_items = read_binary_bytes(merge_existing.read_bytes())
    return existing_items


def _collect_incoming(args: argparse.Namespace) -> List[Tuple[str, List[float]]]:
    incoming: List[Tuple[str, List[float]]] = []
    if args.from_json:
        incoming.extend(items_from_json_file(args.from_json))
    if args.from_backup:
        for bf in collect_backup_files(args.from_backup):
            incoming.extend(items_from_backup_file(bf))
    return incoming


def main(argv: List[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="CrossUp ICN1 ikon gömü indeksi aracı")
    parser.add_argument("--from-json", type=Path, help="Etiket->vektör JSON dosyası")
    parser.add_argument(
        "--from-backup",
        type=Path,
        action="append",
        help="v5 topluluk yedek dosyası (.json/.json.gz) veya klasörü (birden çok verilebilir)",
    )
    parser.add_argument("--merge-existing", type=Path, help="Üzerine birleştirilecek mevcut ICN1 dosyası")
    parser.add_argument("--tdk", type=Path, help="Etiket doğrulaması için TDK sözlük dosyası")
    parser.add_argument("--max-per-label", type=int, default=DEFAULT_MAX_PER_LABEL)
    parser.add_argument("--dup-cosine", type=float, default=DEFAULT_DUP_COSINE)
    parser.add_argument("--allow-empty", action="store_true", help="Girdi yoksa hata vermeden çık")
    parser.add_argument("--out", type=Path, help="Çıktı ICN1 dosyası (ör. icon_embeddings.bin)")
    parser.add_argument("--inspect", type=Path, help="Mevcut ICN1 dosyasını incele")
    args = parser.parse_args(argv)

    if args.inspect:
        dim, items = read_binary_bytes(args.inspect.read_bytes())
        print(f"ICN1 v{FORMAT_VERSION}: dim={dim}, count={len(items)}")
        for lbl, _ in items[:10]:
            print(f"  - {lbl}")
        return 0

    if (not args.from_json and not args.from_backup) or not args.out:
        parser.error("--from-json / --from-backup ve --out birlikte veya --inspect verilmelidir")

    existing = _resolve_existing(args.merge_existing)
    incoming = _collect_incoming(args)

    if not args.from_backup and not args.merge_existing and args.tdk is None:
        blob = build_binary_bytes(incoming)
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_bytes(blob)
        print(f"ICN1 yazıldı: {args.out} ({len(incoming)} girdi, {len(blob)} byte)")
        return 0

    allowed = load_tdk_words(args.tdk) if args.tdk and args.tdk.is_file() else None
    merged, added, stats = merge_embeddings(
        existing=existing,
        incoming=incoming,
        dup_cosine=args.dup_cosine,
        max_per_label=args.max_per_label,
        allowed_labels=allowed,
    )

    if not merged:
        msg = "Birleştirilecek öğrenilen ikon gömüsü bulunamadı."
        if args.allow_empty:
            print(msg)
            return 0
        raise ValueError(msg)

    same_target = (
        args.merge_existing is not None
        and args.merge_existing.is_file()
        and args.merge_existing.resolve() == args.out.resolve()
    )
    if same_target and added == 0:
        print(f"ICN1 değişmedi ({len(merged)} girdi; yeni eklenen yok): {args.out}")
        return 0

    blob = build_binary_bytes(merged)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(blob)
    print(
        f"ICN1 yazıldı: {args.out} (toplam={len(merged)}, +yeni={added}, "
        f"dup={stats['skipped_dup']}, tdkRet={stats['skipped_tdk']}, {len(blob)} byte)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
