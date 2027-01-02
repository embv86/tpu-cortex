"""Build a Grafana replay from one CORTEX experiment and its UTC phase log."""

import argparse
import csv
import hashlib
import io
import json
import math
import re
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from pathlib import Path


DATASOURCE = {"type": "grafana-testdata-datasource", "uid": "${replay}"}
PHASES = {"warmup", "steady", "degradation", "recovery"}


def timestamp(value):
    # k6 and Java may emit nanoseconds. Truncation does not round across a boundary.
    result = datetime.fromisoformat(value)
    if result.utcoffset() is None:
        raise ValueError(f"Timestamp requires a UTC offset: {value}")
    return result.astimezone(timezone.utc)


def records(path):
    with path.open(encoding="utf-8-sig") as stream:
        for line in stream:
            if line.strip():
                yield json.loads(line)


def client_buckets(path, start, end):
    buckets = defaultdict(list)
    for row in records(path):
        if row.get("type") != "Point" or row.get("metric") != "order_duration_ms":
            continue
        point = row["data"]
        moment = timestamp(point["time"])
        if start <= moment < end:
            tags = point["tags"]
            duration = float(point["value"])
            if not math.isfinite(duration) or duration < 0:
                raise ValueError("Invalid client duration")
            buckets[moment.replace(microsecond=0)].append(
                (duration, tags["http_status"], tags["selected_uid"])
            )
    return buckets


def fallback_buckets(path, run, start, end):
    buckets = defaultdict(Counter)
    seen = {}
    for event in records(path):
        if event.get("run_id") != run["run_id"]:
            continue
        if event.get("schema_version") != 1 or event.get("event_type") != "RequestCompleted":
            raise ValueError("Expected RequestCompleted v1 for the selected run")
        if event.get("mode") != run["mode"]:
            raise ValueError("Event mode differs from the phase log")
        moment = timestamp(event["finished_at"])
        if not start <= moment < end:
            continue
        event_id = event["event_id"]
        if event_id in seen:
            if seen[event_id] != event:
                raise ValueError("Conflicting duplicate RequestCompleted")
            continue
        seen[event_id] = event
        reason = event.get("fallback_reason")
        if run["mode"] == "ml" and event.get("selected_by") == "rr" and reason:
            buckets[moment.replace(microsecond=0)][reason] += 1
    return buckets


def csv_content(columns, rows):
    output = io.StringIO(newline="")
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(["time", *columns])
    writer.writerows((time.isoformat(), *values) for time, values in rows)
    return output.getvalue()


def plot(panel, title, description, unit, columns, rows, kind="timeseries"):
    panel.update(
        type=kind, title=title, description=description, datasource=DATASOURCE,
        targets=[{
            "refId": "A", "datasource": DATASOURCE, "scenarioId": "csv_content",
            "csvContent": csv_content(columns, rows),
        }],
        fieldConfig={
            "defaults": {
                "unit": unit, "noValue": "Нет данных",
                "custom": {"spanNulls": False, "showPoints": "always"}
                if kind == "timeseries" else {},
            },
            "overrides": [],
        },
        options={"tooltip": {"mode": "multi"}, "legend": {"showLegend": True}},
    )


def read_phases(run):
    phases = [(timestamp(item["start"]), timestamp(item["end"]), item["name"])
              for item in run["phases"]]
    if not phases or any(start >= end or name not in PHASES for start, end, name in phases):
        raise ValueError("Invalid phase log")
    if any(left[1] != right[0] for left, right in zip(phases, phases[1:])):
        raise ValueError("Phase intervals must be contiguous and in UTC order")
    return phases


def build(run, k6, events, ml_state=None):
    run_id = run["run_id"]
    mode = run["mode"]
    if not re.fullmatch(r"[a-zA-Z0-9._-]{1,100}", run_id) or mode not in {"rr", "least_request", "ml"}:
        raise ValueError("Invalid run_id or mode")
    if run["source"] not in {"recorded", "test"}:
        raise ValueError("Use source=recorded or source=test")
    phases = read_phases(run)
    start, end = phases[0][0], phases[-1][1]
    # Validate that the selected Grafana interval can represent all phase boundaries.
    if any(point.microsecond % 1000 for phase in phases for point in phase[:2]):
        raise ValueError("Phase boundaries must be representable as milliseconds")
    dash = json.loads(Path(__file__).with_name("cortex-gateway.json").read_text(encoding="utf-8"))
    suffix = hashlib.sha256(f"{run_id}:{run['source']}".encode()).hexdigest()[:16]
    marker = "ТЕСТ · " if run["source"] == "test" else ""
    dash.update(
        uid=f"cortex-cor74-{suffix}", title=f"CORTEX · {marker}{mode} · {run_id}",
        time={"from": start.isoformat(), "to": end.isoformat()},
        templating={"list": [{
            "name": "replay", "label": "Источник выгрузки", "type": "datasource",
            "query": DATASOURCE["type"], "refresh": 1, "options": [],
        }]},
    )
    # Prometheus rows belong to the live dashboard. The replay has its own static interval.
    dash["panels"] = [panel for panel in dash["panels"] if panel["id"] in {1, 2, 3, 4, 5, 11, 12, 13}]
    panels = {panel["id"]: panel for panel in dash["panels"]}
    phase_panel = panels[1]
    phase_panel.pop("options")
    phase_rows = [(p_start, [name]) for p_start, _, name in phases]
    phase_rows.append((end, [phases[-1][2]]))
    plot(phase_panel, f"{marker}Фазы · {run_id}", "Границы фаз из журнала UTC.", "none",
         ["Фаза"], phase_rows, "state-timeline")
    phase_panel["options"]["mergeValues"] = True
    phase_panel["gridPos"]["h"] = 5

    buckets = client_buckets(k6, start, end) if k6 else {}
    if k6 and not buckets:
        raise ValueError("No order_duration_ms points in the phase interval")
    if k6:
        limits = [(timestamp(item["start"]), timestamp(item["end"])) for item in run["k6_coverage"]]
        if not limits or any(not start <= left < right <= end for left, right in limits):
            raise ValueError("k6_coverage must be inside the phase interval")
        if any(left[1] > right[0] for left, right in zip(limits, limits[1:])):
            raise ValueError("k6_coverage must be in UTC order and without overlaps")
        # Include explicit gaps. A second gets a value only with declared complete coverage.
        seconds = []
        cursor = start.replace(microsecond=0)
        while cursor < end:
            covered = any(left <= cursor and cursor + timedelta(seconds=1) <= right
                          for left, right in limits)
            seconds.append((cursor, buckets.get(cursor, []) if covered else None))
            cursor += timedelta(seconds=1)
        statuses = sorted({status for items in buckets.values() for _, status, _ in items})
        uids = sorted({uid for items in buckets.values() for _, _, uid in items})
        source = "k6 order_duration_ms, полные интервалы 1 с по времени точки экспорта после ответа."
        plot(panels[2], "Завершённые HTTP-запросы к Gateway", source, "reqps", ["RPS"],
             [(point, [None if items is None else len(items)]) for point, items in seconds])
        plot(panels[3], "Коды ответов клиента", source + " Код 0 обозначает транспортную ошибку.",
             "reqps", statuses, [
                 (point, [None if items is None else sum(status == key for _, status, _ in items)
                          for key in statuses]) for point, items in seconds
             ])
        latency = []
        for point, items in seconds:
            durations = sorted(duration for duration, _, _ in items or [])
            latency.append((point, [durations[math.ceil(q * len(durations)) - 1] if durations else None
                                    for q in (0.50, 0.95, 0.99)]))
        plot(panels[4], "Клиентская задержка · p50 / p95 / p99", source + " Метод ближайшего ранга.",
             "ms", ["p50", "p95", "p99"], latency)
        plot(panels[5], "Доли запросов по репликам", source + " unmatched — UID не подтверждён.",
             "percent", uids, [
                 (point, [100 * sum(uid == key for _, _, uid in items) / len(items) if items else None
                          for key in uids]) for point, items in seconds
             ])
    else:
        dash["panels"] = [panel for panel in dash["panels"] if panel["id"] not in {2, 3, 4, 5}]

    fallback = fallback_buckets(events, run, start, end) if events else {}
    if fallback:
        reasons = sorted({reason for counts in fallback.values() for reason in counts})
        plot(panels[12], "Причины перехода на RR", "Наблюдаемые RequestCompleted по finished_at. "
             "Потерянные события не попадают в выборку. Пропущенные значения не заполняются.",
             "ops", reasons, [(point, [counts.get(reason) for reason in reasons])
                              for point, counts in sorted(fallback.items())])
        panels[12]["fieldConfig"]["defaults"]["custom"]["lineWidth"] = 0
    else:
        panels[12]["options"]["content"] = "В выбранной выгрузке нет наблюдений fallback_reason."

    if ml_state:
        if mode != "ml":
            raise ValueError("ML state can only be attached to a run in ml mode")
        age_rows, breaker_rows = [], []
        for sample in records(ml_state):
            point = timestamp(sample["time"])
            if not start <= point < end:
                continue
            if "snapshot_age_seconds" in sample:
                age = sample["snapshot_age_seconds"]
                if age is not None and (not math.isfinite(age) or age < 0):
                    raise ValueError("Invalid snapshot age")
                age_rows.append((point, [age]))
            if "circuit_state" in sample:
                state = sample["circuit_state"]
                if state not in {None, "CLOSED", "OPEN", "HALF_OPEN"}:
                    raise ValueError("Invalid Circuit Breaker state")
                # Use distinct numeric levels for sampled states without implying durations.
                value = {None: None, "CLOSED": 0, "HALF_OPEN": 1, "OPEN": 2}[state]
                breaker_rows.append((point, [value]))
        if any(values[0] is not None for _, values in age_rows):
            plot(panels[11], f"{marker}Возраст снимка ML", "Возраст последнего валидного снимка.",
                 "s", ["Возраст"], sorted(age_rows, key=lambda row: row[0]))
            panels[11]["fieldConfig"]["defaults"]["custom"]["lineWidth"] = 0
        if any(values[0] is not None for _, values in breaker_rows):
            plot(panels[13], f"{marker}Состояние Circuit Breaker",
                 "Наблюдения из журнала ML. 0 — CLOSED, 1 — HALF_OPEN, 2 — OPEN.",
                 "none", ["Состояние"], sorted(breaker_rows, key=lambda row: row[0]))
            panels[13]["fieldConfig"]["defaults"]["custom"]["lineWidth"] = 0

    for panel in dash["panels"]:
        pos = panel["gridPos"]
        if panel["id"] in {2, 3, 4, 5}:
            pos["y"] += 1
        if panel["id"] in {11, 12, 13}:
            pos["y"] = 21 if k6 else 5
    return dash


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True, help="UTC phases and run metadata JSON")
    parser.add_argument("--k6", type=Path, help="k6 --out json file for this run")
    parser.add_argument("--events", type=Path, help="RequestCompleted JSONL")
    parser.add_argument("--ml-state", type=Path, help="Observed ML age and breaker state JSONL")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    if not (args.k6 or args.events or args.ml_state):
        parser.error("Pass --k6, --events or --ml-state")
    try:
        run = json.loads(args.run.read_text(encoding="utf-8-sig"))
        output = build(run, args.k6, args.events, args.ml_state)
        with args.out.open("x", encoding="utf-8") as stream:
            json.dump(output, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
