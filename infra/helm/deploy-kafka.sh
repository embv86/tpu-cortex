#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
prepare_charts kafka
kubectl apply -f "$helm_dir/../k3s/manifests/namespaces.yaml"
"$HELM" upgrade --install cortex-strimzi "$archive" \
  -n cortex-system -f "$helm_dir/values/strimzi.yaml" --wait --timeout 10m
kubectl wait --for=condition=Established crd/kafkas.kafka.strimzi.io \
  crd/kafkanodepools.kafka.strimzi.io crd/kafkatopics.kafka.strimzi.io --timeout=120s
kubectl apply -f "$helm_dir/manifests/kafka.yaml"
kubectl wait -n cortex-system --for=condition=Ready kafka/cortex-kafka --timeout=600s
kubectl apply -f "$helm_dir/manifests/topics.yaml"
for topic in cortex.telemetry.metrics cortex.telemetry.spans cortex.alerts.system; do
  kubectl wait -n cortex-system --for=condition=Ready "kafkatopic/$topic" --timeout=180s
done
