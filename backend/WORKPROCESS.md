# Журнал Backend

## COR-42 · Order и Payment

Основа — `origin/main` на `6957f07` и локальный родительский POM, сверенный со [стеком](../docs/md/Stack.md). Публичные поля и статусы взяты из [контракта](../docs/md/Contracts.md#1-прикладной-запрос).

| Карточка | Реализация и проверка | Осталось |
| --- | --- | --- |
| COR-43 | Оба исполняемых JAR собраны на Temurin 21.0.13.1 и Maven 3.9.16. `mvn -f backend/pom.xml verify` прошёл, 8 HTTP-тестов | — |
| COR-44 | Payment вернул 200 и `approved`. Order вернул 200, `paid` и `local-smoke-order`. При обращении через Order счётчик POST реального Payment вырос с 1 до 2. Тесты с HTTP-заглушкой подтвердили один вызов и передачу `traceparent` при успехе, 503, перенаправлении, неверном ID ответа и таймаутах до заголовков и при чтении тела. Отключение запущенного Payment дало 502 | Сверка UID с `metadata.uid` трёх подов в рамках COR-46 |
| COR-45 | На обоих запущенных JAR readiness и liveness вернули 200 / `UP`, `/actuator/prometheus` вернул `jvm_memory_used_bytes` | — |
| COR-46 | Профиль `demo-images` собрал два `jib-image.tar` для Linux/amd64. K3s принял четыре объекта через `kubectl apply --dry-run=server`, включая Downward API для `ORDER_POD_UID` | После готовности стенда по COR-134 импортировать образы, проверить rollout 3+1, UID трёх реплик и endpoints Actuator в кластере |

Текущий узел `cortex-local` ответил `Ready` на k3s `v1.37.4+k3s1`. В `cortex-system` при проверке не было готовых компонентов мониторинга. COR-134 открыта, развёртывание приложений остаётся на COR-46. Gateway и сквозная приёмка OTLP относятся к COR-29 и COR-47.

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

## Сборка образов и проверка k3s

```powershell
mvn -f backend/pom.xml -Pdemo-images verify
```

Jib 3.5.4 работает из Maven. Для получения зависимостей нужны Maven Central и Docker Hub. Два архива появятся в `target/` соответствующих модулей. Для проверки в кластере нужны `kubectl` и контекст `cortex-local`, а для локального импорта — доступ оператора к containerd k3s. Из корня того же worktree в Linux/WSL после проверки готовности стенда:

```bash
kubectl --context cortex-local get nodes
sudo k3s ctr images import backend/payment-service/target/jib-image.tar
sudo k3s ctr images import backend/order-service/target/jib-image.tar
kubectl --context cortex-local apply -f backend/k8s/demo-services.yaml
kubectl --context cortex-local -n cortex-apps rollout status deployment/payment-service --timeout=120s
kubectl --context cortex-local -n cortex-apps rollout status deployment/order-service --timeout=120s
kubectl --context cortex-local -n cortex-apps get pods -l app=order-service \
  -o custom-columns=NAME:.metadata.name,UID:.metadata.uid
```

Через отдельный `kubectl -n cortex-apps port-forward pod/<order-pod> 8081:8081` для каждой реплики отправить тот же POST и сверить UID. Через port-forward к Order и Payment повторить проверки Actuator. Если образы под теми же тегами уже использовались на стенде, для повторного развёртывания следует задать новые теги или перезапустить Deployments после импорта.
