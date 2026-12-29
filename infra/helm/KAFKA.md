# Kafka: подзадача 2.1

Предварительно подготовить [локальный k3s](../k3s/README.md).
В Ubuntu/WSL нужны Helm и kubectl, контекст `cortex-local`, StorageClass `local-path`.
Helm можно указать через `HELM=/absolute/path/to/helm`.

```bash
bash infra/helm/deploy-kafka.sh
bash infra/helm/verify-kafka.sh
```

Strimzi 1.3.1 устанавливается Helm-чартом; Kafka 4.3.2 создаётся оператором
по `manifests/kafka.yaml` (API `kafka.strimzi.io/v1`, KRaft 4.3-IV0).
Один узел совмещает роли broker/controller, heap 512 MiB, PVC `local-path` 5 GiB.
Это локальный профиль без HA; внутренний listener PLAINTEXT без аутентификации.

Bootstrap: `cortex-kafka-kafka-bootstrap.cortex-system.svc.cluster.local:9092`.
Топики задаются в `manifests/topics.yaml`:

| Топик | Партиции | Retention | Лимит / партицию |
| --- | --- | --- | --- |
| cortex.telemetry.metrics | 3 | 24 ч | 256 MiB |
| cortex.telemetry.spans | 3 | 24 ч | 256 MiB |
| cortex.alerts.system | 1 | 7 дней | 128 MiB |

Для каждого топика настроены `segment.bytes=16777216` (16 MiB) и
`segment.ms=300000` (5 минут). Kafka открывает новый сегмент при записи
после достижения предела размера или возраста активного сегмента.

Replication factor — 1. Автосоздание топиков отключено. Повторный запуск применяет
те же настройки; `deleteClaim: false` сохраняет Kafka PVC при удалении CR.
Kubeconfig, прокси и пароли не хранить в Git. Архивы/рендеры находятся в `.cache/`.

Проверка отправляет событие `type=infra.smoke` с уникальным `event_id` в alerts,
затем читает его обратно штатным Kafka-клиентом внутри broker pod.
Тестовое событие удалится по retention; это ещё не интеграция Alertmanager.

Фактически проверено 2026-12-02: Kafka Ready, три топика Ready, PVC Bound,
уникальное сообщение успешно записано и прочитано (`verify-kafka.sh`: PASS).

Источники: [Strimzi Helm](https://strimzi.io/docs/operators/latest/deploying.html#deploying-cluster-operator-helm-chart-str),
[single-node KRaft](https://github.com/strimzi/strimzi-kafka-operator/blob/main/examples/kafka/kafka-single-node.yaml).
