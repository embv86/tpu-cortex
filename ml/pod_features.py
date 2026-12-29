from bisect import bisect_left
from datetime import datetime, timedelta, timezone
from math import fsum, isfinite


def _utc(value):
    timestamp = datetime.fromisoformat(value)
    if timestamp.utcoffset() != timedelta(0):
        raise ValueError("Expected a UTC timestamp")
    return timestamp.astimezone(timezone.utc)


def _stats(events, seconds):
    count = len(events)
    if not count:
        return dict(count=0, rps=0.0, mean_ms=None, p95_ms=None, error_rate=None)
    durations = sorted(event[1] for event in events)
    rank = (95 * count + 99) // 100
    return dict(
        count=count,
        rps=count / seconds,
        mean_ms=fsum(durations) / count,
        p95_ms=durations[rank - 1],
        error_rate=sum(event[2] for event in events) / count,
    )


def iter_pod_features(events, candidate_pod_uids, first_end, last_end):
    """Yield inclusive UTC second ticks for one run and service."""
    first, last = _utc(first_end), _utc(last_end)
    if first.microsecond or last.microsecond or first > last:
        raise ValueError("Expected an ordered range of whole UTC seconds")
    candidates = tuple(candidate_pod_uids)
    if not candidates or len(set(candidates)) != len(candidates):
        raise ValueError("Expected unique candidate pod UIDs")
    by_pod = {uid: [] for uid in candidates}
    seen = set()
    for event in events:
        uid = event["pod_uid"]
        if uid not in by_pod or event["event_id"] in seen:
            continue
        if event["schema_version"] != 1 or event["event_type"] != "RequestCompleted":
            raise ValueError("Expected RequestCompleted v1")
        duration = event["duration_ms"]
        if isinstance(duration, bool) or not isinstance(duration, (int, float)) or not isfinite(duration) or duration < 0:
            raise ValueError("Expected a finite nonnegative duration_ms")
        status = event["status"]
        failed = event["error"] is not None or (status is not None and 500 <= status < 600)
        by_pod[uid].append((_utc(event["finished_at"]), duration, failed))
        seen.add(event["event_id"])

    for records in by_pod.values():
        records.sort(key=lambda record: record[0])
    tick = first
    while tick <= last:
        pods = []
        for uid, records in by_pod.items():
            right = bisect_left(records, tick, key=lambda record: record[0])
            pod = {"pod_uid": uid}
            for name, seconds in (("short", 5), ("long", 30)):
                start = tick - timedelta(seconds=seconds)
                left = bisect_left(records, start, hi=right, key=lambda record: record[0])
                pod[name] = _stats(records[left:right], seconds)
            pods.append(pod)
        yield {
            "window_end": tick.isoformat().replace("+00:00", "Z"),
            "insufficient_data": any(pod["long"]["count"] < 10 for pod in pods),
            "pods": pods,
        }
        if tick == last:
            break
        tick += timedelta(seconds=1)
