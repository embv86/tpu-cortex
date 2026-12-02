#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
for deployment in cortex-monitoring-grafana cortex-monitoring-operator cortex-monitoring-kube-state-metrics; do
  kubectl -n cortex-system rollout status "deployment/$deployment" --timeout=180s
done
kubectl -n cortex-system rollout status daemonset/cortex-monitoring-prometheus-node-exporter --timeout=180s
kubectl -n cortex-system rollout status statefulset/prometheus-cortex-monitoring-prometheus --timeout=180s
work_dir=$(mktemp -d)
pids=()
cleanup() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
  rm -rf -- "$work_dir"
}
trap cleanup EXIT
export PROM_PORT=${PROM_PORT:-19090} GRAFANA_PORT=${GRAFANA_PORT:-13000}
for entry in "cortex-monitoring-prometheus $PROM_PORT 9090" "cortex-monitoring-grafana $GRAFANA_PORT 80"; do
  read -r service local_port remote_port <<< "$entry"
  kubectl -n cortex-system port-forward --address 127.0.0.1 "service/$service" \
    "$local_port:$remote_port" >"$work_dir/$service.log" 2>&1 &
  pids+=("$!")
done
for attempt in $(seq 1 30); do
  ready=true
  for pid in "${pids[@]}"; do
    kill -0 "$pid" 2>/dev/null || { cat "$work_dir/"*.log >&2; exit 1; }
  done
  for service in cortex-monitoring-prometheus cortex-monitoring-grafana; do
    grep -q 'Forwarding from' "$work_dir/$service.log" || ready=false
  done
  if $ready; then break; fi
  sleep 1
done
$ready || { cat "$work_dir/"*.log >&2; exit 1; }
python3 - <<'PY'
import base64, json, os, subprocess, time, urllib.parse, urllib.request
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
def get(url, headers=None):
    with opener.open(urllib.request.Request(url, headers=headers or {}), timeout=5) as response:
        return json.load(response)
prom = 'http://127.0.0.1:' + os.environ['PROM_PORT']
grafana = 'http://127.0.0.1:' + os.environ['GRAFANA_PORT']
secret = json.loads(subprocess.check_output([
    'kubectl', '-n', 'cortex-system', 'get', 'secret', 'cortex-monitoring-grafana', '-o', 'json']))
user = base64.b64decode(secret['data']['admin-user']).decode()
password = base64.b64decode(secret['data']['admin-password']).decode()
auth = {'Authorization': 'Basic ' + base64.b64encode((user + ':' + password).encode()).decode()}
for attempt in range(60):
    try:
        assert get(grafana + '/api/health')['database'] == 'ok'
        for metric in ['kube_node_info', 'node_uname_info',
                       'container_cpu_usage_seconds_total{namespace="cortex-system",pod!=""}',
                       'container_memory_working_set_bytes{namespace="cortex-system",pod!=""}']:
            result = get(prom + '/api/v1/query?' + urllib.parse.urlencode({'query': metric}))
            assert result['status'] == 'success' and result['data']['result'], metric
        datasource = next(d for d in get(grafana + '/api/datasources', auth)
                          if d['type'] == 'prometheus' and d['isDefault'])
        assert get(grafana + '/api/datasources/uid/' + datasource['uid'] + '/health', auth)['status'] == 'OK'
        print('PASS: Grafana and its default Prometheus datasource healthy; node and pod CPU/memory metrics collected.')
        break
    except Exception:
        if attempt == 59:
            raise
        time.sleep(2)
PY
