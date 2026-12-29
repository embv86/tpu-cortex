# COR-134. Повторная проверка стенда Демо 1

Дата проверки — 29.12.2026. Команды инфраструктуры взяты из `dev-br`, порядок проверки нового профиля — из `main` на коммите `a17c2da`. Исторические результаты COR-9 и COR-34 сохранены в [приёмке k3s](k3s/README.md) и [приёмке Helm](helm/README.md).

Итог — все критерии COR-134 выполнены на двух установках.

## Текущий стенд

| Проверка | Фактический результат |
| --- | --- |
| Окружение и доступ | WSL2, Ubuntu 24.04.5 LTS, контекст `cortex-local`, namespace по умолчанию `cortex-apps`. API `/readyz` вернул `ok`, узел `cortex-local` — `Ready`. Namespaces `cortex-system` и `cortex-apps` — `Active`. |
| Доступные ресурсы | Узел выделяет 12 CPU, 7 981 836 KiB памяти и до 110 подов. Снимок `kubectl top node` — 662m CPU (5%) и 3346 MiB (42%). В обоих namespaces нет ResourceQuota. |
| Версии | k3s `v1.37.2+k3s1`, Helm CLI `v3.19.0` из локального кэша, Nginx `1.28.0` по выводу `nginx -v`. |
| Ingress | Через port-forward Traefik запрос с `Host: cortex.local` вернул HTTP 200 и страницу Nginx. |
| Helm-релизы | Strimzi 1.3.1 (ревизия 3), kube-prometheus-stack 94.4.0 (ревизия 4), OTel Collector chart 0.184.1 / contrib 0.166.0 (ревизия 2). Все — `deployed`. |
| Хранилище | PVC Kafka 5 GiB, Prometheus 5 GiB и Grafana 1 GiB — `Bound`, StorageClass `local-path`. |
| Сервисы | У `cortex-kafka-kafka-bootstrap` и `cortex-otel` есть готовые endpoints. У Collector доступны порты OTLP gRPC 4317 и HTTP 4318. |

После запуска WSL несколько подов ещё проходили пробы готовности, а клиент Kafka кратковременно терял подключение. После прогрева все девять подов `cortex-system` достигли готовности. Обновление или повторное развёртывание рабочего кластера не выполнялось.

### Kafka, мониторинг и OTLP

| Проверка | Результат |
| --- | --- |
| `verify-kafka.sh` | PASS (0). Kafka 4.3.2 и три топика готовы. Уникальное синтетическое событие записано и прочитано из `cortex.alerts.system`. |
| Эффективная конфигурация Kafka | `kafka-configs.sh --describe --all` вернул `segment.bytes=1073741824` и `segment.ms=604800000` для каждого из `cortex.telemetry.metrics`, `cortex.telemetry.spans` и `cortex.alerts.system`. На текущем стенде проверено чтение настроек. Фактическая ротация входит в проверку нового профиля. |
| `verify-monitoring.sh` | PASS (0). Grafana и её источник Prometheus готовы, получены метрики узла и CPU/памяти подов. |
| `verify.sh` | PASS (0). Collector принял HTTP traces/metrics/logs и gRPC-трейс. Из Kafka прочитаны два разных trace ID. В Prometheus найден свежий образец именно этого прогона. |

- HTTP trace ID — `f963160326d042b0ae8d1b61b203c7b3`.
- gRPC trace ID — `e030978be689692dd79867d6b37484c1`, Job `cortex-otlp-grpc-6h5kv`.
- Метрика — `cortex_smoke_value{smoke_run_id="f963160326d042b0ae8d1b61b203c7b3"} = 42`, время scrape в Unix — `1798554672.116`.

Готовность текущего стенда для развёртывания COR-42 и COR-47 подтверждена. Collector доступен по `cortex-otel.cortex-system.svc.cluster.local:4317` (gRPC) и `:4318` (HTTP), Kafka — по `cortex-kafka-kafka-bootstrap.cortex-system.svc.cluster.local:9092`. Проверки использовали синтетическую телеметрию. Развёртывание и сквозные проверки демо-сервисов выполняются в соответствующих задачах.

## Новый профиль

Выделенный дистрибутив WSL2 `Cortex-Demo1`, Ubuntu 24.04.5 LTS, systemd. Установка выполнена с отдельными данными и kubeconfig в Linux-файловой системе дистрибутива.

| Компонент | Цель | Результат |
| --- | --- | --- |
| k3s | `v1.37.4+k3s1` | `v1.37.4+k3s1 (75430119)`. Контекст и узел `cortex-local` внутри `Cortex-Demo1`. API `/readyz` — `ok`, узел — `Ready`. Доступно 12 CPU, 7 981 832 KiB памяти и 110 подов. |
| Helm | `4.3.3` | `v4.3.3+gcd79a89`, SHA256 архива совпал. Lint и render с CRD прошли для трёх закреплённых чартов при использовании values из `dev-br`. В рендере присутствуют CRD Strimzi и мониторинга, ServiceMonitor мониторинга и Collector. |
| Nginx | `1.30.9` | `nginx/1.30.9` по выводу `nginx -v`. Образ `nginx:1.30.9-alpine` закреплён по digest. `infra/k3s/verify.sh` завершился с PASS, ingress вернул HTTP 200 и страницу Nginx. |

При выкладке Helm 4 из каталога Windows архив чарта не удалось подготовить из-за отказа `chmod` на DrvFS. Повторный запуск использовал `CORTEX_HELM_CACHE_DIR="$HOME/.cache/cortex-helm"` внутри Linux.

Kafka вернула `segment.bytes=16777216` и `segment.ms=300000` для всех трёх топиков. Для проверки размера в одну партицию `cortex.alerts.system` отправлены 36 синтетических записей с полезной нагрузкой 512 KiB на запись, с `acks=all` и без сжатия. В PVC Kafka исходный сегмент `00000000000000000000.log` достиг 16 257 041 байта, появился сегмент `00000000000000000031.log` размером 2 622 105 байт. Ротация произошла перед записью очередной записи, которая превысила бы лимит сегмента.

После первой установки все три Helm-релиза имели статус `deployed` и ревизию 1. `verify-kafka.sh`, `verify-monitoring.sh` и `verify.sh` завершились с кодом 0. Из Kafka прочитаны HTTP-трейс `efd724a2d8754d078157a1e3e7c20839` и gRPC-трейс `146da907fa2bc6f959bf10ef2e1b93f7` (Job `cortex-otlp-grpc-kbb9r`). Prometheus вернул свежий образец `cortex_smoke_value=42` с `smoke_run_id=efd724a2d8754d078157a1e3e7c20839` и временем scrape `1798555966.689` Unix.

### Повторное развёртывание

`infra/helm/deploy.sh` перевёл все три релиза в ревизию 2 со статусом `deployed`. Снимки `имя / UID / PV / статус / размер` до и после совпали. В таблице приведены UID PVC. Каждому соответствует PV с именем `pvc-<UID>`.

| PVC | UID до и после | Статус и размер |
| --- | --- | --- |
| Grafana | `08fe2cc1-b575-424c-9845-9c3c4507e366` | `Bound`, 1 GiB |
| Kafka | `8f750266-bfe8-49c4-966c-28bccee20ec3` | `Bound`, 5 GiB |
| Prometheus | `87c90b90-d7e1-49e2-a8cb-dbfa76e7754a` | `Bound`, 5 GiB |

Все три скрипта снова завершились с кодом 0. Повторно подтверждены запись и чтение уникального сообщения Kafka, здоровье источника Grafana, метрики узла и подов, OTLP HTTP и gRPC.

- HTTP trace ID — `e76b577b183a4e6ca3cd89a1f4b2956b`.
- gRPC trace ID — `6c2f8f1af032327f32ae2dc74f21c92a`, Job `cortex-otlp-grpc-zspvq`.
- Метрика — `cortex_smoke_value{smoke_run_id="e76b577b183a4e6ca3cd89a1f4b2956b"} = 42`, время scrape в Unix — `1798556121.855`.

После истечения пяти минут у активного сегмента размером 2 622 448 байт запись одного короткого события открыла третий сегмент `00000000000000000038.log` размером 96 байт. Ротация по времени подтверждена отдельно от ротации по размеру. Файлы снимков PVC, размеров сегментов и журнал повторной выкладки сохранены в Linux-профиле проверки по пути `~/.local/state/cortex/cor-134/`.

### Возврат к исходному стенду

После приёмки служба k3s в `Cortex-Demo1` штатно остановлена и дистрибутив выключен. В исходном `Ubuntu-24.04` повторно проверены k3s `v1.37.2+k3s1`, готовность узла и всех девяти подов `cortex-system`, три прежние привязки PV и HTTP 200 через Traefik с Nginx 1.28.0.

Воспроизводимые команды развёртывания и проверки описаны в [инструкции k3s](k3s/README.md) и [инструкции Helm](helm/README.md). Порядок для нового профиля доступен из рабочей ветки по `git show main:docs/md/Stack.md`.
