# Klag — Kafka Consumer Lag Monitoring Dashboards

Track Kafka consumer lag, consumer group health, and data-loss risk in real time. Powered by [Klag](https://github.com/themoah/klag), an open-source Kafka lag exporter.

This directory ships the following importable dashboards:

| File | Backend | Status |
|---|---|---|
| [`demo-dashboard.json`](./demo-dashboard.json) | Grafana (Prometheus / OTLP data source) | Published on [Grafana.com](https://grafana.com/grafana/dashboards/25379-klag-kafka-lag-monitoring/) as dashboard ID **25379**. |
| [`klag-grafana-com.json`](./klag-grafana-com.json) | Grafana.com export (canonical copy of the published dashboard). | Mirror of `demo-dashboard.json`. |
| [`datadog-dashboard.json`](./datadog-dashboard.json) | Datadog (Micrometer Datadog registry, `METRICS_REPORTER=datadog`) | Datadog dashboard v1 schema; import via the Datadog UI or the Create Dashboard API. |

Consumer lag counts how far a consumer group trails the latest produced offset. When lag
passes topic retention, Kafka deletes messages the consumer never read. You lose data.
These dashboards show lag trends early, so you scale consumers or alert before that
happens. The Datadog dashboard mirrors the seven core Grafana panels (lag by group, lag
velocity, consumer group state, commit staleness, hot partitions, retention / DLP
percent, under-replicated partitions); the Grafana dashboard additionally covers
time-based lag, topic size skew, partition/offset detail, and JVM metrics.

## Features

- **Consumer lag** per group, color-coded by threshold
- **Lag velocity** shows whether lag grows or shrinks (messages/sec)
- **Consumer group state** tracking: Stable, Rebalancing, Dead
- **Partition & offset** detail: per-partition lag, log offsets, topic throughput
- **Hot partition detection** flags skewed partitions via statistical outliers
- **Topic data skew** scores uneven retained size across partitions (opt-in `DATA_SKEW_ENABLED`) — Grafana only
- **Time-based lag** in milliseconds plus estimated time to catch up — Grafana only
- **Data Loss Prevention** shows % of retention consumed and at-risk topics
- **JVM metrics**: heap, GC pause, threads, CPU — Grafana only
- Template variables filter by Kafka cluster (`cluster_name`), consumer group, and topic

## Requirements

- A running Klag instance with `METRICS_REPORTER=prometheus`, `otlp`, or `datadog`
- Grafana 11.3+ with a Prometheus-compatible data source **or** a Datadog account with the Micrometer Datadog registry enabled

## Import

### Grafana

1. Grafana → **Dashboards → New → Import**
2. Enter dashboard ID **[25379](https://grafana.com/grafana/dashboards/25379-klag-kafka-lag-monitoring/)**, click **Load**
3. Pick your Prometheus source, click **Import**

Or upload `demo-dashboard.json` from this directory directly.

### Datadog

1. Download `datadog-dashboard.json` from this directory.
2. In Datadog → **Dashboards → New Dashboard → Import Dashboard JSON**.
3. Select or drag in the JSON file, then click **Import Dashboard**.

Or provision it via the [Datadog Create Dashboard API](https://docs.datadoghq.com/api/latest/dashboards/#create-dashboard):

```bash
curl -X POST "https://api.datadoghq.com/api/v1/dashboard" \
  -H "Content-Type: application/json" \
  -H "DD-API-KEY: ${DD_API_KEY}" \
  -H "DD-APPLICATION-KEY: ${DD_APP_KEY}" \
  --data @dashboard/datadog-dashboard.json
```

See the [Datadog integration docs](https://github.com/themoah/klag/blob/main/website/src/content/docs/integrations/datadog.md)
for end-to-end setup, including `DD_API_KEY`, `DD_SITE`, Helm Secret wiring, and the
metric-name mapping used by the dashboard queries.

## Keywords

Kafka, Kafka lag, consumer lag, consumer group, Kafka monitoring, lag exporter, Klag, Prometheus, Grafana Cloud, OTLP, Datadog, partition lag, hot partition, data loss prevention, consumer offset, topic retention, observability, SRE, Kafka alerting.

Source and docs: https://github.com/themoah/klag
