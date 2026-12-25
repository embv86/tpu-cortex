"""OTLP/HTTP acceptance and Prometheus/Grafana API checks; standard library only."""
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
    "name": "cortex_smoke_value", "gauge": {"dataPoints": [{"timeUnixNano": str(now), "asDouble": 42}]},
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
query = urllib.parse.urlencode({"query": "cortex_smoke_value"})
retry(lambda: any(float(item["value"][1]) == 42 for item in
                 request(prom + "/api/v1/query?" + query)["data"]["result"]),
      "OTLP metric collected by Prometheus")
