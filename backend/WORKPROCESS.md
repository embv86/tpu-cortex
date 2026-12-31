# Журнал Backend

## COR-42 · Order и Payment

Основа — `origin/main` на `6957f07` и локальный родительский POM, сверенный со [стеком](../docs/md/Stack.md). Публичные поля и статусы взяты из [контракта](../docs/md/Contracts.md#1-прикладной-запрос).

| Карточка | Реализация и проверка | Осталось |
| --- | --- | --- |
| COR-43 | Оба исполняемых JAR собраны на Temurin 21.0.13.1 и Maven 3.9.16. `mvn -f backend/pom.xml verify` прошёл, 8 HTTP-тестов | — |
| COR-44 | Payment вернул 200 и `approved`. Order вернул 200, `paid` и `local-smoke-order`. При обращении через Order счётчик POST реального Payment вырос с 1 до 2. Тесты с HTTP-заглушкой подтвердили один вызов и передачу `traceparent` при успехе, 503, перенаправлении, неверном ID ответа и таймаутах до заголовков и при чтении тела. Отключение запущенного Payment дало 502 | Сверка UID с `metadata.uid` трёх подов в рамках COR-46 |
| COR-45 | На обоих запущенных JAR readiness и liveness вернули 200 / `UP`, `/actuator/prometheus` вернул `jvm_memory_used_bytes` | — |
| COR-46 | Профиль `demo-images` собрал два `jib-image.tar` для Linux/amd64. K3s принял четыре объекта через `kubectl apply --dry-run=server`, включая Downward API для `ORDER_POD_UID` | После готовности стенда по COR-134 импортировать образы, проверить rollout 3+1, UID трёх реплик и endpoints Actuator в кластере |

На предыдущей проверке узел `cortex-local` ответил `Ready` на k3s `v1.37.4+k3s1`. Подтверждения готовности стенда в COR-134 пока нет. COR-46 и COR-42 открыты до кластерной приёмки. COR-47 ожидает подтверждения доступности Collector.

Order использует Apache HttpClient 5 без повторов и перенаправлений. `PAYMENT_TIMEOUT` по умолчанию равен `3000ms` и применяется к ожиданию соединения из пула, подключению и чтению. Пропущенные обязательные поля дают 400. Kubernetes передаёт UID в `ORDER_POD_UID` через `metadata.uid`. Для локального запуска значение задаётся явно.

## Локальная сборка и запуск

Нужны JDK 21 (например, [Temurin 21](https://adoptium.net/temurin/releases/?version=21)) и [Maven 3.9.x](https://maven.apache.org/download.cgi). Указать JDK в `JAVA_HOME` и добавить `bin` JDK и Maven в `PATH`. В PowerShell из корня Backend-worktree:

```powershell
java -version
javac -version
mvn -version
mvn -f backend/pom.xml verify
```

В первом терминале запустить Payment на порту 8082.

```powershell
java -jar backend/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1
```

Во втором запустить Order на порту 8081.

```powershell
$env:ORDER_POD_UID = 'local-smoke-order'
$env:PAYMENT_BASE_URL = 'http://127.0.0.1:8082'
java -jar backend/order-service/target/order-service-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1
```

В третьем отправить тестовый заказ.

```powershell
$body = @{ order_id = 'test-000042'; amount_minor = 12500; currency = 'RUB' } | ConvertTo-Json
Invoke-RestMethod http://127.0.0.1:8081/api/v1/orders -Method Post -ContentType 'application/json' -Body $body
foreach ($port in 8081, 8082) {
    curl.exe -fsS "http://127.0.0.1:$port/actuator/health/readiness"
    curl.exe -fsS "http://127.0.0.1:$port/actuator/health/liveness"
    curl.exe -fsS "http://127.0.0.1:$port/actuator/prometheus" | Select-String '^jvm_memory_used_bytes\{'
}
```

В метриках Payment `http_server_requests_seconds_count` с `method="POST"` и `uri="/api/v1/payments"` должен увеличиться на один при одном успешном заказе.

## COR-46 · передача DevOps

- Коммит Order и Payment — `e968256` в `backend-development`. Из корня worktree выполнить `mvn -f backend/pom.xml -Pdemo-images verify` с JDK 21 и Maven 3.9.x.
- Архивы Linux/amd64 — `backend/order-service/target/jib-image.tar` и `backend/payment-service/target/jib-image.tar`. Теги — `cortex/order-service:0.1.0-SNAPSHOT` и `cortex/payment-service:0.1.0-SNAPSHOT`.
- Манифест — [backend/k8s/demo-services.yaml](k8s/demo-services.yaml). После подтверждения стенда по COR-134 DevOps импортирует образы в containerd узлов, где могут быть запланированы реплики, либо согласует registry и ссылки на образы. Манифест разворачивает приложения в `cortex-apps`.

### Что подтвердить после развёртывания

1. Rollout обоих Deployment завершён. В namespace `cortex-apps` готовы три пода Order и один Payment.
2. Для каждого конкретного пода Order выполнить POST по приложенному примеру через отдельный port-forward на порт 8081. Получить HTTP 200 и `status=paid`. Сверить `order_pod_uid` в ответе с `metadata.uid` этого пода и подтвердить три разных UID.
3. На четырёх подах проверить `/actuator/health/readiness` и `/actuator/health/liveness` (200, `UP`), `/actuator/prometheus` (200, `jvm_memory_used_bytes`). Сохранить счётчик POST Payment до и после последовательных тестовых заказов и сверить прирост с их числом.

```bash
kubectl --context <контекст> -n cortex-apps rollout status deployment/payment-service --timeout=120s
kubectl --context <контекст> -n cortex-apps rollout status deployment/order-service --timeout=120s
kubectl --context <контекст> -n cortex-apps get pods -l app=order-service \
  -o custom-columns=NAME:.metadata.name,UID:.metadata.uid,READY:.status.containerStatuses[0].ready
kubectl --context <контекст> -n cortex-apps port-forward pod/<order-pod> 8081:8081
```

### Доступ и параметры от DevOps

- Результат COR-134 для целевого стенда, его контекст, подтверждение namespace `cortex-apps` и архитектуры узлов (текущие архивы для amd64).
- Для самостоятельной приёмки — доступ Backend на чтение Deployment, Pod и EndpointSlice в `cortex-apps` и на `pods/portforward`. Если доступ остаётся у DevOps, нужен протокол с результатами трёх проверок выше.
- Способ доставки образов: импорт TAR оператором k3s либо адрес registry, имена образов и порядок настройки pull-доступа. Если теги уже использовались, согласовать новые теги или перезапуск Deployment после импорта.
- Для отдельной COR-47 — подтверждение рабочего Collector, адрес и протокол OTLP, способ проверки трейса.

## COR-29 · локальный Gateway

- COR-30. Модуль `backend/gateway` использует Java 21, Boot 4.2.1, Cloud 2026.0.1 и Gateway Server WebFlux 5.1.1. Порт по умолчанию 8080.
- COR-31. Интерфейс `OrderReplicaDiscovery` отдаёт локальный неизменяемый снимок. Сейчас он заполняется статическими адресами из конфигурации. Изменение списка UID или адресов публикуется атомарно и увеличивает поколение. При изменении поколения между выбором и отправкой Gateway выбирает RR из свежего списка.
- COR-32. RR обходит весь список, Least Request выбирает менее занятого из двух разных случайных кандидатов. Активный вызов учитывается до завершения ответа или отмены. Для обоих режимов используется один и тот же клиент Netty, таймаут подключения 1000 мс и ожидания ответа 4500 мс. Gateway отправляет запрос напрямую на выбранный адрес без повторов и перенаправлений. Пустой набор даёт 503 с `reason=no_ready_endpoint`.
- COR-33. Gateway возвращает `X-Cortex-Selected-Pod`, сохраняет `traceparent` и публикует `/actuator/health/{readiness,liveness}` и `/actuator/prometheus`.

**Проверено локально.** На JDK 21.0.13.1 и Maven 3.9.16 прошёл `mvn -f backend/pom.xml verify`: 16 тестов, из них 8 для Gateway. В тестах проверены RR при смене набора и адреса, переключение поколения, 404 для неизвестного маршрута, 503 без адресов, один вызов при 502, сетевом разрыве и таймауте, а также Least Request при незавершённой передаче ответа. На реальных JAR Gateway, трёх Order и одном Payment выполнены шесть заказов в RR и шесть в Least Request. Все вернули 200 / `paid`, заголовок совпал с UID в теле. RR прошёл последовательность A → B → C дважды. Счётчик POST Payment вырос с 0 до 12.

**До кластерной приёмки.** Подключить к интерфейсу начальный list/watch EndpointSlice для `cortex-apps/order-service` с выделенным ServiceAccount. Проверить HTTP-порт, `targetRef.kind=Pod` и UID, `ready=true`, исключение завершающихся реплик и дедупликацию по UID. Для этого списка проверить повторный list после разрыва watch, истечение 30 с без подтверждения, изменение состава, 503 и прямое обращение к трём IP подов. Сверить выбранные UID с `metadata.uid`. После этого зафиксировать RPS, p95, p99 и ошибки под k6. COR-29 и COR-31 остаются открытыми. COR-47 ждёт подтверждения Collector по COR-134.

### Повторение локального маршрута

Собрать `mvn -f backend/pom.xml verify` и запустить Payment как выше. В трёх терминалах запустить Order с парами порт / `ORDER_POD_UID` 8081 / `local-order-a`, 8181 / `local-order-b` и 8281 / `local-order-c`. Для каждого подставить порт и UID в команды.

```powershell
$env:ORDER_POD_UID = 'local-order-a'
$env:PAYMENT_BASE_URL = 'http://127.0.0.1:8082'
java -jar backend/order-service/target/order-service-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=8081
```

В отдельном терминале запустить Gateway. Для второго режима перезапустить с `GATEWAY_MODE=least_request`.

```powershell
$env:GATEWAY_MODE = 'rr'
java -jar backend/gateway/target/gateway-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1 `
    '--cortex.gateway.replicas[0].uid=local-order-a' '--cortex.gateway.replicas[0].origin=http://127.0.0.1:8081' `
    '--cortex.gateway.replicas[1].uid=local-order-b' '--cortex.gateway.replicas[1].origin=http://127.0.0.1:8181' `
    '--cortex.gateway.replicas[2].uid=local-order-c' '--cortex.gateway.replicas[2].origin=http://127.0.0.1:8281'
```

```powershell
$body = @{ order_id = 'test-gateway-001'; amount_minor = 12500; currency = 'RUB' } | ConvertTo-Json
$result = Invoke-WebRequest http://127.0.0.1:8080/api/v1/orders -Method Post -ContentType 'application/json' -Body $body
$result.Headers['X-Cortex-Selected-Pod']
$result.Content
```

## COR-60 · RequestCompleted и окна Gateway

Gateway формирует одно событие на попытку к выбранному Order. Начало отсчитывается перед отправкой, TTFB — до первого входящего байта перед HTTP-декодером, полная длительность — до конца тела либо ошибки или отмены. Статус берётся из заголовков Order. Сгенерированные Gateway 502/504 не подставляются в поле `status`. Для входящего валидного `traceparent` сохраняется его trace ID. Без него Gateway создаёт контекст и передаёт его Order. `CORTEX_RUN_ID` задаётся перед отдельным прогоном. Отказ до выбора Order учитывается в `cortex_gateway_orders_rejected_total{reason="no_ready_endpoint"}`.

Окна по UID считаются раз в секунду в фоне. RPS хранится в локальной сводке, `insufficient_data` определяется по порогу 10 завершений за 30 с для каждого кандидата и влияет на готовность окна к скорингу. Порог и RPS сверяются с ML. HTTP-схема скоринга осталась прежней, использование снимка в режиме ML относится к COR-94.

Для запуска с Kafka задать `TELEMETRY_KAFKA_ENABLED=true`, `KAFKA_BOOTSTRAP_SERVERS` и уникальный `CORTEX_RUN_ID`. Отправитель пишет UTF-8 JSON через KafkaTemplate в `cortex.telemetry.metrics` с ключом `namespace/service/pod_uid`. Лимит `TELEMETRY_QUEUE_CAPACITY` по умолчанию 1024 ожидающих события и один вызов отправки в работе. При заполнении теряется новое событие. Локальные окна обновляются до постановки в очередь. Для сверки использовать `cortex_gateway_telemetry_completed_total`, `cortex_gateway_telemetry_queue_depth` и `cortex_gateway_telemetry_lost_total` с причинами `queue_full` и `send_failed`.

Эталон [cor80.json](gateway/src/test/resources/cor80.json) скопирован без изменений из `ml/fixtures/cor80.json` основного дерева `ml-development` при HEAD `5561d57`. На момент передачи файл не отслеживался Git в основном дереве. SHA-256 — `43c5c42c0c458cc8b9a339f5f0f9ee3f4f303cf4ea70fb54d29c9073d50d888b`. Перед копированием `python -B -m unittest discover -s ml -p test_pod_features.py -v` прошёл шесть тестов. Java прогоняет 22 события и сверяет оба такта по UID с допуском `1e-9`.

| Подзадача | Подтверждено локально | Осталось |
| --- | --- | --- |
| COR-61 | TTFB до полного разбора заголовков, длительность до завершения тела, один вызов → одно событие. Проверены HTTP 5xx, отказ подключения, таймаут, обрыв после заголовков и клиентская отмена. Оба такта совпали с ML по UID. Отдельно проверены левая и правая границы, дубликат, пустое окно, порог достаточности и контрольный набор 1–20 мс с p95 19 мс, средним 10,5 мс и долей ошибок 0,05 | — |
| COR-62 | Один фоновый отправитель, ограниченная очередь и независимые локальные окна. Тест с задержанным и аварийным завершением отправки подтвердил, что Gateway продолжает отвечать 200 | Измерения на стенде |
| COR-63 | Тест KafkaTemplate подтвердил имя топика, ключ, точный набор полей v1, RFC 3339 и явные null. В приложении проверена отправка в недоступный локальный адрес | Чтение с реальной Kafka в составе приёмки COR-60 |
| COR-64 | На реальных JAR при недоступном адресе Kafka и лимите очереди 1 все 12 заказов вернули 200 / paid, Payment получил 12 POST, Gateway зарегистрировал 12 событий. Счётчики показали 10 `queue_full` и 2 `send_failed`, глубина вернулась к 0, локальные окна признаны достаточными | Остановка и восстановление реального брокера, чтение после восстановления и сравнение накладных расходов |

`mvn -f backend/pom.xml verify` прошёл на Temurin 21.0.13.1 и Maven 3.9.16. Выполнены 28 тестов, из них 20 для Gateway. COR-60 и COR-64 открыты до стенда.

### После готовности стенда

1. Согласовать с DevOps тестовый контекст и адрес Kafka 4.3.2 из COR-134. Запустить Gateway с уникальным `CORTEX_RUN_ID` и работающими Order/Payment в k3s. Отправить известное число заказов, включив HTTP 5xx и таймаут до заголовков. Сохранить HTTP-результаты и `X-Cortex-Selected-Pod` из ответов с выбранной репликой.
2. Прочитать ключи и значения из `cortex.telemetry.metrics`, например `kafka-console-consumer.sh --bootstrap-server <bootstrap> --topic cortex.telemetry.metrics --from-beginning --property print.key=true`. Выделить текущий `run_id`, сопоставить `pod_uid` с заголовком и `metadata.uid`, сверить ключи и число уникальных `event_id` с числом попыток и счётчиками Gateway.
3. На выделенном тестовом стенде вместе с DevOps остановить брокер и продолжить отправлять заказы до насыщения очереди. Проверить клиентские результаты, глубину очереди и счётчики потерь. После восстановления брокера подтвердить чтение новых событий и сверить пропуски. Сохранить трассу счётчиков до сбоя, во время сбоя и после него.
4. Для одинаковой нагрузки измерить полное время заказа и отдельно накладные расходы фильтра Gateway при доступной и остановленной Kafka. Сохранить RPS, p95/p99 и ошибки, версии и параметры, контрольный прогон без изменений COR-60 и результаты профилирования фильтра с COR-60.
5. Передать ML для COR-79 исходную UTF-8 выгрузку с ключами, `run_id`, набор UID кандидатов и счётчики потерь. После проверки брокера и сверки с ML закрыть COR-60.

### Сверка стенда и артефактов · 31.12.2026

**Целевой стенд.** [Отчёт COR-134](https://github.com/embv86/tpu-cortex/blob/0589bc464b9f69961c8b6e7783a5ea434bd57c01/infra/COR-134-Verification.md) подтверждает рабочий профиль Ubuntu-24.04, контекст `cortex-local`, k3s `v1.37.2+k3s1`, приложение в `cortex-apps` и Kafka 4.3.2. Bootstrap внутри кластера — `cortex-kafka-kafka-bootstrap.cortex-system.svc.cluster.local:9092`. Выделенный профиль `Cortex-Demo1` с k3s `v1.37.4+k3s1` после приёмки остановлен. В карточке COR-134 отмечены все три критерия. Сверена актуальная [процедура COR-60 → COR-79](https://github.com/embv86/tpu-cortex/blob/a361500a6f80020dbd951dda7d77e83005dff222/docs/md/COR-60-COR-79-Verification.md).

**Фактический доступ Backend.** Из рабочей среды виден один дистрибутив WSL `Ubuntu` с одноимённым контекстом `cortex-local`, k3s `v1.37.4+k3s1` и активным `cortex-apps`. API `/readyz` вернул `ok`. В `cortex-apps` найден только ingress-smoke, а в `cortex-system` — Qdrant без готового пода. Bootstrap Service вернул `NotFound`, тип `Kafka` отсутствует в API. Эти признаки расходятся с обеими установками из отчёта COR-134. Для кластерной проверки нужен доступ к подтверждённой установке или выполнение протокола на стороне DevOps.

**Образы COR-38.** [Успешный GitHub Actions 52696722233](https://github.com/embv86/tpu-cortex/actions/runs/52696722233) выполнил тесты, smoke в kind и публикацию в GHCR для `a361500a6f80020dbd951dda7d77e83005dff222`. Манифесты и OCI-метки ревизии проверены анонимным чтением из GHCR. Все три образа предназначены для `linux/amd64`, тег каждого — полный SHA этого коммита.

| Образ | Digest GHCR |
| --- | --- |
| `ghcr.io/embv86/tpu-cortex/order-service` | `sha256:001ede0f722c9f1518fe1ea8046731f6458d76a813c42e49dc47a120b7aa6d4f` |
| `ghcr.io/embv86/tpu-cortex/payment-service` | `sha256:d25ec93b9ab9fe3e3ac9bc13bdad286de2c1e6ffc94259f013fa4b45e4128885` |
| `ghcr.io/embv86/tpu-cortex/gateway` | `sha256:ede27afbaa7e5c34fc4916ff9887fd2d60ff9b2a20c0931b874d3cbf5c4f42a1` |

Дерево Order, Payment и манифеста совпадает между `a361500` и Backend `93d83d1`. Образ Gateway из этого CI собран до COR-60. Workflow публикует проверенные образы в GHCR при push в `main`. Для кластерной приёмки подготовлен отдельный локальный TAR Gateway с COR-60. Maven выполнил 20 тестов Gateway, Jib собрал `linux/amd64` от UID 10001. Проверены тег `cortex/gateway:93d83d1c498b675dcd43b28d13c48acf8ac7ea16`, OCI-метка ревизии и наличие `RequestCompleted.class` в архиве.

- Архив — `backend/gateway/target/jib-image.tar`. SHA-256 файла — `65691183de8abdcfe51317e3b3893246ca32c21bac29dcb1a25210ab2b412d51`. Digest образа Jib — `sha256:1cfdd1dcd17ce71671fcc3bd17a96cf4464bf27355d722e05d56fef43e451867`.
- Команда воспроизведения из worktree на исходном коммите приложения `93d83d1`:

```powershell
$sha = '93d83d1c498b675dcd43b28d13c48acf8ac7ea16'
$base = 'eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b'
mvn -B -ntp -f backend/pom.xml -pl gateway verify com.google.cloud.tools:jib-maven-plugin:3.5.4:buildTar `
  "-Djib.from.image=$base" "-Djib.to.image=cortex/gateway:$sha" `
  '-Djib.container.mainClass=ru.tpu.cortex.gateway.GatewayApplication' `
  '-Djib.container.user=10001:10001' "-Djib.container.labels=org.opencontainers.image.revision=$sha"
```

#### Для передачи DevOps

- Дать доступ к подтверждённому кластеру с Kafka, указав целевой kubeconfig или способ подключения. Для приёмки нужны чтение Deployment, Pod, Service и EndpointSlice в `cortex-apps`, port-forward к приложениям и возможность читать топик Kafka с ключами и метаданными партиций. Если доступ остаётся у DevOps, согласовать совместную сессию и вывод этих проверок.
- Согласовать развёртывание Order и Payment из GHCR по проверенным digest и доставку Gateway с COR-60. Возможны импорт подготовленного TAR в containerd на нужных узлах или образ GHCR, собранный CI после попадания COR-60 в `main`. Для предварительного прогона телеметрии задать статические IP готовых Order и записать снимки Ready UID. Кластерный list/watch EndpointSlice относится к COR-29.
- Согласовать выделенный стенд, окно и исполнителя для контролируемых 5xx, таймаута и отказа Kafka. Сохранить результаты штатного прогона и восстановления с одинаковым профилем нагрузки. Для COR-46 и COR-42 подтвердить отдельно 3+1 Ready, UID каждого Order, пробы и экспорт метрик.
- Снять start/end offsets по каждой партиции до и после контрольного прогона и опустошения очереди. Ограничить чтение этими диапазонами, сверить `run_id`, ключи, UID, `event_id`, ответы и счётчики. Передать ML `events.jsonl` и отдельно топик, диапазоны partition/offset, UTC-границы прогона и полноты, историю Ready UID и счётчики завершений и потерь.

**Статус.** COR-46, COR-42, COR-60 и COR-64 ожидают проверок на подтверждённом стенде. Кластерный `events.jsonl` пока отсутствует, передача и сверка ML ожидают чтения из Kafka.

### Автономная кластерная приёмка · 31.12.2026

Для проверки использован доступный локальный k3s `v1.37.4+k3s1`, контекст `cortex-local`. На нём развернуты Order и Payment в целевом namespace `cortex-apps`. Отдельный namespace `cortex-cor60-check` использован для телеметрии и контролируемых отказов. В нём развернуты копии приложений, Gateway из `93d83d1` и отдельная Apache Kafka 4.3.2 в режиме KRaft с PVC 1 GiB. Kafka остановлена и восстановлена масштабированием только её Deployment. Общий брокер и инфраструктурные workloads не участвовали. Gateway использовал статические IP и UID, а кластерное обнаружение EndpointSlice остаётся в COR-29.

- **COR-46 / COR-42.** В `cortex-apps` подтверждены 3/3 Ready Order и 1/1 Ready Payment. Три Order вернули 200 / `paid`, а `order_pod_uid` совпал с `metadata.uid` каждого пода. Для всех четырёх подов readiness, liveness и `jvm_memory_used_bytes` подтверждены через Actuator. Отдельный тест ошибок зависимости подтвердил по одному вызову Payment для каждого контрольного заказа.
- **COR-60.** Из `cortex.telemetry.metrics` прочитаны 48 событий штатного прогона, 2 контрольных события 502/504 и 12 событий после переподключения Gateway. Уникальные `event_id`, ключи, trace ID, выбранные UID и счётчики сошлись. Событие для ответа Order 502 содержит `status=502` и `error=null`. При таймауте до заголовков Gateway вернул 504, а событие содержит `status=null`, `ttfb_ms=null` и `error=timeout`.
- **COR-64.** Во время остановки Kafka все 48 заказов вернули 200. При лимите очереди 2 зафиксированы `queue_full=40` и `send_failed=8`, глубина вернулась к 0. В первом пакете после запуска брокера все 12 событий потеряны до переподключения клиента (`8 + 4`). После переподключения тот же Gateway без рестарта доставил 12 из 12 событий, потерь не было. Offsets сохранились после перезапуска брокера.
- **Сверка COR-79.** В контрольной выгрузке 62 события двух run_id. Локальный ML-конвейер принял 62 строки без ошибок, дублей и конфликтов. Java и ML совпали по UID и окнам на 15 тактах штатного и контрольного прогонов с допуском `1e-9`. ML-проход сформировал 6 тестовых строк. Это контроль формата и расчёта, выгрузка содержит явно помеченные разрывы покрытия для использования как контрольный материал.

Для измерения включался параметр `--cortex.telemetry.measure-filter-work=true`. Таймер `cortex.gateway.telemetry.filter.work` измеряет синхронные участки подготовки, наблюдения HTTP, формирования события, записи в окно и добавления в очередь. Сквозное время измерялось отдельно на клиенте. Таймер фильтра учитывал только синхронные участки Gateway. При выключенной настройке таймер не активен. В полном Maven verify прошли все 28 тестов.

| Прогон, 48 запросов при целевых 8 RPS | Ответы 200 | Среднее времени работы фильтра, мс | Клиентский p95, мс | Клиентский p99, мс | Фактический RPS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Контрольный Gateway без COR-60, Kafka доступна | 48 | — | 12,880 | 15,791 | 8,146 |
| Контрольный Gateway без COR-60, Kafka остановлена | 48 | — | 14,061 | 15,026 | 8,146 |
| COR-60 с таймером, Kafka доступна | 48 | 0,152721 | 18,287 | 22,916 | 8,143 |
| COR-60 с таймером, Kafka остановлена | 48 | 0,106578 | 16,250 | 18,567 | 8,147 |

Клиентская нагрузка подавалась с постоянной целевой частотой по HTTP через port-forward. Каждый замер фильтра охватывает 48 попыток. При повторном отключении Kafka тест с таймером учёл 44 пропуска очереди и 4 ошибки отправки из 48. Эти цифры описывают локальный короткий прогон.

Пакет для ML — `.local/cor60-stand/COR-60-to-COR-79.zip` в общем рабочем каталоге. Внутри `events.jsonl` (UTF-8), `metadata.json` с run_id, ключами, partition/offset, UTC-границами и полнотой, снимками готовых UID и счётчиками, а также отчёты ML, готовности приложений и измерений. Интервалы чтения сохранены как `[start_inclusive, end_exclusive)` по каждой партиции.

## COR-47 · OpenTelemetry Order → Payment

**Доступ.** В доступном локальном k3s `v1.37.4+k3s1`, контекст `cortex-local`, исходный Collector из `cortex-system` отсутствовал. Для проверки развернул отдельный `cortex-otel` в `cortex-cor60-check`, Collector contrib `0.166.0`, digest `sha256:3e18fe04181de50bdd72e23ad4a4d6214b54351e63d496f1c58127cc4541ad7f`. Health и `POST /v1/traces` по OTLP HTTP ответили 200. Трейсы шли в `cortex.telemetry.spans` отдельной Kafka 4.3.2, логи — в `debug`-экспортёр Collector. Агент запускался в отдельных Deployment `order-cor47` и `payment-cor47`.

| Карточка | Проверка и результат |
| --- | --- |
| COR-48 | В оба тестовых образа Jib включён [OpenTelemetry Java Agent 2.34.0](https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/tag/v2.34.0). SHA-256 JAR проверен при скачивании и внутри обоих образов — `da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d`. Оба приложения с агентом Ready |
| COR-49 | Подтверждён OTLP HTTP/protobuf на порту 4318. В Kafka прочитан OTLP JSON с отдельными `service.name=order-service` и `service.name=payment-service`. Позиции записей — partition 0 / offset 0 и partition 1 / offset 1 |
| COR-50 | Реальный POST в Order вернул 200 / `paid`. Для `trace_id=c1d03fe99f1445668c79c8427c9aa93c` подтверждены `parentSpanId` по цепочке Order SERVER `f36f3f13c21af43a` → Order CLIENT `85c3814f9837718d` → Payment SERVER `e23ccea516cc67ca`. Order SERVER унаследовал входной span ID. В stdout обоих сервисов `trace_id` и `span_id` совпали с их SERVER-спанами. Маркер тестового заказа в логах и выгруженных трейсах отсутствует |

Для новых тестовых образов JAR агента размещается в `opt/otel/opentelemetry-javaagent.jar` внутри временной папки `image-root`. Из корня worktree проверить Maven и собрать по одному модулю за вызов Jib.

```powershell
mvn -f backend/pom.xml verify
$agentRoot = (Resolve-Path '<подготовленная-папка-image-root>').Path
foreach ($module in 'order-service', 'payment-service') {
    mvn -f backend/pom.xml -pl $module -Pdemo-images com.google.cloud.tools:jib-maven-plugin:3.5.4:buildTar `
      "-Djib.extraDirectories.paths=$agentRoot" "-Djib.to.image=cortex/${module}:cor47-agent-2.34.0"
}
```

При запуске тестовых контейнеров для каждого сервиса задать `JAVA_TOOL_OPTIONS=-javaagent:/opt/otel/opentelemetry-javaagent.jar`, своё `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf` и `OTEL_EXPORTER_OTLP_ENDPOINT=http://<адрес-cortex-otel>:4318`. Для трасс и логов использованы `OTEL_TRACES_EXPORTER=otlp`, `OTEL_LOGS_EXPORTER=otlp` и `OTEL_METRICS_EXPORTER=none`. Уровень DEBUG включён только для пакета приложения. Корреляция stdout — через `LOGGING_PATTERN_LEVEL=%5p trace_id=%X{trace_id:-} span_id=%X{span_id:-}`. Обработчики пишут только фиксированные сообщения об успешной оплате.

`mvn -f backend/pom.xml verify` прошёл 28 тестов. Протокол `acceptance.json`, записи Kafka и структура проверенных спанов находятся в `.local/cor47-stand/COR-47-evidence.zip` в общем рабочем каталоге.
