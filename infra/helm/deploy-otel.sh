#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
kubectl -n cortex-system wait --for=condition=Ready kafka/cortex-kafka --timeout=120s
kubectl get crd servicemonitors.monitoring.coreos.com >/dev/null
prepare_charts otel
"$HELM" upgrade --install cortex-otel "$archive" \
  -n cortex-system -f "$helm_dir/values/otel.yaml" --wait --timeout 10m
