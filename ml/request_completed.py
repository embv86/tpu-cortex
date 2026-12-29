"""Validation and deduplication of RequestCompleted JSONL exports."""

import json
from math import isfinite
import re

from pod_features import _utc


TEXT_FIELDS = (
    "event_id", "run_id", "trace_id", "namespace", "service", "pod_uid", "route",
)
FIELDS = TEXT_FIELDS + (
    "schema_version", "event_type", "finished_at", "mode", "selected_by",
    "fallback_reason", "ttfb_ms", "duration_ms", "status", "error",
)
ALGORITHMS = ("rr", "least_request", "ml")
ERRORS = ("timeout", "connect", "reset", "cancelled")
FALLBACK = (
    "warmup", "timeout", "unavailable", "invalid", "stale", "membership_changed",
    "circuit_open", "zero_weights", "insufficient_data",
)
UTC_RFC3339 = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|\+00:00)")


def timestamp(value):
    if not isinstance(value, str) or not UTC_RFC3339.fullmatch(value):
        raise ValueError("expected UTC RFC 3339 timestamp")
    return _utc(value)


def duration(value):
    return type(value) in (int, float) and value >= 0 and isfinite(value)


def validate(event):
    if not isinstance(event, dict):
        raise ValueError("expected JSON object")
    missing = [field for field in FIELDS if field not in event]
    if missing:
        raise ValueError(f"missing fields: {', '.join(missing)}")
    if type(event["schema_version"]) is not int or event["schema_version"] != 1:
        raise ValueError("expected schema_version 1")
    if event["event_type"] != "RequestCompleted":
        raise ValueError("expected RequestCompleted")
    for field in TEXT_FIELDS:
        if not isinstance(event[field], str) or not event[field].strip():
            raise ValueError(f"{field}: expected nonempty string")
    try:
        timestamp(event["finished_at"])
    except ValueError as exc:
        raise ValueError(f"finished_at: {exc}") from exc
    if event["mode"] not in ALGORITHMS or event["selected_by"] not in ALGORITHMS:
        raise ValueError("invalid mode or selected_by")
    fallback = event["mode"] == "ml" and event["selected_by"] == "rr"
    reason = event["fallback_reason"]
    if (fallback and reason not in FALLBACK) or (not fallback and reason is not None):
        raise ValueError("invalid fallback_reason")
    elapsed, ttfb = event["duration_ms"], event["ttfb_ms"]
    if not duration(elapsed):
        raise ValueError("invalid duration_ms")
    if ttfb is not None and (not duration(ttfb) or ttfb > elapsed):
        raise ValueError("invalid ttfb_ms")
    status, error = event["status"], event["error"]
    if status is not None and (type(status) is not int or not 100 <= status <= 599):
        raise ValueError("invalid HTTP status")
    if error is not None and error not in ERRORS:
        raise ValueError("invalid error")
    if status is None and (error is None or ttfb is not None):
        raise ValueError("missing status requires an error and null ttfb_ms")
    if error is None and ttfb is None:
        raise ValueError("completed HTTP response requires ttfb_ms")
    return {field: event[field] for field in FIELDS}


def read_events(lines):
    by_id = {}
    rejected, conflicts = [], []
    conflicted_ids = set()
    duplicates = 0
    total = 0
    for total, line in enumerate(lines, start=1):
        try:
            if isinstance(line, bytes):
                line = line.decode("utf-8")
            event = validate(json.loads(line))
        except (ValueError, OverflowError) as exc:
            rejected.append({"line": total, "reason": str(exc)})
            continue
        event_id = event["event_id"]
        variants = by_id.setdefault(event_id, [])
        if any(event == previous for _, previous in variants):
            duplicates += 1
        else:
            if variants:
                conflicted_ids.add(event_id)
                conflicts.append({
                    "event_id": event_id, "first_line": variants[0][0], "line": total,
                })
            variants.append((total, event))
    accepted = [variants[0][1] for event_id, variants in by_id.items() if event_id not in conflicted_ids]
    return accepted, {
        "input_lines": total, "accepted_events": len(accepted),
        "invalid_events": len(rejected), "duplicate_events": duplicates,
        "conflicting_events": sum(len(by_id[event_id]) for event_id in conflicted_ids),
        "invalid_records": rejected, "conflicts": conflicts,
    }
