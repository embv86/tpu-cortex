# Изменения Backend

## 2026-12-29

- COR-43. Добавлены Maven-модули Order и Payment на Java 21 и Spring Boot 4.2.1.
- COR-44. Реализован HTTP-маршрут заказа с одним вызовом Payment, передачей `traceparent`, статусами 200/502/504 и UID Order.
- COR-45. Подключены Actuator, проверки готовности и живости, экспорт метрик Prometheus.
- COR-46. Добавлены сборка образов в TAR через Jib и манифесты трёх реплик Order и одной Payment для `cortex-apps`.
