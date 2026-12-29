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
