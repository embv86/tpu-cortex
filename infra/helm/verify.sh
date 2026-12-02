#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
command -v python3 >/dev/null
kubectl -n cortex-system wait --for=condition=Ready kafka/cortex-kafka --timeout=120s
for topic in cortex.telemetry.metrics cortex.telemetry.spans cortex.alerts.system; do
  kubectl -n cortex-system wait --for=condition=Ready "kafkatopic/$topic" --timeout=120s
done
kubectl -n cortex-system rollout status deployment/cortex-otel --timeout=180s
kubectl -n cortex-system rollout status deployment/cortex-monitoring-grafana --timeout=180s
kubectl -n cortex-system rollout status statefulset/prometheus-cortex-monitoring-prometheus --timeout=180s
work_dir=$(mktemp -d)
pids=()
cleanup() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
  rm -rf -- "$work_dir"
}
trap cleanup EXIT
export OTLP_PORT=${OTLP_PORT:-14318} PROM_PORT=${PROM_PORT:-19090} GRAFANA_PORT=${GRAFANA_PORT:-13000}
for entry in "cortex-otel $OTLP_PORT 4318" "cortex-monitoring-prometheus $PROM_PORT 9090" \
  "cortex-monitoring-grafana $GRAFANA_PORT 80"; do
  read -r service local_port remote_port <<< "$entry"
  kubectl -n cortex-system port-forward --address 127.0.0.1 "service/$service" \
    "$local_port:$remote_port" >"$work_dir/$service.log" 2>&1 &
  pids+=("$!")
done
# Refuse a port collision rather than accidentally testing a different service.
for attempt in $(seq 1 30); do
  all_ready=true
  for pid in "${pids[@]}"; do
    kill -0 "$pid" 2>/dev/null || { cat "$work_dir/"*.log >&2; exit 1; }
  done
  for service in cortex-otel cortex-monitoring-prometheus cortex-monitoring-grafana; do
    grep -q 'Forwarding from' "$work_dir/$service.log" || all_ready=false
  done
  if $all_ready; then break; fi
  sleep 1
done
$all_ready || { cat "$work_dir/"*.log >&2; exit 1; }
export TRACE_ID_FILE="$work_dir/trace-id"
python3 "$helm_dir/smoke.py"
job=$(kubectl create -f "$helm_dir/manifests/otlp-grpc-smoke.yaml" -o name)
if ! kubectl -n cortex-system wait --for=condition=Complete "$job" --timeout=200s; then
  kubectl -n cortex-system describe "$job"
  kubectl -n cortex-system logs "$job" || true
  exit 1
fi
echo "PASS: OTLP gRPC generator completed (${job##*/})."
# Kafka's own client exercises metadata, broker connectivity and real records.
broker=$(kubectl -n cortex-system get pods -l strimzi.io/name=cortex-kafka-kafka \
  -o jsonpath='{.items[0].metadata.name}')
set +e
timeout 60s kubectl -n cortex-system exec "$broker" -c kafka -- \
  /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server cortex-kafka-kafka-bootstrap:9092 --topic cortex.telemetry.spans \
  --from-beginning --timeout-ms 15000 >"$work_dir/spans.jsonl" 2>"$work_dir/consumer.log"
consumer_status=$?
set -e
# The console consumer normally exits nonzero after its idle timeout.
if ! grep -Fq "$(cat "$TRACE_ID_FILE")" "$work_dir/spans.jsonl" || \
   ! grep -Fq "${job##*/}" "$work_dir/spans.jsonl"; then
  cat "$work_dir/consumer.log" >&2
  echo "FAIL: HTTP/gRPC spans not found in Kafka (consumer exit $consumer_status)." >&2
  exit 1
fi
echo 'PASS: HTTP and gRPC OTLP traces reached Kafka; OTLP metric reached Prometheus; Grafana healthy.'
"$HELM" list -n cortex-system
kubectl -n cortex-system get pods,pvc
