# Журнал Backend

## COR-42 · Order и Payment

Основа — `origin/main` на `6957f07` и локальный родительский POM, сверенный со [стеком](../docs/md/Stack.md). Публичные поля и статусы взяты из [контракта](../docs/md/Contracts.md#1-прикладной-запрос).

| Карточка | Реализация и проверка | Осталось |
| --- | --- | --- |
| COR-43 | Оба исполняемых JAR собраны на Temurin 21.0.13.1 и Maven 3.9.16. `mvn -f backend/pom.xml verify` прошёл, 8 HTTP-тестов | — |
| COR-44 | Payment вернул 200 и `approved`. Order вернул 200, `paid` и `local-smoke-order`. При обращении через Order счётчик POST реального Payment вырос с 1 до 2. Тесты с HTTP-заглушкой подтвердили один вызов и передачу `traceparent` при успехе, 503, перенаправлении, неверном ID ответа и таймаутах до заголовков и при чтении тела. Отключение запущенного Payment дало 502 | — |
| COR-45 | На обоих запущенных JAR readiness и liveness вернули 200 / `UP`, `/actuator/prometheus` вернул `jvm_memory_used_bytes` | — |
| COR-46 | Профиль `demo-images` собрал два `jib-image.tar` для Linux/amd64. В локальном k3s подтверждены три Ready-реплики Order и одна Payment. UID каждого Order совпал с `metadata.uid`. Пробы и метрики JVM работали на всех четырёх подах | — |

COR-42 и COR-46 закрыты по приёмке в отдельном локальном k3s `v1.37.4+k3s1` от 31.12.2026. Order и Payment развернули в `cortex-apps`. Общий стенд DevOps проверялся отдельно в COR-134. [Протокол кластерной приёмки Backend](https://github.com/embv86/tpu-cortex/blob/78a7eb5/backend/WORKPROCESS.md).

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

В исходной ветке Backend при завершении COR-47 прошли 28 тестов, включая тесты COR-60. Протокол `acceptance.json`, записи Kafka и структура проверенных спанов находятся в `.local/cor47-stand/COR-47-evidence.zip` в общем рабочем каталоге.
