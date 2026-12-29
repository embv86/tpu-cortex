# Технологический стек CORTEX

[Документация](../README.md) · [Архитектура](Architecture.md) · [План первого семестра](Semester-1.md)

Срез на 28.12.2026. Поддержка версии поставщиком, запись в файле проекта и успешный запуск на стенде — три разных уровня подтверждения. В таблицах указан статус каждого решения.

## Первый семестр

| Компонент | Целевой выбор | Основание и границы проверки |
| --- | --- | --- |
| Backend | JDK 21, Maven 3.9.x, Java для первых сервисов | [Родительский POM](../../backend/pom.xml) задаёт версию Java и BOM. Модулей приложений пока нет. [Требования Spring Boot](https://docs.spring.io/spring-boot/system-requirements.html) |
| Boot и Cloud | Spring Boot 4.2.1, Spring Cloud 2026.0.1 | [Выпуск Cloud](https://spring.io/blog/2026/12/18/spring-cloud-2026-0-1-has-been-released/) основан на Boot 4.2.1. Проверены [BOM Boot](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/4.2.1/spring-boot-dependencies-4.2.1.pom) и [BOM Cloud](https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-dependencies/2026.0.1/spring-cloud-dependencies-2026.0.1.pom) |
| Gateway | Server WebFlux 5.1.1, Reactor Netty, Actuator, Micrometer | Использовать `spring-cloud-starter-gateway-server-webflux` и `spring-cloud-starter-circuitbreaker-reactor-resilience4j` под управлением Cloud BOM. В Gateway 5.1.1 есть [исправление безопасности](https://spring.io/security/cve-2026-59487/). Проверить запуск контекста и порядок фильтров |
| Kafka-клиент | Spring Kafka 4.2.1, kafka-clients 4.4.0 из Boot BOM | [KafkaTemplate](https://docs.spring.io/spring-kafka/reference/kafka/sending-messages.html) в отдельном отправителе. [Reactor Kafka снят с развития](https://spring.io/blog/2025/05/20/reactor-kafka-discontinued/). Проверить реальную запись и чтение с брокером 4.3.2 и остановку брокера. [Совместимость клиентов](https://kafka.apache.org/44/getting-started/compatibility/) |
| Тесты Java | JUnit Jupiter 6.1.3 и Testcontainers 2.0.5 | Версии из Boot BOM. Запланировать интеграционные тесты на том же брокере, что и на стенде |
| ML-маршрутизатор | CPython 3.13, scikit-learn 1.9.1, логистическая регрессия, HTTP/JSON | [Файл прямой зависимости](../../ml/requirements-routing.txt) и [опубликованные сборки](https://pypi.org/project/scikit-learn/1.9.1/). Библиотеку HTTP и транзитивные зависимости зафиксировать при реализации сервиса. Для каждой модели сохранять версии среды обучения и инференса |
| Нагрузка | [k6 2.4.0](https://github.com/grafana/k6/releases/tag/v2.4.0) | Начать с локального JSON и фазовых метрик. Встроенный [StatsD удалён](https://grafana.com/docs/k6/latest/results-output/real-time/statsd/). [Remote Write](https://grafana.com/docs/k6/latest/results-output/real-time/prometheus-remote-write/) требует отдельной проверки приёмника |

Не добавлять WebMVC в модуль Gateway. Для Order и Payment допустимы отдельные обычные HTTP-приложения. При создании модулей наследовать `ru.tpu.cortex:cortex-parent:0.1.0-SNAPSHOT`. В CI сохранять вывод `mvn -version`, `mvn -f backend/pom.xml help:effective-pom` и дерево зависимостей приложений. Успешная проверка родительского POM сама по себе не означает работоспособность шлюза.

## Инфраструктура и переход между версиями

| Компонент | Зафиксировано на прежнем стенде | Следующий профиль |
| --- | --- | --- |
| k3s | `v1.37.2+k3s1` | [`v1.37.4+k3s1`](https://docs.k3s.io/release-notes/v1.37.X) в [bootstrap](../../infra/k3s/bootstrap.sh) для новой установки. Переопределяется `K3S_VERSION`. Существующая установка сохраняется |
| Smoke HTTP | В прежнем манифесте `nginx:1.28.0-alpine` | [1.30.9-alpine](https://hub.docker.com/v2/repositories/library/nginx/tags/1.30.9-alpine) с digest в [манифесте](../../infra/k3s/manifests/smoke.yaml). [Бюллетени NGINX](https://nginx.org/en/security_advisories.html) |
| Helm CLI | В инструкциях Helm 3, точный прежний патч не записан | [4.3.3](https://docs.helm.sh/blog/security-release-v4.3.3-v3.22.2/) для нового профиля. Временный вариант 3.22.2. Обе ветки [4.3](https://docs.helm.sh/docs/topics/version_skew/) и [3.22](https://docs.helm.sh/docs/v3/topics/version_skew/) поддерживают Kubernetes 1.37. [Поддержка Helm 3 до 10.02.2027](https://docs.helm.sh/blog/helm-v3-end-of-life/) |
| Strimzi и Kafka | 1.3.1, Kafka 4.3.2, KRaft, PVC 5 ГиБ | Сохранены по [матрице Strimzi](https://strimzi.io/downloads/). В [топиках](../../infra/helm/manifests/topics.yaml) уменьшены сегменты для ротации при нагрузке. Проверить активную конфигурацию после применения |
| Prometheus, Grafana | kube-prometheus-stack 94.4.0 | Сохранён [набор версий](../../infra/helm/versions.env). Сбор каждые 30 с подходит для мониторинга. Быстрые признаки рассчитывает Gateway |
| OTel Collector | Чарт 0.184.1, contrib 0.166.0 | Сохранены версии и OTLP gRPC/HTTP. Для Java Agent выбрать и проверить конкретную сборку вместе с приложениями. Проверка свежести метрики обновлена |

Чарты, которые уже проходили приёмку, сохраняются до повторной проверки с новым CLI. Изменение оператора, CRD, Kafka и мониторинга за один шаг затруднило бы поиск причины сбоя. Локальная сеть, прокси и kubeconfig остаются вне репозитория.

### Как проверить новый профиль

1. Сначала сохранить версии и результаты старого стенда. На рабочем кластере не запускать bootstrap ради проверки версии. Для новой установки следовать [инструкции k3s](../../infra/k3s/README.md).
2. На выделенном стенде проверить имя контекста `cortex-local` и узла, записать `k3s --version` и `helm version --short`. По [инструкции Helm](../../infra/helm/README.md) выполнить render, проверить CRD, версии образов и ServiceMonitor. Не публиковать сгенерированные секреты.
3. Выполнить установку, `verify-kafka.sh`, `verify-monitoring.sh`, общую `verify.sh`, затем повторное развёртывание и повторную проверку. Подтвердить сохранение PVC, HTTP ingress, фактическое чтение Kafka и свежий образец метрики текущего прогона.
4. При сбое сохранить сообщения и версии. Для воспроизведения прежнего развёртывания взять исходные манифесты из `44f9c78` в отдельном клоне с подходящим CLI. Не откатывать CRD или брокер поверх данных без отдельного плана восстановления.

## Второй семестр

- **Масштабирование.** Начальная база — временной ряд RPS из Prometheus, простое продолжение последнего значения и модель с лагами. Контроллер HPA v2 остаётся единственным владельцем числа реплик. Выбор адаптера внешних метрик проверяется на отдельном стенде.
- **Диагностика.** Qdrant, Ollama, `bge-m3` (1024 компоненты) и `qwen3.5:4b`. [Журнал ML](../../ml/WORKPROCESS.md) подтверждает отдельные запросы. Замеры совместной работы с кластером, выбор версии Qdrant и фиксация digest моделей ещё нужны. Для эмбеддингов использовать [`/api/embed`](https://docs.ollama.com/api/embed). Если потребуется отдельный UI трейсов, ориентир — [Jaeger v2](https://www.jaegertracing.io/download/).
- **Агент.** Сначала реализовать интерфейсы ограниченных инструментов. Решение о Spring AI или LangChain4j принять после проверки совместимости с родительским POM и локальным провайдером. Оба фреймворка одновременно в MVP не требуются.
