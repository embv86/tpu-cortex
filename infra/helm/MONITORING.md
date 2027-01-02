# Prometheus и Grafana: подзадача 2.2

После [Kafka / подготовки общего namespace](KAFKA.md), в Ubuntu/WSL:

```bash
bash infra/helm/deploy-monitoring.sh
bash infra/helm/verify-monitoring.sh
```

kube-prometheus-stack 94.4.0: Prometheus Operator, Prometheus, Grafana,
kube-state-metrics, node-exporter и стандартные Kubernetes dashboards.
Prometheus: PVC `local-path` 5 GiB, retention 2 дня / 4 GB; Grafana: PVC 1 GiB.
Alertmanager отключён. Values — `values/monitoring.yaml`.

Встроенные компоненты k3s не опрашиваются через стандартные endpoints etcd,
scheduler, controller-manager, kube-proxy. Для WSL у node-exporter задан
`hostRootFsMount.mountPropagation: None`: корневой mount не shared/slave.
Это позволяет собирать CPU, память и существующие файловые системы без изменения
настроек хоста; новые вложенные mounts могут потребовать перезапуска exporter.

Интерфейсы доступны только через loopback port-forward:

```bash
kubectl -n cortex-system port-forward --address 127.0.0.1 service/cortex-monitoring-grafana 13000:80
# В другом терминале:
kubectl -n cortex-system port-forward --address 127.0.0.1 service/cortex-monitoring-prometheus 19090:9090
```

[Grafana](http://localhost:13000): логин `admin`, пароль сгенерирован в Secret
`cortex-monitoring-grafana`, ключ `admin-password`. Для получения выполнить локально:

```bash
kubectl -n cortex-system get secret cortex-monitoring-grafana -o jsonpath='{.data.admin-password}' | base64 --decode; echo
```

[Prometheus](http://localhost:19090): запросы `up`, `kube_node_info`, `node_uname_info`.
Datasource Prometheus в Grafana настроен чартом. Пароль не публиковать в отчётах/Git.
Приёмка проверяет все workloads, API Grafana, готовность преднастроенного
Prometheus Data Source и фактическое наличие метрик ноды и CPU/памяти подов
через kube-state-metrics, node-exporter и kubelet/cAdvisor. Порты можно изменить через
`PROM_PORT`/`GRAFANA_PORT`; занятые порты приводят к ошибке проверки.

Источник: [официальный kube-prometheus-stack](https://github.com/prometheus-community/helm-charts/tree/main/charts/kube-prometheus-stack).

Фактически проверено 2026-12-02: все workloads готовы, три PVC инфраструктуры
Bound (Kafka, Prometheus, Grafana), `verify-monitoring.sh` завершился PASS.
Страница входа Grafana открыта в браузере Windows; Data Source проверен через
Grafana API с существующим паролем из Secret без его вывода в отчёт.

## COR-74 · Gateway и Kafka

[Методика экспериментов](../../docs/md/Experiments.md) · [Версионируемый JSON](dashboards/cortex-gateway.json)

### Подключение Gateway и импорт

1. Разверните Gateway, три Order и один Payment из одной проверенной ревизии с COR-29 и COR-60. Задайте `GATEWAY_MODE`, `CORTEX_RUN_ID`, `TELEMETRY_KAFKA_ENABLED=true` и `KAFKA_BOOTSTRAP_SERVERS`. Для k6 используйте тот же `run_id` и фактические Ready UID. При смене режима задавайте значение `cortex_mode` в метках шаблона подов Gateway одновременно с изменением `GATEWAY_MODE`. Допустимы `rr`, `least_request`, `ml`.
2. Для серверных квантилей включите гистограмму Spring Boot. Можно добавить `SPRING_APPLICATION_JSON={"management":{"metrics":{"distribution":{"percentiles-histogram":{"http.server.requests":true}}}}}` в окружение Gateway, сохранив другие ключи существующей настройки.
3. Пометьте Service и добавьте монитор. У локального Prometheus селектор мониторов требует `release=cortex-monitoring`. Монитор ищет Service в `cortex-apps`, использует порт `http` и путь `/actuator/prometheus`. Режим переносится из метки пода. При другом релизе или namespace сверьте конфигурацию Prometheus и селекторы панелей.

```bash
kubectl -n cortex-apps label service cortex-gateway app=cortex-gateway --overwrite
kubectl apply -f infra/helm/manifests/gateway-servicemonitor.yaml
```

4. В Prometheus Targets проверьте `serviceMonitor/cortex-system/cortex-gateway/0`. После контрольного заказа проверьте `up{service="cortex-gateway",mode="rr"}` и `http_server_requests_seconds_bucket{service="cortex-gateway",method="POST"}`. Фильтр HTTP включает `uri="UNKNOWN"`, который фактически выдаёт текущий Gateway для заказов. При добавлении других POST-маршрутов проверьте метку маршрута, чтобы исключить посторонние запросы.
5. В Grafana откройте **Dashboards → New → Import**, загрузите `dashboards/cortex-gateway.json` и выберите источник **Prometheus** в верхней строке. Выберите режим и абсолютный интервал UTC. Добавьте аннотации с фактическими границами фаз и тегом `run_id`. Фильтр режима охватывает ряды Gateway. Отставание Kafka относится к потребительской группе и всему топику. [Импорт дашборда Grafana](https://grafana.com/docs/grafana/latest/visualizations/dashboards/build-dashboards/import-dashboards/)

При scrape 30 с установите scrape interval источника Prometheus в Grafana равным 30 с. Дашборд дополнительно задаёт minimum step 30 с для запросов Prometheus. Для счётчиков используется `$__rate_interval`, поэтому быстрые фазы сглаживаются. Серверные p50/p95/p99 вычисляются по сумме бакетов, клиентские — по отдельным измерениям k6. Глубина очереди и потери выводятся по каждому Gateway. Нулевая скорость потерь требует наблюдаемого счётчика. Пустая панель отставания означает, что нет ряда `kafka_consumergroup_lag` для топика `cortex.telemetry.metrics`. Единица измерения — записи.

### Графики из выгрузки

Сохраните отдельный файл k6 для каждого запуска командой `k6 run --out json=<samples.jsonl>` с параметрами из [методики](../../docs/md/Experiments.md). Для ML добавьте выгрузку `RequestCompleted` в JSONL и журнал наблюдений состояния, когда он доступен. Минимальный журнал прогона для предварительной проверки приведён ниже. Для реальных отметок используйте `source: "recorded"` и время из журнала инъекций. Интервалы полуоткрытые, фазы идут по порядку. В `k6_coverage` включайте только подтверждённые интервалы полноты выгрузки. При намеренном пропуске оставляйте разрыв.

```json
{
  "run_id": "cor74-example",
  "mode": "rr",
  "source": "test",
  "phases": [
    {"name": "steady", "start": "2027-01-02T10:00:00Z", "end": "2027-01-02T10:00:10Z"},
    {"name": "degradation", "start": "2027-01-02T10:00:10Z", "end": "2027-01-02T10:00:20Z"},
    {"name": "recovery", "start": "2027-01-02T10:00:20Z", "end": "2027-01-02T10:00:30Z"}
  ],
  "k6_coverage": [
    {"start": "2027-01-02T10:00:01Z", "end": "2027-01-02T10:00:29Z"}
  ]
}
```

```bash
python infra/helm/dashboards/replay.py --run run.json --k6 samples.jsonl --out replay.json
# Для прогона ML можно дополнительно передать --events events.jsonl --ml-state ml-state.jsonl.
```

Создайте в Grafana встроенный источник **TestData** и выберите его в импортированном `replay.json`. CSV хранится внутри сгенерированного JSON. Дашборд открывается в UTC-интервале прогона с фактическими или явно тестовыми фазами. В графиках используются исходные временные метки k6 после завершения запроса и `finished_at` событий, сгруппированные по UTC-секундам. Неполные секунды k6 оставлены пустыми. Доли включают `unmatched`, чтобы отсутствие подтверждённого UID было видно. Для KPI по фазам отдельно используйте фактическое время начала запроса. [Сценарий CSV Content для TestData](https://grafana.com/docs/grafana/latest/datasources/testdata/query-editor/)

`--events` учитывает только события заданного `run_id`, удаляет точные дубликаты и показывает наблюдаемые причины RR. Kafka-выгрузка с потерями даёт неполную выборку причин. `--ml-state` принимает наблюдения в JSONL с полями `time`, `snapshot_age_seconds` и `circuit_state` (`CLOSED`, `HALF_OPEN`, `OPEN`). Значение `null` в поле состояния или возраста обозначает пропуск. Это формат импорта журнала, экспортёр из Gateway зависит от COR-94/COR-99. Тестовые журналы помечайте `source: "test"`.

### Проверка COR-74 от 2027-01-02 UTC

- На выделенном `Cortex-Demo1` использованы три образа из одного прогона CI ревизии `df9029a`. В Pod Gateway подтверждён digest `sha256:e5f74c45896ea33d94814adb21a2d266c8319283793e3156cdfd9a5ca82a3058`. [GitHub Actions](https://github.com/embv86/tpu-cortex/actions/runs/52979759962)
- Grafana 13.3.2 импортировала `cortex-gateway-cor74` и оба дашборда из выгрузок. Через API Grafana проверены временные поля и данные фаз, RPS, статусов, трёх квантилей, долей, причин RR, возраста и состояний. Прямые запросы Prometheus подтвердили `up=1`, HTTP-гистограмму, счётчики и глубину очереди. В рядах Gateway отсутствуют метки `trace_id` и `event_id`.
- Контрольный RR по сценарию COR-69 после прогрева дал 1 000 ответов 200 за 10 с при 99,93 RPS, без пропущенных итераций. Три UID получили 333, 333 и 334 запроса. Итоговые клиентские p95 и p99 из сводки k6 составили 30,63 и 222,47 мс.
- В отдельном RR-прогоне с 8 RPS в `20:18:07 UTC` у Service Order временно отключили выбор Endpoints, в `20:18:44 UTC` вернули селектор. По выгрузке с отметками завершения ответов штатная фаза дала 280 ответов 200, интервал отключения — 279 ответов 503 и 1 ответ 200, восстановление — 396 ответов 200 и 3 ответа 503. Переходные ответы сохранили в данных. Это проверка исчезновения маршрутов на выделенном стенде. Сценарий замедления одного Ready-пода относится к COR-104.
- Для проверки потерь на выделенном стенде временно указали Gateway недоступный bootstrap `127.0.0.1:1` и лимит очереди 1. При 8 RPS за 35 с все 280 заказов вернули 200, Gateway учёл 244 потери `queue_full` и 36 `send_failed`. Панель получила положительную скорость по обеим причинам. После дренирования глубина очереди была 0. Штатный bootstrap и исходный размер очереди восстановлены.
- Тестовая выгрузка ML подтвердила отображение `circuit_open`, переходов `CLOSED → OPEN → HALF_OPEN → CLOSED` и пропуска возраста снимка. Тест дашборда использовал синтетические наблюдения. В Gateway ревизии `df9029a` фоновый скоринг и экспорт возраста/состояния автомата отсутствуют. На стенде нет ряда `kafka_consumergroup_lag`.
