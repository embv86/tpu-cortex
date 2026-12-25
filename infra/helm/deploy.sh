#!/usr/bin/env bash
set -euo pipefail
helm_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
for component in kafka monitoring otel; do
  bash "$helm_dir/deploy-$component.sh"
done
echo 'Deployment ready. Run bash infra/helm/verify.sh for data-path acceptance.'
