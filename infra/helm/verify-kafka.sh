#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
kubectl -n cortex-system wait --for=condition=Ready kafka/cortex-kafka --timeout=120s
for topic in cortex.telemetry.metrics cortex.telemetry.spans cortex.alerts.system; do
  kubectl -n cortex-system wait --for=condition=Ready "kafkatopic/$topic" --timeout=120s
done
broker=$(kubectl -n cortex-system get pods -l strimzi.io/name=cortex-kafka-kafka \
  -o jsonpath='{.items[0].metadata.name}')
event_id="infra-smoke-$(date +%s%N)-$RANDOM"
payload="{\"event_id\":\"$event_id\",\"type\":\"infra.smoke\",\"service\":\"kafka-acceptance\"}"
printf '%s\n' "$payload" | kubectl -n cortex-system exec -i "$broker" -c kafka -- \
  /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server cortex-kafka-kafka-bootstrap:9092 \
  --topic cortex.alerts.system --producer-property acks=all
output=$(mktemp)
trap 'rm -f -- "$output"' EXIT
status=0
timeout 60s kubectl -n cortex-system exec "$broker" -c kafka -- \
  /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server cortex-kafka-kafka-bootstrap:9092 \
  --topic cortex.alerts.system --from-beginning --timeout-ms 10000 >"$output" 2>&1 || status=$?
if ! grep -Fq "$event_id" "$output"; then
  cat "$output" >&2
  echo "FAIL: Kafka smoke event not found (consumer exit $status)." >&2
  exit 1
fi
echo 'PASS: Kafka Ready, three topics Ready, unique event produced and consumed.'
