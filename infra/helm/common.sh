#!/usr/bin/env bash
set -euo pipefail
helm_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source "$helm_dir/versions.env"
export KUBECONFIG="${KUBECONFIG:-$HOME/.kube/cortex-local.yaml}"
HELM="${HELM:-helm}"
helm_cache_dir="${CORTEX_HELM_CACHE_DIR:-$helm_dir/.cache}"
command -v "$HELM" >/dev/null || { echo 'Install Helm or set HELM to its executable.' >&2; exit 1; }
check_cluster() {
  [[ $(kubectl config current-context) == cortex-local ]] || {
    echo 'Expected context cortex-local; refusing another cluster.' >&2; exit 1;
  }
  kubectl --request-timeout=20s get node cortex-local >/dev/null
  kubectl wait --for=condition=Ready node/cortex-local --timeout=120s
  kubectl get storageclass local-path >/dev/null
}
prepare_charts() {
  mkdir -p "$helm_cache_dir/charts"
  case "$1" in
    kafka)
      repository=strimzi; repo_url=https://strimzi.io/charts/
      chart=strimzi-kafka-operator; version=$STRIMZI_VERSION
      archive_name=strimzi-kafka-operator-helm-3-chart; release=cortex-strimzi; values=strimzi ;;
    monitoring)
      repository=prometheus-community; repo_url=https://prometheus-community.github.io/helm-charts
      chart=kube-prometheus-stack; version=$MONITORING_VERSION
      archive_name=$chart; release=cortex-monitoring; values=monitoring ;;
    otel)
      repository=open-telemetry; repo_url=https://open-telemetry.github.io/opentelemetry-helm-charts
      chart=opentelemetry-collector; version=$OTEL_VERSION
      archive_name=$chart; release=cortex-otel; values=otel ;;
    *) echo "Unknown component: $1" >&2; exit 1 ;;
  esac
  "$HELM" repo add "$repository" "$repo_url" --force-update
  "$HELM" repo update "$repository"
  "$HELM" pull "$repository/$chart" --version "$version" -d "$helm_cache_dir/charts"
  archive="$helm_cache_dir/charts/$archive_name-$version.tgz"
  "$HELM" lint "$archive" -f "$helm_dir/values/$values.yaml"
  "$HELM" template "$release" "$archive" --namespace cortex-system \
    --include-crds -f "$helm_dir/values/$values.yaml" > "$helm_cache_dir/$values-rendered.yaml"
}
