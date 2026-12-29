#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"
if [[ $# == 0 ]]; then set -- kafka monitoring otel; fi
for component in "$@"; do prepare_charts "$component"; done
printf 'PASS: selected pinned charts linted and rendered into %s.\n' "$helm_cache_dir"
