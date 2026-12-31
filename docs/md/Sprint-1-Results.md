# Итоги первого спринта CORTEX

Закрыты все восемь задач первого спринта. Ниже зафиксированы результаты приёмки инфраструктуры, демо-сервисов и подготовки ML.

| Задача | Подтверждённый результат | Где смотреть |
| --- | --- | --- |
| COR-9 | Локальный k3s, доступ через отдельный kubeconfig, пространства имён и HTTP-маршрут через Traefik | [Приёмка k3s](../../infra/k3s/README.md) |
| COR-34 | Strimzi/Kafka, Prometheus/Grafana и Collector развёрнуты. Проверены Kafka, метрики и OTLP | [Приёмка Helm](../../infra/helm/README.md) |
| COR-38 | GitHub Actions проверяет модули, собирает образы и выполняет smoke в kind. Из `main` опубликованы образы Order, Payment и Gateway в GHCR | [Инструкция CI](../../infra/ci/README.md) · [Журнал прогонов](../../infra/CHANGELOG.md) |
| COR-42 | В локальном k3s готовы три Order и один Payment. Проверены UID реплик, один вызов Payment на контрольный заказ, статусы и Actuator | [Журнал Backend](../../backend/WORKPROCESS.md) |
| COR-47 | Подтверждён трейс Order SERVER → Order CLIENT → Payment SERVER с общим trace ID. Спаны прочитаны из Kafka, идентификаторы сверены с логами | [Журнал Backend](../../backend/WORKPROCESS.md) |
| COR-51 | Qdrant 1.16.3 с PVC 1 GiB. Проверены Dashboard, запись и поиск по REST и gRPC | [Журнал ML](../../ml/WORKPROCESS.md) |
| COR-55 | `qwen3.5:4b` и `bge-m3` отдельно запущены через Ollama. Проведены замеры задержки и памяти | [Журнал ML](../../ml/WORKPROCESS.md) |
| COR-134 | Подтверждена готовность рабочего стенда. На отдельной установке проверены k3s 1.37.4, Helm 4.3.3, ingress, сохранение PVC и ротация сегментов Kafka | [Протокол COR-134](../../infra/COR-134-Verification.md) |

Backend проверял приложения и сквозную трассировку на отдельном локальном k3s с выделенными Kafka и Collector. Протокол COR-134 описывает установки DevOps. При повторном прогоне сверять контекст, версии и адреса компонентов.

## Старт второго спринта

- **Backend.** Локальный Gateway с RR и Least Request уже в `main`. Для COR-29 остаются EndpointSlice и кластерная проверка. COR-60 принята на отдельном k3s. Код телеметрии и протокол пока в ветке Backend. [Результаты COR-60 и приёмка](https://github.com/embv86/tpu-cortex/blob/78a7eb5/backend/WORKPROCESS.md)
- **DevOps.** Подготовить прогоны k6 по COR-69 и панели Grafana по COR-74. После согласования сценария COR-104 передать фактический журнал деградации с UTC-интервалами и UID.
- **ML.** COR-80 и локальная часть COR-79 находятся в `ml-development`. На первой выгрузке из Kafka приняты 62 события, расчёт окон совпал с Backend на 15 тактах. Для завершения COR-79 нужны прогоны с непрерывным покрытием, история Ready UID и журнал COR-104. Обучение COR-84 начинается после приёмки выборок. [Порядок проверок COR-60 → COR-79](COR-60-COR-79-Verification.md)
