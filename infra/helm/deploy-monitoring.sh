#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
check_cluster
prepare_charts monitoring
kubectl get namespace cortex-system >/dev/null
"$HELM" upgrade --install cortex-monitoring "$archive" \
  -n cortex-system -f "$helm_dir/values/monitoring.yaml" --wait --timeout 15m
