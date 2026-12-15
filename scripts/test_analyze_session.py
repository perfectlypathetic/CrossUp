#!/usr/bin/env python3
"""Unit tests for scripts/analyze_session.py."""

import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import analyze_session as mod  # noqa: E402


class AnalyzeSessionTest(unittest.TestCase):
    def test_analyze_files_parses_sessions_matches_and_warnings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            events = [
                {"ts": 1, "type": "turn_plan", "durationMs": 250},
                {"ts": 2, "type": "turn_plan", "durationMs": 950},
                {"ts": 3, "type": "opp_wrong_guess", "trace": "M#1 A#2"},
                {
                    "ts": 4, "type": "match_end", "matchNo": 1, "myScore": 65, "oppScore": 41,
                    "outcome": "WIN", "wentFirst": True, "turns": 5, "complete": True, "avgMs": 600,
                },
                {
                    "ts": 5, "type": "match_audit", "match": 1, "recommended": 30,
                    "correct": 30, "wrong": 0, "drifts": 0, "animGuards": 1,
                },
                {
                    "ts": 6, "type": "match_strategy_audit", "match": 1,
                    "playedPts": 48, "optimalPts": 49, "missedPts": 1,
                },
                {"ts": 7, "type": "session_summary", "matches": 1},
            ]
            events_path = d / "crossup_events.jsonl.txt"
            events_path.write_text("\n".join(json.dumps(e) for e in events) + "\n", encoding="utf-8")

            log_path = d / "crossup_log.txt"
            log_path.write_text(
                "\n".join([
                    "12-15 03:00:00.100 W [worker-1] Inference: [M#1 A#2] hücre çelişkisi @(2,3): A vs B",
                    "12-15 03:00:00.200 W [worker-1] Inference: [M#1 A#3] hücre çelişkisi @(4,5): C vs D",
                    "12-15 03:00:00.300 E [main] Game: örnek hata",
                ]) + "\n",
                encoding="utf-8",
            )

            res = mod.analyze_files(log_path, events_path)
            self.assertEqual(len(res.matches), 1)
            m = res.matches[0]
            self.assertEqual(m.outcome, "WIN")
            self.assertEqual(m.opp_wrong_guesses, 1)
            self.assertEqual(m.audit_correct, 30)
            self.assertEqual(m.strat_missed, 1)
            self.assertEqual(res.warn_count, 2)
            self.assertEqual(res.error_count, 1)
            self.assertEqual(res.warn_patterns["Inference: hücre çelişkisi @(#,#): A vs B"], 1)

            report = mod.format_report(res)
            self.assertIn("WIN=1 LOSS=0 (100%)", report)
            self.assertIn("P50=250ms | P95=950ms", report)
            self.assertIn("oppWrong=1", report)


if __name__ == "__main__":
    unittest.main()
