"""Build an offline routing dataset from RequestCompleted JSONL."""

import argparse
from bisect import bisect_left
from collections import Counter, defaultdict
import csv
from datetime import timedelta
import json
from pathlib import Path
import platform

from pod_features import iter_pod_features
from request_completed import read_events, timestamp


SPLITS = ("train", "calibration", "test")
HORIZON = timedelta(seconds=5)
STATS = ("count", "rps", "mean_ms", "p95_ms", "error_rate")
FEATURE_COLUMNS = tuple(f"{window}_{stat}" for window in ("short", "long") for stat in STATS) + (
    "short_empty",
)
ROW_COLUMNS = ("split", "run_id", "namespace", "service", "pod_uid", "window_end") + FEATURE_COLUMNS + (
    "label", "weight",
)


def run_specs(entries):
    runs = {}
    for entry in entries:
        run_id = entry["run_id"]
        if not isinstance(run_id, str) or not run_id.strip() or run_id in runs:
            raise ValueError(f"invalid or repeated run_id in split manifest: {run_id!r}")
        start, warmup_end, end = (timestamp(entry[key]) for key in ("start", "warmup_end", "end"))
        if not start <= warmup_end < end or entry["split"] not in SPLITS:
            raise ValueError(f"invalid run metadata: {run_id}")
        runs[run_id] = (entry["split"], start, warmup_end, end)
    return runs


def violated(event):
    status = event["status"]
    return event["duration_ms"] > 500 or event["error"] is not None or (
        status is not None and 500 <= status < 600
    )


def features(pod):
    result = {}
    for window in ("short", "long"):
        for stat in STATS:
            value = pod[window][stat]
            result[f"{window}_{stat}"] = pod["long"][stat] if value is None else value
    result["short_empty"] = int(pod["short"]["count"] == 0)
    return result


def future_index(events):
    index = {}
    for uid, records in events.items():
        times, totals = [], [0]
        for finished, event in sorted(records, key=lambda record: record[0]):
            times.append(finished)
            totals.append(totals[-1] + violated(event))
        index[uid] = times, totals
    return index


def injection_report(groups, runs, injections):
    result = []
    for entry in injections:
        run_id = entry["run_id"]
        start, end = timestamp(entry["start"]), timestamp(entry["end"])
        _, run_start, warmup_end, run_end = runs[run_id]
        if not run_start <= warmup_end <= start < end <= run_end:
            raise ValueError(f"injection outside post-warmup run interval: {run_id}")
        key = (run_id, entry["namespace"], entry["service"])
        pods = groups.get(key, {})
        if entry["pod_uid"] not in pods:
            raise ValueError(f"injection references an unobserved pod: {key}, {entry['pod_uid']}")
        counts = {}
        for uid, records in sorted(pods.items()):
            phases = {phase: {"events": 0, "violations": 0} for phase in ("before", "during", "after")}
            for finished, event in records:
                phase = "before" if finished < start else "during" if finished < end else "after"
                phases[phase]["events"] += 1
                phases[phase]["violations"] += violated(event)
            counts[uid] = phases
        result.append({"injection": entry, "by_pod_uid": counts})
    return result


def build_rows(events, manifest, injections, writer):
    runs = run_specs(manifest)
    groups = defaultdict(lambda: defaultdict(list))
    for event in events:
        run_id = event["run_id"]
        if run_id not in runs:
            raise ValueError(f"run_id missing from split manifest: {run_id}")
        _, start, _, end = runs[run_id]
        finished = timestamp(event["finished_at"])
        if not start <= finished < end:
            raise ValueError(f"event outside run coverage: {event['event_id']}")
        groups[run_id, event["namespace"], event["service"]][event["pod_uid"]].append((finished, event))

    phase_checks = injection_report(groups, runs, injections)
    splits = {split: Counter(rows=0, weight=0, skipped_windows=0) for split in SPLITS}
    for (run_id, namespace, service), pods in sorted(groups.items()):
        split, start, warmup_end, end = runs[run_id]
        counts = splits[split]
        last = end.replace(microsecond=0)
        index = future_index(pods)
        snapshots = iter_pod_features(
            (event for records in pods.values() for _, event in records), sorted(pods),
            start.replace(microsecond=0).isoformat(), last.isoformat(),
        )
        for snapshot in snapshots:
            tick = timestamp(snapshot["window_end"])
            for pod in snapshot["pods"]:
                reason = None
                if tick < warmup_end:
                    reason = "warmup"
                elif tick + HORIZON > end:
                    reason = "incomplete_horizon"
                else:
                    times, totals = index[pod["pod_uid"]]
                    left = bisect_left(times, tick)
                    right = bisect_left(times, tick + HORIZON, lo=left)
                    if right == left:
                        reason = "no_future_observations"
                    elif snapshot["insufficient_data"]:
                        reason = "insufficient_history"
                if reason:
                    counts["skipped_windows"] += 1
                    counts[reason] += 1
                    continue
                bad = totals[right] - totals[left]
                common = dict(split=split, run_id=run_id, namespace=namespace, service=service,
                              pod_uid=pod["pod_uid"], window_end=snapshot["window_end"], **features(pod))
                for label, weight in ((1, bad), (0, right - left - bad)):
                    if weight:
                        writer.writerow(dict(common, label=label, weight=weight))
                        counts["rows"] += 1
                        counts["weight"] += weight
    return {
        "splits": {split: dict(counts, run_ids=sorted(
            run_id for run_id, spec in runs.items() if spec[0] == split
        )) for split, counts in splits.items()},
        "feature_columns": FEATURE_COLUMNS,
        "phase_checks": phase_checks,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--events", type=Path)
    parser.add_argument("--runs", type=Path)
    parser.add_argument("--injections", type=Path)
    parser.add_argument("--synthetic", action="store_true")
    parser.add_argument("--out-dir", type=Path, required=True)
    args = parser.parse_args()
    if args.synthetic:
        if args.events or args.runs or args.injections:
            parser.error("--synthetic generates its own inputs")
        from fixtures.synthetic_cor79 import write_inputs

        args.out_dir.mkdir(parents=True, exist_ok=True)
        args.events, args.runs, args.injections = write_inputs(args.out_dir)
    elif not (args.events and args.runs and args.injections):
        parser.error("provide --events, --runs and --injections or use --synthetic")
    with args.events.open("rb") as source:
        events, report = read_events(source)
    manifest = json.loads(args.runs.read_text(encoding="utf-8"))
    injections = json.loads(args.injections.read_text(encoding="utf-8"))
    args.out_dir.mkdir(parents=True, exist_ok=True)
    dataset = args.out_dir / "dataset.csv"
    report_path = args.out_dir / "report.json"
    inputs = {path.resolve() for path in (args.events, args.runs, args.injections)}
    if inputs.intersection((dataset.resolve(), report_path.resolve())):
        parser.error("output would overwrite an input file")
    pending = args.out_dir / "dataset.csv.tmp"
    with pending.open("x", encoding="utf-8", newline="") as target:
        try:
            writer = csv.DictWriter(target, fieldnames=ROW_COLUMNS)
            writer.writeheader()
            report.update(build_rows(events, manifest, injections, writer))
        except Exception:
            target.close()
            pending.unlink()
            raise
    pending.replace(dataset)
    report["python_version"] = platform.python_version()
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {dataset} and {report_path}")


if __name__ == "__main__":
    main()
