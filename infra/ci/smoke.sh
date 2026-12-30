#!/usr/bin/env bash
set -euo pipefail

kube=(kubectl --context kind-cortex-ci --namespace cortex-ci)
exec > >(tee ci-results/smoke.log) 2>&1

collect_results() {
    if [[ -n "${forward_pid:-}" ]]; then
        kill "$forward_pid" 2>/dev/null || true
    fi
    "${kube[@]}" get deployments,pods,services -o wide || true
    "${kube[@]}" get deployments,pods -o json > ci-results/kubernetes-status.json || true
    "${kube[@]}" get events --sort-by=.lastTimestamp || true
}
trap collect_results EXIT

kind version
"${kube[@]}" version
"${kube[@]}" create namespace cortex-ci

deployments=()
declare -A image_by_service
while IFS= read -r image; do
    image_id=$(docker image inspect --format '{{.Id}}' "$image")
    printf '%s %s\n' "$image_id" "$image"
    kind load docker-image --name cortex-ci "$image"
    service="${image##*/}"
    service="${service%:*}"
    deployments+=("$service")
    image_by_service["$service"]=$image
done < ci-results/images.txt

"${kube[@]}" apply -k .ci-build/smoke

for service in "${deployments[@]}"; do
    "${kube[@]}" rollout status "deployment/$service" --timeout=180s
    "${kube[@]}" get "deployment/$service" -o json | jq -e --arg image "${image_by_service[$service]}" '
      .spec.replicas > 0 and
      .status.readyReplicas == .spec.replicas and
      any(.spec.template.spec.containers[]; .image == $image and .readinessProbe != null)
    ' > /dev/null
done

if [[ " ${deployments[*]} " == *" order-service "* ]]; then
    target=order-service
    port=8081
    if [[ " ${deployments[*]} " == *" gateway "* ]]; then
        pod=$("${kube[@]}" get pods -l app=order-service -o json |
            jq -ce '[.items[] | select(.metadata.deletionTimestamp == null and
                any(.status.conditions[]; .type == "Ready" and .status == "True"))][0]')
        pod_uid=$(jq -er '.metadata.uid' <<< "$pod")
        origin=$(jq -er '"http://" + .status.podIP + ":8081"' <<< "$pod")
        config=$(jq -cn --arg uid "$pod_uid" --arg origin "$origin" \
            '{cortex:{gateway:{replicas:[{$uid,$origin}]}}}')
        "${kube[@]}" set env deployment/gateway "SPRING_APPLICATION_JSON=$config"
        "${kube[@]}" rollout status deployment/gateway --timeout=180s
        target=gateway
        port=8080
    fi

    "${kube[@]}" port-forward "deployment/$target" "18081:$port" > ci-results/port-forward.log 2>&1 &
    forward_pid=$!
    curl --fail --silent --show-error --retry 8 --retry-connrefused --retry-delay 1 --max-time 5 \
        http://127.0.0.1:18081/actuator/health/readiness > ci-results/http-readiness.json
    status=$(curl --silent --show-error --max-time 10 \
        --dump-header ci-results/order-headers.txt --output ci-results/order-response.json --write-out '%{http_code}' \
        --header 'Content-Type: application/json' --data '{"order_id":"ci-order","amount_minor":12500,"currency":"RUB"}' \
        http://127.0.0.1:18081/api/v1/orders)
    [[ "$status" == 200 ]]
    jq -e '.order_id == "ci-order" and .status == "paid" and (.order_pod_uid | type == "string" and length > 0)' \
        ci-results/order-response.json > /dev/null
    if [[ "$target" == gateway ]]; then
        selected=$(awk 'tolower($1) == "x-cortex-selected-pod:" {sub(/\r$/, "", $2); print $2}' ci-results/order-headers.txt)
        jq -e --arg uid "$pod_uid" '.order_pod_uid == $uid' ci-results/order-response.json > /dev/null
        [[ "$selected" == "$pod_uid" ]]
    fi
    echo "Order HTTP contract passed through $target."
fi

echo "Readiness passed: ${deployments[*]}"
