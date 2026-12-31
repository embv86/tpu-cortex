"""Check OTLP/HTTP, Prometheus and Grafana, and identify traces read from Kafka."""
import argparse
import json
import os
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def request(url, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    req = urllib.request.Request(url, data, {"Content-Type": "application/json"})
    with opener.open(req, timeout=5) as response:
        result = json.load(response)
    return result


def retry(check, description, attempts=60):
    last = None
    for _ in range(attempts):
        try:
            if check():
                print(f"PASS: {description}", flush=True)
                return
        except Exception as error:
            last = error
        time.sleep(2)
    raise RuntimeError(f"{description}: {last or 'condition not met'}")


def verify_http():
    otlp = f"http://127.0.0.1:{os.environ.get('OTLP_PORT', '14318')}"
    prom = f"http://127.0.0.1:{os.environ.get('PROM_PORT', '19090')}"
    grafana = f"http://127.0.0.1:{os.environ.get('GRAFANA_PORT', '13000')}"
    retry(lambda: request(grafana + "/api/health").get("database") == "ok", "Grafana database")
    retry(lambda: request(prom + "/api/v1/query?query=up")["status"] == "success", "Prometheus API")
    trace_id = uuid.uuid4().hex
    now = time.time_ns()
    resource = {"attributes": [{"key": "service.name", "value": {"stringValue": "cortex-http-smoke"}}]}
    traces = {"resourceSpans": [{"resource": resource, "scopeSpans": [{"scope": {"name": "cortex-smoke"}, "spans": [{
        "traceId": trace_id, "spanId": uuid.uuid4().hex[:16], "name": "infra-acceptance",
        "kind": 2, "startTimeUnixNano": str(now), "endTimeUnixNano": str(now + 1000000),
        "status": {"code": 1},
    }]}]}]}
    metrics = {"resourceMetrics": [{"resource": resource, "scopeMetrics": [{"scope": {"name": "cortex-smoke"}, "metrics": [{
        "name": "cortex_smoke_value", "gauge": {"dataPoints": [{
            "timeUnixNano": str(now),
            "asDouble": 42,
            "attributes": [{"key": "smoke_run_id", "value": {"stringValue": trace_id}}],
        }]},
    }]}]}]}
    logs = {"resourceLogs": [{"resource": resource, "scopeLogs": [{"logRecords": [{
        "timeUnixNano": str(now), "severityText": "INFO", "body": {"stringValue": "cortex infrastructure smoke"},
        "traceId": trace_id, "spanId": "0123456789abcdef",
    }]}]}]}
    for signal, payload in [("traces", traces), ("metrics", metrics), ("logs", logs)]:
        def send(signal=signal, payload=payload):
            result = request(otlp + "/v1/" + signal, payload)
            if result.get("partialSuccess"):
                raise RuntimeError(f"OTLP partial rejection: {result}")
            return True
        retry(send, f"OTLP HTTP {signal}")
    Path(os.environ["TRACE_ID_FILE"]).write_text(trace_id)
    query = urllib.parse.urlencode({"query": f'timestamp(cortex_smoke_value{{smoke_run_id="{trace_id}"}} == 42)'})

    def current_sample():
        result = request(prom + "/api/v1/query?" + query)
        for item in result["data"]["result"]:
            sample_time = float(item["value"][1])
            if item["metric"].get("smoke_run_id") == trace_id and sample_time >= now / 1e9:
                print(f"Prometheus sample: smoke_run_id={trace_id} value=42 scraped_at_unix={sample_time}", flush=True)
                return True
        return False

    retry(current_sample, "Fresh OTLP metric collected by Prometheus")


def verify_kafka_traces(records, http_id, grpc_service):
    http_found = False
    grpc_ids = set()
    for line in records:
        try:
            record = json.loads(line)
        except json.JSONDecodeError:
            continue
        if not isinstance(record, dict):
            continue
        for resource_spans in record.get("resourceSpans", []):
            attributes = resource_spans.get("resource", {}).get("attributes", [])
            service = next(
                (attr["value"].get("stringValue") for attr in attributes if attr.get("key") == "service.name"),
                None,
            )
            for scope in resource_spans.get("scopeSpans", []):
                for span in scope.get("spans", []):
                    trace_id = span.get("traceId", "").lower()
                    if len(trace_id) != 32 or any(char not in "0123456789abcdef" for char in trace_id):
                        continue
                    if trace_id == "0" * 32:
                        continue
                    if service == "cortex-http-smoke" and trace_id == http_id:
                        http_found = True
                    if service == grpc_service:
                        grpc_ids.add(trace_id)
    if not http_found or len(grpc_ids) != 1 or http_id in grpc_ids:
        raise SystemExit(f"FAIL: Kafka OTLP traces (HTTP found={http_found}, gRPC IDs={sorted(grpc_ids)}).")
    grpc_id = next(iter(grpc_ids))
    print(f"Kafka OTLP HTTP trace_id={http_id}")
    print(f"Kafka OTLP gRPC trace_id={grpc_id} service={grpc_service}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kafka-traces", nargs=3, metavar=("JSONL", "HTTP_ID_FILE", "GRPC_SERVICE"))
    args = parser.parse_args()
    if args.kafka_traces:
        records, http_id_file, grpc_service = args.kafka_traces
        with Path(records).open(encoding="utf-8") as lines:
            verify_kafka_traces(lines, Path(http_id_file).read_text().strip(), grpc_service)
    else:
        verify_http()
