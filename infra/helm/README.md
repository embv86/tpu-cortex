# Инфраструктурные Helm-чарты CORTEX (локальный k3s)

Задача № 2: Kafka, Prometheus/Grafana и OpenTelemetry Collector.
Предварительно выполнить [подготовку k3s](../k3s/README.md).
Все компоненты размещаются в `cortex-system`; скрипты требуют контекст
`cortex-local`, узел `cortex-local` и StorageClass `local-path`.

## Состав и ограничения

| Компонент | Чарт / версия | Настройка |
| --- | --- | --- |
| Kafka | Strimzi operator 1.3.1 | Один KRaft broker/controller, PVC 5 GiB, heap 512 MiB |
| Мониторинг | kube-prometheus-stack 94.4.0 | Prometheus, Grafana, node-exporter, kube-state-metrics |
| Collector | opentelemetry-collector 0.184.1 / contrib 0.166.0 | Deployment, OTLP gRPC/HTTP, Kafka и Prometheus exporters |

Версии закреплены в `versions.env`; версии зависимых образов задаются чартами.
Kafka 4.3.2 и metadataVersion 4.3-IV0 закреплены в `manifests/kafka.yaml`.
Kafka создаётся через `KafkaNodePool`/`Kafka`, топики — через `KafkaTopic`;
Helm управляет оператором, а CR-манифесты хранятся отдельно в `manifests/`.

Профиль рассчитан на локальную разработку, не обеспечивает HA. Ориентир:
4 CPU, 8 GiB памяти WSL и не менее 15 GiB свободного места для образов и PVC.
Суммарные лимиты могут превышать доступную память; для более тяжёлой нагрузки
нужно увеличить ресурсы или уменьшить retention. Данные привязаны к одному узлу.
Kafka использует внутренний PLAINTEXT без аутентификации. Ingress/NodePort
не создаются; интерфейсы открываются только через loopback port-forward.

Prometheus хранит данные на PVC 5 GiB до 2 дней / 4 GB, Grafana — на PVC 1 GiB.
Alertmanager отключён: уведомления и публикация alert-событий — следующая интеграция.
Для k3s отключены отдельные scrape-конфигурации etcd, scheduler,
controller-manager и kube-proxy: стандартные endpoints полного Kubernetes
для этих встроенных компонентов здесь не используются.
Для node-exporter задан `mountPropagation: None`: корневой mount WSL не является
shared/slave. Новые вложенные mount после запуска exporter могут не появиться
в контейнере; CPU, память и существующие файловые системы доступны для мониторинга.

## Установка

Команды выполнять в Ubuntu/WSL из корня репозитория. Требуются `kubectl`,
Helm `4.3.3` для нового профиля, `curl` и Python 3 (для приёмки). Helm установить по
[официальной инструкции](https://helm.sh/docs/intro/install/), проверив SHA256.
Системная установка необязательна: можно передать `HELM=/absolute/path/to/helm`.
Для проекта на диске Windows из WSL задать `CORTEX_HELM_CACHE_DIR="$HOME/.cache/cortex-helm"`,
чтобы Helm сохранял архивы и рендеры на файловой системе Linux.
Kubeconfig и настройки прокси остаются вне Git.

```bash
export KUBECONFIG="$HOME/.kube/cortex-local.yaml"
bash infra/helm/render.sh  # lint + template, кластер не изменяет
bash infra/helm/deploy.sh
bash infra/helm/verify.sh
```

Подзадачи можно выполнять отдельно, сохраняя порядок зависимостей:

```bash
bash infra/helm/deploy-kafka.sh
bash infra/helm/verify-kafka.sh
bash infra/helm/deploy-monitoring.sh
bash infra/helm/verify-monitoring.sh
bash infra/helm/deploy-otel.sh
bash infra/helm/verify.sh
```

Профильные инструкции: [Kafka](KAFKA.md), [мониторинг](MONITORING.md).
Отдельный рендер: `bash infra/helm/render.sh kafka` (либо `monitoring`, `otel`).

`deploy.sh` сам выполняет render, затем ждёт готовности каждого компонента.
Повторный запуск применяет те же values через `helm upgrade --install` и
`kubectl apply`, данные PVC сохраняются. Рендеры/архивы в `.cache/` исключены из Git:
в частности, рендер Grafana может содержать сгенерированный пароль.
При ошибке установка останавливается, уже созданные ресурсы сохраняются для диагностики.
Обновления CRD операторов требуют отдельного изучения upstream upgrade notes;
обычный `helm upgrade` не гарантирует обновления CRD из каталога `crds/`.

Если образы не скачиваются, проверить локальный прокси по инструкции k3s.
Скрипты не меняют сетевые настройки станции.

## Потоки данных и адреса

| Назначение | Адрес внутри кластера |
| --- | --- |
| Kafka bootstrap | `cortex-kafka-kafka-bootstrap.cortex-system.svc.cluster.local:9092` |
| OTLP gRPC | `cortex-otel.cortex-system.svc.cluster.local:4317` |
| OTLP HTTP | `http://cortex-otel.cortex-system.svc.cluster.local:4318` |
| Prometheus | `http://cortex-monitoring-prometheus.cortex-system.svc.cluster.local:9090` |
| Grafana | `http://cortex-monitoring-grafana.cortex-system.svc.cluster.local` |

- OTLP traces → batch/очередь Collector → `cortex.telemetry.spans` в формате
  **OTLP JSON**. Это транспортный формат инфраструктуры, а не утверждённая
  прикладная схема отдельных полей из чернового ТЗ. Потребитель должен разбирать
  `resourceSpans/scopeSpans/spans`; преобразование схемы — отдельная задача.
- OTLP metrics → Prometheus exporter `:8889` → ServiceMonitor → Prometheus → Grafana.
  Внутренние метрики Collector `:8888` также собираются через ServiceMonitor.
- OTLP logs → debug exporter (только диагностические сводки в stdout).
  Долговременное хранение логов пока не настроено.
- Топики `cortex.telemetry.metrics` и `cortex.alerts.system` созданы для следующих
  компонентов. Collector не пишет OTLP-метрики в прикладной JSON-топик metrics,
  поскольку его схема из ТЗ отличается от OTLP. Продюсер шлюза появится позже.

Kafka: три партиции для metrics/spans и одна для alerts; replication factor 1.
Retention metrics/spans — 24 часа, alerts — 7 дней, с ограничением размера каждой
партиции. Очередь Collector ограничена и находится в памяти: при длительном
отказе Kafka или перезапуске Collector возможна потеря телеметрии.
Jaeger и RAG в эту задачу не входят; трейсы проверяются чтением Kafka.

## Доступ к интерфейсам

В отдельных терминалах WSL:

```bash
kubectl -n cortex-system port-forward --address 127.0.0.1 service/cortex-monitoring-grafana 13000:80
kubectl -n cortex-system port-forward --address 127.0.0.1 service/cortex-monitoring-prometheus 19090:9090
```

Открыть [Grafana](http://localhost:13000) или [Prometheus](http://localhost:19090).
Логин Grafana — `admin`; пароль генерируется чартом и хранится в Secret.
Получить его локально (не сохранять вывод в Git или отчётах):

```bash
kubectl -n cortex-system get secret cortex-monitoring-grafana -o jsonpath='{.data.admin-password}' | base64 --decode; echo
```

В Grafana уже настроен datasource Prometheus и стандартные Kubernetes dashboards.
В Explore проверить `up` и `cortex_smoke_value` после приёмки.

## Приёмка и диагностика

`verify.sh` проверяет готовность Kafka/топиков, Prometheus, Grafana и Collector;
создаёт временные port-forward (14318, 19090, 13000), отправляет OTLP HTTP
traces/metrics/logs и gRPC-трейс через Job `telemetrygen`, проверяет свежий
образец метрики со значением 42 и меткой `smoke_run_id` текущего прогона,
читает оба трейса из Kafka и выводит их trace ID.
Образ gRPC-генератора `telemetrygen:v0.165.1` закреплён по SHA256;
его версия независима от версии Collector. Имя Job используется как уникальное
`service.name`, чтобы проверка не принимала старый gRPC-трейс за новый.
Job удаляется TTL-контроллером через 10 минут; port-forward завершаются при выходе.
При занятых портах сначала остановить свои port-forward или передать другие:

```bash
OTLP_PORT=24318 PROM_PORT=29090 GRAFANA_PORT=23000 bash infra/helm/verify.sh
```

Приёмка проверяет инфраструктуру. KPI ML-маршрутизации измеряются в сценарии Демо 1.
Результаты повторной проверки и статус нового профиля записаны в [протоколе COR-134](../COR-134-Verification.md).

```bash
helm list -n cortex-system
kubectl -n cortex-system get pods,pvc,kafka,kafkatopic
kubectl -n cortex-system get events --sort-by=.metadata.creationTimestamp
kubectl -n cortex-system logs deployment/strimzi-cluster-operator --tail=100
kubectl -n cortex-system logs deployment/cortex-otel --tail=100
kubectl -n cortex-system get servicemonitor
```

Не удалять namespace/PV/PVC для устранения ошибок. Kafka PVC имеет
`deleteClaim: false`; удаление Helm-релиза оператора не является удалением Kafka.

## Подтверждённая приёмка 2026-12-02

- Kafka 4.3.2 Ready, три топика Ready; уникальное сообщение записано и прочитано.
- Prometheus собирает `kube_node_info`, `node_uname_info`,
  `container_cpu_usage_seconds_total` и `container_memory_working_set_bytes`
  для подов `cortex-system`.
- Grafana открылась в браузере Windows; API подтвердил default Prometheus
  Data Source и его health `OK`. Учётные данные в отчётах не сохранялись.
- Collector 0.166.0 принял OTLP HTTP traces/metrics/logs без partial rejection;
  gRPC Job завершился успешно. Уникальные HTTP/gRPC-трейсы прочитаны из Kafka,
  значение `cortex_smoke_value=42` найдено в Prometheus; проверка `verify.sh`: PASS.
- Все рабочие поды инфраструктуры Ready, PVC Kafka/Prometheus/Grafana Bound.
- Повторный запуск `deploy.sh` успешно выполнил upgrade всех трёх релизов;
  Kafka CR/NodePool/топики остались без изменений. Helm lint/template прошли
  для каждого чарта; синтаксис всех Bash-скриптов и Python проверен.

Все четыре критерия DoD задачи № 2 подтверждены. Локальные данные и доступ
через port-forward не подтверждают HA или готовность публичного развёртывания.

## Источники конфигурации

- [Strimzi: Helm и создание Kafka](https://strimzi.io/docs/operators/latest/deploying.html)
- [Strimzi: пример single-node KRaft](https://github.com/strimzi/strimzi-kafka-operator/blob/main/examples/kafka/kafka-single-node.yaml)
- [kube-prometheus-stack](https://github.com/prometheus-community/helm-charts/tree/main/charts/kube-prometheus-stack)
- [OpenTelemetry Collector Helm chart](https://opentelemetry.io/docs/platforms/kubernetes/helm/collector/)
- [Kafka exporter](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/exporter/kafkaexporter)
