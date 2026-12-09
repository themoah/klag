---
title: Datadog
description: Ship Klag metrics directly to Datadog using the Datadog Micrometer registry, then import the pre-built Datadog dashboard.
---

Klag can submit metrics straight to Datadog via the Micrometer Datadog registry, with no
Prometheus scrape required. It also ships a pre-built Datadog dashboard so you don't have
to rebuild the Grafana panels by hand.

## Enable

Set the reporter, Kafka collection interval, required API key, and site. The broker
address is a replaceable example and must resolve and be reachable from inside the Klag
container; use Docker network or service DNS for Kafka in another container, or
`host.docker.internal:9092` for Kafka exposed by the host:

```bash
docker run -e KAFKA_BOOTSTRAP_SERVERS=broker.example.com:9092 \
           -e METRICS_REPORTER=datadog \
           -e METRICS_INTERVAL_MS=30000 \
           -e DD_API_KEY='<your-api-key>' \
           -e DD_SITE=datadoghq.com \
           themoah/klag:latest
```

`DD_API_KEY` is required for metric submission. `DD_APP_KEY` is optional and is used
for metadata operations; add `-e DD_APP_KEY='<your-application-key>'` when you want
them. `DD_SITE` defaults to `datadoghq.com`. Use your Datadog site, such as
`datadoghq.eu`, when needed.

`DD_API_KEY`, `DD_APP_KEY`, and `DD_SITE` are environment-only. Klag's
`MicrometerConfig` reads them directly from the process environment; classpath and
external properties files do not configure these credentials.

## Helm

Store credentials in an existing Secret so they do not appear in Helm release values:

```bash
kubectl create secret generic klag-datadog \
  --from-literal=api-key='<your-api-key>' \
  --from-literal=app-key='<your-application-key>'

helm install klag klag/klag \
  --set kafka.bootstrapServers="kafka:9092" \
  --set metrics.reporter="datadog" \
  --set metrics.intervalMs=30000 \
  --set metrics.datadog.existingSecret="klag-datadog" \
  --set metrics.datadog.site="datadoghq.com"
```

The default Secret keys are `api-key` and `app-key`. Change
`metrics.datadog.secretKeys.apiKey` or `metrics.datadog.secretKeys.appKey` if your
Secret uses different keys. See the
[chart README](https://github.com/themoah/klag/blob/main/charts/klag/README.md) for
all Datadog values.

## Dashboard

Klag ships a pre-built Datadog dashboard —
[`dashboard/datadog-dashboard.json`](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard.json) —
that mirrors the Grafana `demo-dashboard.json` for the seven core Klag signals:

- **Consumer Lag by Group** — `sum:klag.consumer.lag` grouped by `consumer_group`.
- **Lag Velocity by Group** — `klag.consumer.lag.velocity` (unscaled from its ×100 transport form), positive = falling behind.
- **Consumer Group State** — toplist of `klag.consumer.group.state` by `consumer_group,state`.
- **Commit Staleness** — `klag.consumer.commit.staleness_seconds` by group/topic, with `>300s` and `>900s` markers.
- **Hot Partitions (Top 20 by Lag)** — toplist of `klag.hot_partition.lag`.
- **Retention / DLP Percent** — `klag.consumer.lag.retention_percent` (unscaled) by group/topic, with `50%` and `100%` markers.
- **Under-Replicated Partitions** — `sum:klag.partition.under_replicated` by `topic`.

The dashboard declares three template variables — `cluster_name`, `consumer_group`,
and `topic` — wired to the same Micrometer tags used by the Grafana panels. Each widget
defaults to a 1h live time window.

### Import via the Datadog UI

1. Download [`dashboard/datadog-dashboard.json`](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard.json) from the repo.
2. In Datadog, open **Dashboards → New Dashboard → Import Dashboard JSON**.
3. Select or drag in the JSON file.
4. Click **Import Dashboard**. Datadog creates a new dashboard with the seven widgets and the three template variables.
5. Adjust the live time window and template variable defaults to fit your environment.

### Import via the Datadog API

For repeatable provisioning (CI, Terraform, etc.) use the
[Create Dashboard API](https://docs.datadoghq.com/api/latest/dashboards/#create-dashboard):

```bash
curl -X POST "https://api.${DD_SITE:-datadoghq.com}/api/v1/dashboard" \
  -H "Content-Type: application/json" \
  -H "DD-API-KEY: ${DD_API_KEY}" \
  -H "DD-APPLICATION-KEY: ${DD_APP_KEY}" \
  --data @dashboard/datadog-dashboard.json
```

`DD_APP_KEY` is required for the dashboard API even though metric submission only needs
`DD_API_KEY`. The endpoint respects `DD_SITE` — use `https://api.datadoghq.eu/api/v1/dashboard`
for the EU site, etc.

### Metric name mapping

Klag's Micrometer registry sends dotted metric names (`klag.consumer.lag`,
`klag.consumer.lag.velocity`, `klag.partition.under_replicated`, …). Datadog ingests them
as-is; tag names are `consumer_group`, `topic`, `partition`, `state`, and `cluster_name`
(only when `KAFKA_CLUSTER_NAME` or a `KAFKA_CLUSTERS` entry `name` is set). See
[Metrics Overview](/metrics/overview/) for the full catalog and which tags each metric
carries. A few metrics are scaled ×100 for transport precision and the dashboard queries
divide them back to natural units:

- `klag.consumer.lag.velocity` → query divides by `100` to get messages/sec.
- `klag.consumer.lag.retention_percent` → query divides by `100` to get percent.
- `klag.hot_partition` (throughput variant) → divide by `100` if you build your own widgets.

## Notes

- `METRICS_INTERVAL_MS` controls how often Klag polls Kafka and refreshes its meters.
  It does not configure the Datadog registry's submission step.
- All [metrics](/metrics/overview/) carry `consumer_group`, `topic`, and `partition`
  tags where applicable, so you can build Datadog monitors per group or topic.
- The pre-built dashboard above is the Datadog counterpart to the
  [Grafana dashboard](/integrations/grafana-dashboard/). It covers the seven core
  signals; for JVM panels and topic size skew, extend it manually or use the Grafana
  dashboard via an OTLP pipeline.
