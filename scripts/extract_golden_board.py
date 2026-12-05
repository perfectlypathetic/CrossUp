#!/usr/bin/env python3
"""Extracts golden board test fixtures (app/src/test/resources/boards/*.json) from CrossUp logs or screenshots."""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any


DEFAULT_PALETTE = {
    "bg": "0xDCE8DC",
    "border": "0xADC4B2",
    "clue": "0xDBEDDE",
    "empty": "0xFEFEFE",
    "filled": "0xDFD9CE",
    "arrow": "0x6C9A78",
    "orange": "0xE6AD55",
}


def parse_board_from_log(log_text: str, analysis_index: int = -1, name: str = "extracted_board") -> dict[str, Any]:
    """Parses board dimensions, cell kinds, and slots from a CrossUp GameLog dump."""
    blocks = re.split(r"={5,}\s*ANALİZ\s*#\d+[^\n]*={5,}", log_text)
    section = blocks[analysis_index] if len(blocks) > 1 else log_text

    src_w, src_h = 1440, 2304
    m_screen = re.search(r"Ekran\s*:\s*(\d+)x(\d+)", log_text)
    if m_screen:
        src_w, src_h = int(m_screen.group(1)), int(m_screen.group(2))

    left, top, cell_size = 230, 427, 140
    m_bounds = re.search(r"ızgara[^:\n]*:\s*left=(\d+)\s+top=(\d+)\s+cell=(\d+)", section)
    if m_bounds:
        left, top, cell_size = int(m_bounds.group(1)), int(m_bounds.group(2)), int(m_bounds.group(3))

    board_match = re.search(
        r"tahta \(okunan harflerle\):\s*\n\s+[0-9\s]+\n((?:r\d+\s+[^\n]+\n?)+)",
        section,
    )
    if not board_match:
        raise ValueError("Log icinde 'tahta (okunan harflerle):' blogu bulunamadi.")

    grid_rows: list[str] = []
    for line in board_match.group(1).strip().splitlines():
        m_row = re.match(r"^r\d+\s{1,3}(.*)$", line)
        if not m_row:
            continue
        row_body = m_row.group(1)
        if not row_body.strip():
            continue
        chars = []
        pos = 0
        while pos < len(row_body):
            chunk = row_body[pos : pos + 3]
            if chunk == "[#]":
                chars.append("C")
                pos += 3
            elif chunk.strip() == ".":
                chars.append(".")
                pos += 3
            elif chunk.strip():
                chars.append("F")
                pos += 3
            else:
                pos += 1
        if chars:
            grid_rows.append("".join(chars))

    if not grid_rows:
        raise ValueError("Tahta satirlari ayrıştırılamadı.")

    rows = len(grid_rows)
    cols = len(grid_rows[0])

    arrows: list[dict[str, Any]] = []
    expected_slots: list[dict[str, Any]] = []
    seen_slots: set[tuple[str, int, int, int]] = set()
    for m_slot in re.finditer(r"(→|↓)\((\d+),(\d+)\)(?::(\d+))?(?:\s+desen=([A-ZÇĞİÖŞÜ?_]+))?", section):
        dir_str = "ACROSS" if m_slot.group(1) == "→" else "DOWN"
        r0 = int(m_slot.group(2)) - 1
        c0 = int(m_slot.group(3)) - 1
        length = int(m_slot.group(4)) if m_slot.group(4) else len(m_slot.group(5) or "")
        if length <= 0 or not (0 <= r0 < rows and 0 <= c0 < cols):
            continue
        key = (dir_str, r0, c0, length)
        if key not in seen_slots:
            seen_slots.add(key)
            arrows.append({"dir": dir_str, "r": r0, "c": c0})
            expected_slots.append({"dir": dir_str, "r": r0, "c": c0, "len": length})

    if not expected_slots:
        arrows, expected_slots = infer_slots_from_grid(grid_rows)

    return {
        "name": name,
        "palette": dict(DEFAULT_PALETTE),
        "rows": rows,
        "cols": cols,
        "srcWidth": src_w,
        "srcHeight": src_h,
        "cellSize": cell_size,
        "left": left,
        "top": top,
        "grid": grid_rows,
        "arrows": arrows,
        "expectedSlots": expected_slots,
    }


def infer_slots_from_grid(grid_rows: list[str]) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Infers across/down slots from clue cells bordering non-clue spans."""
    rows = len(grid_rows)
    cols = len(grid_rows[0]) if rows else 0
    arrows: list[dict[str, Any]] = []
    slots: list[dict[str, Any]] = []
    for r in range(rows):
        for c in range(cols):
            if grid_rows[r][c] != "C":
                continue
            if c + 1 < cols and grid_rows[r][c + 1] != "C":
                cc = c + 1
                while cc < cols and grid_rows[r][cc] != "C":
                    cc += 1
                arrows.append({"dir": "ACROSS", "r": r, "c": c})
                slots.append({"dir": "ACROSS", "r": r, "c": c, "len": cc - (c + 1)})
            if r + 1 < rows and grid_rows[r + 1][c] != "C":
                rr = r + 1
                while rr < rows and grid_rows[rr][c] != "C":
                    rr += 1
                arrows.append({"dir": "DOWN", "r": r, "c": c})
                slots.append({"dir": "DOWN", "r": r, "c": c, "len": rr - (r + 1)})
    return arrows, slots


def parse_board_from_image(image_path: Path, cols: int, name: str) -> dict[str, Any]:
    """Extracts approximate grid metadata from a screenshot when Pillow is installed."""
    try:
        from PIL import Image  # type: ignore
    except ImportError as exc:
        raise RuntimeError(
            "Ekran goruntusunden cikarmak icin Pillow gerekli ('pip install pillow') veya --from-log kullanin."
        ) from exc

    img = Image.open(image_path).convert("RGB")
    w, h = img.size
    cell_size = max(40, int(w * 0.68) // cols)
    left = (w - cols * cell_size) // 2
    top = int(h * 0.185)
    rows = max(5, min(11, int(h * 0.55) // cell_size))
    grid_rows: list[str] = []
    for r in range(rows):
        row_chars = []
        for c in range(cols):
            if r == 0 or c == 0:
                row_chars.append("C")
                continue
            cx = left + c * cell_size + cell_size // 2
            cy = top + r * cell_size + cell_size // 2
            pr, pg, pb = img.getpixel((min(w - 1, cx), min(h - 1, cy)))
            if pg > pr + 12 and pg > pb + 8:
                row_chars.append("C")
            elif pr > 240 and pg > 240 and pb > 240:
                row_chars.append(".")
            else:
                row_chars.append("F")
        grid_rows.append("".join(row_chars))
    arrows, slots = infer_slots_from_grid(grid_rows)
    return {
        "name": name,
        "palette": dict(DEFAULT_PALETTE),
        "rows": rows,
        "cols": cols,
        "srcWidth": w,
        "srcHeight": h,
        "cellSize": cell_size,
        "left": left,
        "top": top,
        "grid": grid_rows,
        "arrows": arrows,
        "expectedSlots": slots,
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Extract golden board JSON fixtures for GoldenRegressionTest.")
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--from-log", type=Path, help="Path to crossup_log.txt")
    src.add_argument("--from-image", type=Path, help="Path to tablet screenshot (.jpg/.png)")
    ap.add_argument("--analysis", type=int, default=-1, help="Analysis index in log (default: latest)")
    ap.add_argument("--cols", type=int, default=7, help="Column count when extracting from image")
    ap.add_argument("--name", required=True, help="Fixture name")
    ap.add_argument("--out", type=Path, required=True, help="Output JSON path")
    args = ap.parse_args(argv)

    if args.from_log:
        data = parse_board_from_log(args.from_log.read_text(encoding="utf-8"), args.analysis, args.name)
    else:
        data = parse_board_from_image(args.from_image, args.cols, args.name)

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Golden board written: {args.out} ({data['rows']}x{data['cols']}, {len(data['expectedSlots'])} slots)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
