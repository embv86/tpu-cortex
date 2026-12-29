"""Deterministic COR-79 sample runs and independent injection metadata."""

from datetime import datetime, timedelta, timezone
import json
from uuid import UUID


def write_inputs(directory):
    events, runs, injections = [], [], []
    namespace, service = "cortex-apps", "order-service"
    pods = [str(UUID(int=1)), str(UUID(int=2))]
    for day, split in enumerate(("train", "calibration", "test"), start=1):
        start = datetime(2026, 12, day, tzinfo=timezone.utc)
        run_id = f"synthetic-{split}"
        runs.append(dict(
            run_id=run_id, split=split, start=start.isoformat(),
            warmup_end=(start + timedelta(seconds=10)).isoformat(),
            end=(start + timedelta(seconds=42)).isoformat(),
        ))
        if split != "calibration":
            injections.append(dict(
                run_id=run_id, namespace=namespace, service=service, pod_uid=pods[0],
                start=(start + timedelta(seconds=20)).isoformat(),
                end=(start + timedelta(seconds=30)).isoformat(),
            ))
        for second in range(42):
            for uid in pods:
                degraded = split != "calibration" and uid == pods[0] and 20 <= second < 30
                timeout = degraded and second == 25
                number = len(events) + 1
                events.append(dict(
                    schema_version=1, event_type="RequestCompleted", event_id=str(UUID(int=number)),
                    run_id=run_id, trace_id=f"{number:032x}", namespace=namespace, service=service,
                    finished_at=(start + timedelta(seconds=second, milliseconds=250)).isoformat(),
                    pod_uid=uid, route="POST /api/v1/orders", mode="rr", selected_by="rr",
                    fallback_reason=None, status=None if timeout else 200,
                    duration_ms=1500 if degraded else 25, ttfb_ms=None if timeout else 15,
                    error="timeout" if timeout else None,
                ))
    event_path = directory / "synthetic-events.jsonl"
    run_path = directory / "synthetic-runs.json"
    injection_path = directory / "synthetic-injections.json"
    events.extend([events[0], dict(events[1], duration_ms=30), dict(events[2], status="200")])
    event_path.write_text("".join(json.dumps(event) + "\n" for event in events), encoding="utf-8")
    run_path.write_text(json.dumps(runs, indent=2) + "\n", encoding="utf-8")
    injection_path.write_text(json.dumps(injections, indent=2) + "\n", encoding="utf-8")
    return event_path, run_path, injection_path
