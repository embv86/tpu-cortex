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
