import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from build_dataset import FEATURE_COLUMNS, build_rows, run_specs
from fixtures.synthetic_cor79 import write_inputs
from request_completed import read_events


class RowBuffer(list):
    writerow = list.append


class DatasetTest(unittest.TestCase):
    def setUp(self):
        temporary = self.enterContext(TemporaryDirectory())
        event_path, run_path, injection_path = write_inputs(Path(temporary))
        with event_path.open(encoding="utf-8") as source:
            self.events, self.ingest = read_events(source)
        self.runs = json.loads(run_path.read_text(encoding="utf-8"))
        self.injections = json.loads(injection_path.read_text(encoding="utf-8"))

    def test_ingest_accounts_for_all_lines_and_keeps_timeouts(self):
        self.assertEqual(self.ingest["accepted_events"], 251)
        self.assertEqual(self.ingest["invalid_events"], 1)
        self.assertEqual(self.ingest["duplicate_events"], 1)
        self.assertEqual(self.ingest["conflicting_events"], 2)
        self.assertEqual(self.ingest["input_lines"], 255)
        timeout = next(event for event in self.events if event["error"] == "timeout")
        self.assertIsNone(timeout["status"])
        self.assertIsNone(timeout["ttfb_ms"])

    def test_invalid_fields_and_utc_report_line_numbers(self):
        event = self.events[0]
        missing = dict(event)
        del missing["error"]
        records = [missing, dict(event, finished_at="2026-12-01T00:00:00+03:00"),
                   dict(event, duration_ms=True), dict(event, ttfb_ms=100)]
        accepted, report = read_events(map(json.dumps, records))
        self.assertEqual(accepted, [])
        self.assertEqual([record["line"] for record in report["invalid_records"]], [1, 2, 3, 4])

    def test_invalid_utf8_does_not_discard_next_record(self):
        accepted, report = read_events([b"\xff", json.dumps(self.events[0]).encode("utf-8")])
        self.assertEqual(accepted, [self.events[0]])
        self.assertEqual(report["invalid_records"][0]["line"], 1)

    def test_splits_and_injection_checks(self):
        rows = RowBuffer()
        report = build_rows(self.events, self.runs, self.injections, rows)
        for split in ("train", "calibration", "test"):
            self.assertEqual({row["run_id"] for row in rows if row["split"] == split},
                             {f"synthetic-{split}"})
            self.assertGreater(report["splits"][split]["incomplete_horizon"], 0)
        self.assertFalse(set(FEATURE_COLUMNS) & {"run_id", "pod_uid", "label", "weight", "window_end"})
        check = report["phase_checks"][0]
        self.assertEqual(check["by_pod_uid"][check["injection"]["pod_uid"]]["during"]["violations"], 10)
        with self.assertRaisesRegex(ValueError, "repeated run_id"):
            run_specs(self.runs + [dict(self.runs[0], split="test")])

    def test_feature_and_target_boundaries_and_missing_future(self):
        original = self.events[0]
        events = [
            dict(original, event_id=f"past-{second}", finished_at=f"2026-12-01T00:00:{second:02}Z")
            for second in range(10)
        ]
        events.extend([
            dict(original, event_id="start", finished_at="2026-12-01T00:00:10Z", duration_ms=500),
            dict(original, event_id="bad", finished_at="2026-12-01T00:00:14Z", duration_ms=501),
            dict(original, event_id="end", finished_at="2026-12-01T00:00:15Z",
                 error="timeout", status=None, ttfb_ms=None),
        ])
        manifest = [dict(self.runs[0], end="2026-12-01T00:00:22Z")]
        rows = RowBuffer()
        report = build_rows(events, manifest, [], rows)
        tick = [row for row in rows if row["window_end"] == "2026-12-01T00:00:10Z"]
        self.assertEqual([(row["label"], row["weight"]) for row in tick], [(1, 1), (0, 1)])
        self.assertEqual([row["long_count"] for row in tick], [10, 10])
        self.assertEqual([row["short_p95_ms"] for row in tick], [25, 25])
        self.assertEqual(report["splits"]["train"]["no_future_observations"], 2)
