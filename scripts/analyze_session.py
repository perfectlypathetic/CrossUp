#!/usr/bin/env python3
"""CrossUp post-session forensic analyzer for crossup_log.txt & crossup_events.jsonl(.txt)."""

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass, field
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from typing import Any


LOG_LINE_RE = re.compile(
    r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d) ([DIWE]) \[([^\]]+)\] ([^:]+): (.*)$"
)
TRACE_PREFIX_RE = re.compile(r"\[M#\d+[^\]]*\]\s*")


@dataclass
class MatchReport:
    session: int
    match_no: int
    outcome: str
    my_score: int
    opp_score: int
    went_first: bool
    turns: int
    complete: bool
    avg_ms: int
    audit_correct: int = 0
    audit_total: int = 0
    wrong_recs: int = 0
    drifts: int = 0
    anim_guards: int = 0
    opp_wrong_guesses: int = 0
    strat_played: int = 0
    strat_optimal: int = 0
    strat_missed: int = 0
    pre_endgame_timeouts: int = 0


@dataclass
class SessionAnalysis:
    matches: list[MatchReport] = field(default_factory=list)
    event_counts: Counter[str] = field(default_factory=Counter)
    durations_ms: list[int] = field(default_factory=list)
    warn_patterns: Counter[str] = field(default_factory=Counter)
    error_lines: list[str] = field(default_factory=list)
    warn_count: int = 0
    error_count: int = 0


def normalize_warning(tag: str, msg: str) -> str:
    norm = TRACE_PREFIX_RE.sub("", msg)
    norm = re.sub(r"\(\d+,\d+\)", "(#,#)", norm)
    norm = re.sub(r"\b\d+(?:\.\d+)?\b", "#", norm)
    return f"{tag}: {norm[:96]}"


def percentile(sorted_vals: list[int], pct: int) -> int:
    if not sorted_vals:
        return 0
    idx = min(len(sorted_vals) - 1, max(0, (len(sorted_vals) * pct + 99) // 100 - 1))
    return sorted_vals[idx]


def load_events(events_path: Path | None) -> list[dict[str, Any]]:
    if events_path is None or not events_path.exists():
        return []
    out: list[dict[str, Any]] = []
    with events_path.open("r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            s = line.strip()
            if not s or not s.startswith("{"):
                continue
            try:
                obj = json.loads(s)
                if isinstance(obj, dict):
                    out.append(obj)
            except json.JSONDecodeError:
                continue
    return out


def analyze_files(log_path: Path | None, events_path: Path | None) -> SessionAnalysis:
    res = SessionAnalysis()
    events = load_events(events_path)

    session_idx = 1
    pending_audit: dict[int, dict[str, Any]] = {}
    pending_strat: dict[int, dict[str, Any]] = {}
    per_match_opp_wrong: Counter[tuple[int, int]] = Counter()
    per_match_pre_timeout: Counter[tuple[int, int]] = Counter()
    latest_match_by_session: dict[int, MatchReport] = {}

    for ev in events:
        etype = str(ev.get("type") or "")
        if etype:
            res.event_counts[etype] += 1
        if etype == "turn_plan":
            dur = ev.get("durationMs")
            if isinstance(dur, (int, float)) and dur >= 0:
                res.durations_ms.append(int(dur))
        elif etype in ("opp_wrong_guess", "pre_endgame_decision"):
            trace = str(ev.get("trace") or "")
            mm = re.search(r"M#(\d+)", trace)
            mno = int(mm.group(1)) if mm else int(ev.get("matchNo") or 0)
            if mno > 0:
                if etype == "opp_wrong_guess":
                    per_match_opp_wrong[(session_idx, mno)] += 1
                elif ev.get("timedOut") is True:
                    per_match_pre_timeout[(session_idx, mno)] += 1
        elif etype == "match_audit":
            mno = int(ev.get("match") or 0)
            pending_audit[mno] = ev
            rep = latest_match_by_session.get(mno)
            if rep is not None and rep.session == session_idx and rep.audit_total == 0:
                _apply_audit(rep, ev)
        elif etype == "match_strategy_audit":
            mno = int(ev.get("match") or 0)
            pending_strat[mno] = ev
            rep = latest_match_by_session.get(mno)
            if rep is not None and rep.session == session_idx and rep.strat_optimal == 0:
                _apply_strat(rep, ev)
        elif etype == "match_end":
            mno = int(ev.get("matchNo") or 0)
            rep = MatchReport(
                session=session_idx,
                match_no=mno,
                outcome=str(ev.get("outcome") or "?"),
                my_score=int(ev.get("myScore") or 0),
                opp_score=int(ev.get("oppScore") or 0),
                went_first=bool(ev.get("wentFirst")),
                turns=int(ev.get("turns") or 0),
                complete=bool(ev.get("complete")),
                avg_ms=int(ev.get("avgMs") or 0),
                opp_wrong_guesses=per_match_opp_wrong.get((session_idx, mno), 0),
                pre_endgame_timeouts=per_match_pre_timeout.get((session_idx, mno), 0),
            )
            if mno in pending_audit:
                _apply_audit(rep, pending_audit.pop(mno))
            if mno in pending_strat:
                _apply_strat(rep, pending_strat.pop(mno))
            res.matches.append(rep)
            latest_match_by_session[mno] = rep
        elif etype == "session_summary":
            session_idx += 1
            pending_audit.clear()
            pending_strat.clear()

    if log_path is not None and log_path.exists():
        with log_path.open("r", encoding="utf-8", errors="replace") as fh:
            for idx, line in enumerate(fh, 1):
                m = LOG_LINE_RE.match(line.rstrip("\r\n"))
                if not m:
                    continue
                _, lvl, _, tag, msg = m.groups()
                if lvl == "W":
                    res.warn_count += 1
                    res.warn_patterns[normalize_warning(tag, msg)] += 1
                elif lvl == "E":
                    res.error_count += 1
                    res.error_lines.append(f"L{idx} {tag}: {msg[:160]}")

    return res


def _apply_audit(rep: MatchReport, ev: dict[str, Any]) -> None:
    rep.audit_correct = int(ev.get("correct") or 0)
    rep.audit_total = int(ev.get("recommended") or 0)
    rep.wrong_recs = int(ev.get("wrong") or 0)
    rep.drifts = int(ev.get("drifts") or 0)
    rep.anim_guards = int(ev.get("animGuards") or 0)


def _apply_strat(rep: MatchReport, ev: dict[str, Any]) -> None:
    rep.strat_played = int(ev.get("playedPts") or 0)
    rep.strat_optimal = int(ev.get("optimalPts") or 0)
    rep.strat_missed = int(ev.get("missedPts") or 0)


def format_report(analysis: SessionAnalysis, top_warns: int = 12) -> str:
    lines: list[str] = []
    total_m = len(analysis.matches)
    wins = sum(1 for m in analysis.matches if m.outcome == "WIN")
    losses = sum(1 for m in analysis.matches if m.outcome == "LOSS")
    first_m = [m for m in analysis.matches if m.went_first]
    second_m = [m for m in analysis.matches if not m.went_first]
    first_w = sum(1 for m in first_m if m.outcome == "WIN")
    second_w = sum(1 for m in second_m if m.outcome == "WIN")

    lines.append("=== CROSSUP SESSION FORENSIC REPORT ===")
    win_pct = (wins * 100 // total_m) if total_m else 100
    lines.append(
        f"Matches: {total_m} | WIN={wins} LOSS={losses} ({win_pct}%) | "
        f"1st={first_w}/{len(first_m)} | 2nd={second_w}/{len(second_m)}"
    )
    sorted_durs = sorted(analysis.durations_ms)
    lines.append(
        f"Turn Plans: {len(sorted_durs)} | P50={percentile(sorted_durs, 50)}ms | "
        f"P95={percentile(sorted_durs, 95)}ms | WARN={analysis.warn_count} ERROR={analysis.error_count}"
    )

    lines.append("\n--- Matches ---")
    for m in analysis.matches:
        diff = m.my_score - m.opp_score
        audit_str = f"{m.audit_correct}/{m.audit_total}" if m.audit_total else "-"
        strat_str = (
            f"{m.strat_played}/{m.strat_optimal}(-{m.strat_missed})"
            if m.strat_optimal
            else "-"
        )
        lines.append(
            f"S{m.session} M#{m.match_no:02d} {m.outcome:4s} {m.my_score:2d}-{m.opp_score:2d} ({diff:+3d}) "
            f"1st={str(m.went_first):5s} T={m.turns} avg={m.avg_ms:4d}ms "
            f"audit={audit_str} strat={strat_str} drift={m.drifts} oppWrong={m.opp_wrong_guesses} "
            f"anim={m.anim_guards} preTO={m.pre_endgame_timeouts}"
        )

    lines.append("\n--- Key Event Counts ---")
    key_names = [
        "analysis_complete", "turn_plan", "db_conflict_fallback", "pattern_fallback_hit",
        "opening_rollout_switch", "pre_endgame_decision", "score_drift", "opp_wrong_guess",
        "score_animation_guarded", "score_reconciled", "plan_deviation",
        "modal_overlay_detected", "learn_modal_retry",
    ]
    summary_parts = [f"{k}={analysis.event_counts.get(k, 0)}" for k in key_names]
    lines.append("  " + " | ".join(summary_parts))

    if analysis.error_lines:
        lines.append("\n--- Errors ---")
        for err in analysis.error_lines[:20]:
            lines.append(f"  {err}")

    if analysis.warn_patterns:
        lines.append(f"\n--- Top {top_warns} Warnings ---")
        for pat, cnt in analysis.warn_patterns.most_common(top_warns):
            lines.append(f"  {cnt:3d}x  {pat}")

    return "\n".join(lines)


def resolve_dir_files(directory: Path) -> tuple[Path | None, Path | None]:
    log_path = directory / "crossup_log.txt"
    if not log_path.exists():
        log_path = None
    events_path = None
    for cand in ("crossup_events.jsonl.txt", "crossup_events.jsonl", "events.jsonl"):
        p = directory / cand
        if p.exists():
            events_path = p
            break
    return log_path, events_path


def pull_via_adb(dest: Path) -> None:
    for remote in ("crossup_log.txt", "crossup_events.jsonl.txt", "crossup_events.jsonl"):
        subprocess.run(
            ["adb", "pull", f"/sdcard/Download/CrossUp/{remote}", str(dest)],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Analyze CrossUp logs and structured events.")
    ap.add_argument("--dir", type=Path, help="Local directory containing log and events files.")
    ap.add_argument("--adb", action="store_true", help="Pull logs from connected Android device via adb.")
    ap.add_argument("--top-warns", type=int, default=12, help="Number of top warning patterns to print.")
    args = ap.parse_args(argv)

    if args.adb:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            pull_via_adb(tmp_dir)
            log_path, events_path = resolve_dir_files(tmp_dir)
            if log_path is None and events_path is None:
                print("No CrossUp logs found via adb at /sdcard/Download/CrossUp.", file=sys.stderr)
                return 1
            print(format_report(analyze_files(log_path, events_path), top_warns=args.top_warns))
            return 0

    target = args.dir or Path(".")
    log_path, events_path = resolve_dir_files(target)
    if log_path is None and events_path is None:
        print(f"No crossup_log.txt or events file found in {target}", file=sys.stderr)
        return 1
    print(format_report(analyze_files(log_path, events_path), top_warns=args.top_warns))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
