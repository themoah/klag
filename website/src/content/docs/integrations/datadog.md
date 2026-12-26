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

Klag ships a pre-built Datadog dashboard,
[`dashboard/datadog-dashboard.json`](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard.json),
and a [single unnamed-cluster variant](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard-single-cluster.json),
which mirror the Grafana `demo-dashboard.json` for the seven core Klag signals:

- **Consumer Lag by Group** — `sum:klag.consumer.lag.sum` grouped by `consumer_group`; the metric is already a per-topic aggregate.
- **Lag Velocity by Group** — sum the topic-level `klag.consumer.lag.velocity` gauges (divide by 100); positive = falling behind. Follows the selected topic.
- **Consumer Group State History** — `klag.consumer.group.state` by `consumer_group,state`, without ranking by the numeric value. Read the state from its tag; the value counts cumulative transitions, not severity. Old state series may persist for one or two collection intervals.
- **Commit Staleness** — `klag.consumer.commit.staleness_seconds` by group/topic, with `>300s` and `>900s` markers.
- **Hot Partitions (Top 20 by Lag)** — rank the last reported `klag.hot_partition.lag` per group/topic/partition.
- **Retention / DLP Percent** — topic-level max `klag.consumer.lag.retention_percent` (divide by 100) by group/topic, excluding the per-partition series and preserving max over the rollup; markers at 50% and 100%.
- **Missing In-Sync Replicas** — `sum:klag.partition.under_replicated` by `topic` counts missing in-sync replicas, not the number of affected partitions.

The named-cluster dashboard declares three template variables — `cluster_name`, `consumer_group`,
and `topic` — wired to the same Micrometer tags used by the Grafana panels. Each widget
defaults to a 1h live time window. The group-state and replica panels do
not carry every tag: topic selection does not apply to group-state history,
and consumer-group selection does not apply to replica metrics.

For live cluster selection, configure `KAFKA_CLUSTER_NAME` for a single
cluster (or the name of each `KAFKA_CLUSTERS` entry). For an unnamed single-cluster
installation, import the `datadog-dashboard-single-cluster.json` variant: it
removes `$cluster_name` from every query and omits that template variable,
so no cluster tag is required. It is intended for one unnamed cluster only.
Name your clusters and use the primary dashboard for multi-cluster selection.
Datadog supports the full `$variable` tag-filter syntax; `$variable.value` is
only the raw selected value (see [template variables](https://docs.datadoghq.com/dashboards/template_variables/)).

### Import via the Datadog UI

1. Download [`dashboard/datadog-dashboard.json`](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard.json) for named clusters, or [`dashboard/datadog-dashboard-single-cluster.json`](https://github.com/themoah/klag/blob/main/dashboard/datadog-dashboard-single-cluster.json) for one unnamed cluster.
2. In Datadog, create a blank dashboard.
3. Open the dashboard's **Configure → Import dashboard JSON** menu.
4. Select the JSON file and import it. The selected dashboard is replaced with seven widgets and the selected file's template variables.
5. Adjust the live time window and template variable defaults to fit your environment.

### Import via the Datadog API

Use the [Create Dashboard API](https://docs.datadoghq.com/api/latest/dashboards/#create-dashboard)
for the initial creation, and the [Update Dashboard API](https://docs.datadoghq.com/api/latest/dashboards/#update-a-dashboard)
with the returned dashboard ID for repeatable provisioning.

Run these commands from the repository root in a shell with tracing disabled
(no `set -x`). Load `DD_API_KEY` and `DD_APP_KEY` securely into the shell
environment beforehand. Use the public Datadog API hostname for your actual site.

```bash
(
  set +x
  set -eu
  : "${DD_API_KEY:?Set DD_API_KEY}"
  : "${DD_APP_KEY:?Set DD_APP_KEY}"
  site="${DD_SITE:-datadoghq.com}"
  case "$site" in
    datadoghq.com|us3.datadoghq.com|us5.datadoghq.com|datadoghq.eu|ap1.datadoghq.com|ap2.datadoghq.com|uk1.datadoghq.com|ddog-gov.com|us2.ddog-gov.com) ;;
    *) printf 'Unsupported DD_SITE\n' >&2; exit 2 ;;
  esac
  dashboard_file="${DD_DASHBOARD_FILE:-dashboard/datadog-dashboard.json}"
  case "$dashboard_file" in
    dashboard/datadog-dashboard.json|dashboard/datadog-dashboard-single-cluster.json) ;;
    *) printf 'Invalid DD_DASHBOARD_FILE\n' >&2; exit 2 ;;
  esac
  endpoint="https://api.$site/api/v1/dashboard"
  case "${DD_DASHBOARD_ID:-}" in
    "") method=POST ;;
    *[!a-zA-Z0-9_-]*) printf 'Invalid DD_DASHBOARD_ID\n' >&2; exit 2 ;;
    *) method=PUT; endpoint="$endpoint/$DD_DASHBOARD_ID" ;;
  esac
  printf 'header = "DD-API-KEY: %s"\nheader = "DD-APPLICATION-KEY: %s"\n' \
    "$DD_API_KEY" "$DD_APP_KEY" |
    curl --disable --fail-with-body --silent --show-error --config - \
      -X "$method" "$endpoint" \
      -H "Content-Type: application/json" \
      --data-binary "@$dashboard_file"
)
```

Set `DD_DASHBOARD_FILE=dashboard/datadog-dashboard-single-cluster.json` to
provision the single-cluster variant instead of the named-cluster dashboard.
The initial POST creates a dashboard; save the returned `id` (and set
`DD_DASHBOARD_ID` to it) before re-running to update that dashboard with PUT.
A timed-out POST may have succeeded: check the dashboard list before retrying.
Serialize initial creation across concurrent provisioning jobs. Use only the
ID of the dashboard you intend to replace. Passing credentials through curl
configuration on stdin keeps them out of curl's command-line arguments; do
not run with shell tracing or curl's verbose/trace flags.

`DD_APP_KEY` is required for the dashboard API even though metric submission
only needs `DD_API_KEY`.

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
