import json
from pathlib import Path
import unittest

from pod_features import iter_pod_features


FIXTURE = json.loads((Path(__file__).parent / "fixtures" / "cor80.json").read_text(encoding="utf-8"))


class PodFeaturesTest(unittest.TestCase):
    def test_backend_contract_fixture(self):
        expected = FIXTURE["expected"]
        actual = list(iter_pod_features(
            reversed(FIXTURE["events"]), FIXTURE["candidate_pod_uids"],
            expected[0]["window_end"], expected[-1]["window_end"],
        ))
        self.assertEqual(actual, expected)

    def test_exactly_ten_events_are_sufficient_and_duplicates_count_once(self):
        events = FIXTURE["events"][:10]
        uid = events[0]["pod_uid"]
        end = FIXTURE["expected"][0]["window_end"]
        snapshot = next(iter_pod_features(events + events[:1], [uid], end, end))
        self.assertFalse(snapshot["insufficient_data"])
        self.assertEqual(snapshot["pods"][0]["long"]["count"], 10)

    def test_left_boundary_included_and_earlier_event_excluded(self):
        original = FIXTURE["events"][0]
        events = [
            dict(original, event_id="left", finished_at="2026-12-28T10:00:00Z"),
            dict(original, event_id="before", finished_at="2026-12-28T09:59:59.999Z"),
        ]
        end = FIXTURE["expected"][0]["window_end"]
        pod = next(iter_pod_features(events, [original["pod_uid"]], end, end))["pods"][0]
        self.assertEqual(pod["long"]["count"], 1)
        self.assertEqual(pod["short"]["count"], 0)

    def test_missing_candidate_has_empty_windows(self):
        end = FIXTURE["expected"][0]["window_end"]
        snapshot = next(iter_pod_features([], FIXTURE["candidate_pod_uids"], end, end))
        self.assertTrue(snapshot["insufficient_data"])
        for pod in snapshot["pods"]:
            for window in ("short", "long"):
                self.assertEqual(pod[window], dict(
                    count=0, rps=0.0, mean_ms=None, p95_ms=None, error_rate=None,
                ))

    def test_error_conditions_count_once(self):
        event = dict(FIXTURE["events"][0], status=503, error="reset")
        end = FIXTURE["expected"][0]["window_end"]
        pod = next(iter_pod_features([event], [event["pod_uid"]], end, end))["pods"][0]
        self.assertEqual(pod["short"]["error_rate"], 1)

    def test_rejects_invalid_duration(self):
        event = dict(FIXTURE["events"][0], duration_ms=float("nan"))
        end = FIXTURE["expected"][0]["window_end"]
        with self.assertRaises(ValueError):
            next(iter_pod_features([event], [event["pod_uid"]], end, end))
