#!/usr/bin/env python3
"""
CrossUp TFLite / MobileCLIP resimli ipucu gömü indeksi (ICN1) oluşturucu.

Kullanım:
  1) Önceden çıkarılmış JSON gömü sözlüğünden ikili indeks derleme:
     python3 scripts/build_icon_embeddings.py --from-json embeddings.json --out app/src/main/assets/icon_embeddings.bin
  2) Mevcut ikili indeksi inceleme / doğrulama:
     python3 scripts/build_icon_embeddings.py --inspect app/src/main/assets/icon_embeddings.bin
"""

from __future__ import annotations

import argparse
import json
import math
import struct
import sys
from pathlib import Path
from typing import Dict, List, Tuple

MAGIC = b"ICN1"
FORMAT_VERSION = 1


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
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, dict):
        if "items" in data and isinstance(data["items"], list):
            return [(str(x["label"]), list(x["vec"])) for x in data["items"]]
        return [(str(k), list(v)) for k, v in data.items()]
    if isinstance(data, list):
        return [(str(x["label"]), list(x["vec"])) for x in data]
    raise ValueError("Desteklenmeyen JSON yapısı; nesne veya liste bekleniyor")


def main(argv: List[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="CrossUp ICN1 ikon gömü indeksi aracı")
    parser.add_argument("--from-json", type=Path, help="Etiket->vektör JSON dosyası")
    parser.add_argument("--out", type=Path, help="Çıktı ICN1 dosyası (ör. icon_embeddings.bin)")
    parser.add_argument("--inspect", type=Path, help="Mevcut ICN1 dosyasını incele")
    args = parser.parse_args(argv)

    if args.inspect:
        dim, items = read_binary_bytes(args.inspect.read_bytes())
        print(f"ICN1 v{FORMAT_VERSION}: dim={dim}, count={len(items)}")
        for lbl, _ in items[:10]:
            print(f"  - {lbl}")
        return 0

    if not args.from_json or not args.out:
        parser.error("--from-json ve --out birlikte veya --inspect verilmelidir")

    items = items_from_json_file(args.from_json)
    blob = build_binary_bytes(items)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(blob)
    print(f"ICN1 yazıldı: {args.out} ({len(items)} girdi, {len(blob)} byte)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
