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


def _select_analysis_section(log_text: str, analysis_id: int | None, analysis_index: int) -> str:
    """Selects an analysis section either by explicit A#N id or sequential header index."""
    if analysis_id is not None:
        rx = re.compile(rf"={{5,}}\s*(?:\[[^\]]*\]\s*)?ANALİZ\s*#{analysis_id}\b[^\n]*={{5,}}")
        matches = list(rx.finditer(log_text))
        if matches:
            chosen = matches[0] if analysis_index == 0 else matches[-1]
            start = chosen.start()
            next_hdr = re.search(r"={5,}\s*(?:\[[^\]]*\]\s*)?ANALİZ\s*#\d+\b[^\n]*={5,}", log_text[chosen.end():])
            end = chosen.end() + next_hdr.start() if next_hdr else len(log_text)
            return log_text[start:end]

    parts = re.split(r"(?=={5,}\s*(?:\[[^\]]*\]\s*)?ANALİZ\s*#\d+\b[^\n]*={5,})", log_text)
    sections = [p for p in parts if re.match(r"={5,}\s*(?:\[[^\]]*\]\s*)?ANALİZ\s*#\d+", p)]
    if sections:
        return sections[analysis_index]
    return log_text


def _parse_grid_row(row_body: str) -> str:
    """Parses one logged board row containing [#], '.', letters, or '?' tiles."""
    chars: list[str] = []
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
    return "".join(chars)


def parse_board_from_log(
    log_text: str,
    analysis_index: int = -1,
    name: str = "extracted_board",
    analysis_id: int | None = None,
    occurrence_index: int = -1,
) -> dict[str, Any]:
    """Parses board dimensions, cell kinds, and slots from legacy or v292 CrossUp GameLog dumps."""
    section = _select_analysis_section(
        log_text,
        analysis_id=analysis_id,
        analysis_index=0 if occurrence_index == 0 else analysis_index,
    )

    src_w, src_h = 1440, 2304
    m_screen = re.search(r"(?:Ekran\s*:\s*|ekran\s+)(\d+)x(\d+)", section) or re.search(
        r"(?:Ekran\s*:\s*|ekran\s+)(\d+)x(\d+)", log_text
    )
    if m_screen:
        src_w, src_h = int(m_screen.group(1)), int(m_screen.group(2))

    left, top, cell_size = 230, 427, 140
    m_bounds_legacy = re.search(r"ızgara[^:\n]*:\s*left=(\d+)\s+top=(\d+)\s+cell=(\d+)", section)
    m_bounds_tr = re.search(
        r"ızgara sınırları[^:\n]*:\s*üst=(\d+)\s+sol=(\d+)\s+sağ=\d+\s+alt=\d+\s+hücre=([0-9.]+)px",
        section,
    )
    if m_bounds_tr:
        top = int(m_bounds_tr.group(1))
        left = int(m_bounds_tr.group(2))
        cell_size = int(round(float(m_bounds_tr.group(3))))
    elif m_bounds_legacy:
        left = int(m_bounds_legacy.group(1))
        top = int(m_bounds_legacy.group(2))
        cell_size = int(m_bounds_legacy.group(3))

    board_match = re.search(
        r"(?:tahta \(okunan harflerle\):|Izgara okundu:[^\n]*)\s*\n\s+[0-9\s]+\n((?:\s*r\d+\s+[^\n]+\n?)+)",
        section,
    )
    if not board_match:
        raise ValueError("Log icinde 'tahta (okunan harflerle):' veya 'Izgara okundu:' blogu bulunamadi.")

    grid_rows: list[str] = []
    for line in board_match.group(1).splitlines():
        m_row = re.match(r"^\s*r\d+\s{1,3}(.*)$", line)
        if not m_row:
            continue
        parsed = _parse_grid_row(m_row.group(1))
        if parsed:
            grid_rows.append(parsed)

    if not grid_rows:
        raise ValueError("Tahta satirlari ayrıştırılamadı.")

    rows = len(grid_rows)
    cols = len(grid_rows[0])

    arrows: list[dict[str, Any]] = []
    expected_slots: list[dict[str, Any]] = []
    seen_slots: set[tuple[str, int, int, int]] = set()

    # v292 format: yuva ipucu(r,c) → uzunluk=5 ...
    for m_v2 in re.finditer(r"yuva ipucu\((\d+),(\d+)\)\s*(→|↓)\s*uzunluk=(\d+)", section):
        r0 = int(m_v2.group(1)) - 1
        c0 = int(m_v2.group(2)) - 1
        dir_str = "ACROSS" if m_v2.group(3) == "→" else "DOWN"
        length = int(m_v2.group(4))
        key = (dir_str, r0, c0, length)
        if 0 <= r0 < rows and 0 <= c0 < cols and length > 0 and key not in seen_slots:
            seen_slots.add(key)
            arrows.append({"dir": dir_str, "r": r0, "c": c0})
            expected_slots.append({"dir": dir_str, "r": r0, "c": c0, "len": length})

    # Legacy clue summary format: →(r,c) desen=KA??
    if not expected_slots:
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
    ap.add_argument("--analysis", type=int, default=-1, help="Analysis sequence index in log (default: latest)")
    ap.add_argument("--analysis-id", type=int, default=None, help="Specific ANALIZ #N id in log")
    ap.add_argument("--first", action="store_true", help="Pick first matching --analysis-id instead of last")
    ap.add_argument("--cols", type=int, default=7, help="Column count when extracting from image")
    ap.add_argument("--name", required=True, help="Fixture name")
    ap.add_argument("--out", type=Path, required=True, help="Output JSON path")
    ap.add_argument("--top-border-balloon", default=None, help="JSON object for topBorderBalloons entry")
    ap.add_argument("--top-banner", default=None, help="JSON object for topBanner entry")
    args = ap.parse_args(argv)

    if args.from_log:
        data = parse_board_from_log(
            args.from_log.read_text(encoding="utf-8"),
            analysis_index=args.analysis,
            name=args.name,
            analysis_id=args.analysis_id,
            occurrence_index=0 if args.first else -1,
        )
    else:
        data = parse_board_from_image(args.from_image, args.cols, args.name)

    if args.top_border_balloon:
        data["topBorderBalloons"] = [json.loads(args.top_border_balloon)]
    if args.top_banner:
        data["topBanner"] = json.loads(args.top_banner)

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Golden board written: {args.out} ({data['rows']}x{data['cols']}, {len(data['expectedSlots'])} slots)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
