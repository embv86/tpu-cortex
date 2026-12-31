# Изменения Backend

## 2026-12-31

- COR-42 и COR-46. Подтверждены три готовые реплики Order и одна Payment в k3s, UID всех Order и проверки Actuator.
- COR-47. Добавлены фиксированные DEBUG-сообщения для корреляции логов. Подтверждена цепочка Order → Payment с Java Agent и Collector, трейсы прочитаны из Kafka.

## 2026-12-29

- COR-43. Добавлены Maven-модули Order и Payment на Java 21 и Spring Boot 4.2.1.
- COR-44. Реализован HTTP-маршрут заказа с одним вызовом Payment, передачей `traceparent`, статусами 200/502/504 и UID Order.
- COR-45. Подключены Actuator, проверки готовности и живости, экспорт метрик Prometheus.
- COR-46. Добавлены сборка образов в TAR через Jib и манифесты трёх реплик Order и одной Payment для `cortex-apps`.
- COR-46. Подготовлен блок передачи DevOps с артефактами, шагами приёмки и запросами по стенду.
- COR-29. Добавлен Gateway WebFlux с локальным каталогом реплик, RR и Least Request. Проверены сквозной маршрут, совпадение UID, Actuator и обработка отказа без повтора POST.
