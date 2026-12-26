# Klag — Kafka Consumer Lag Monitoring Dashboards

Track Kafka consumer lag, consumer group health, and data-loss risk in real time. Powered by [Klag](https://github.com/themoah/klag), an open-source Kafka lag exporter.

This directory ships the following importable dashboards:

| File | Backend | Status |
|---|---|---|
| [`demo-dashboard.json`](./demo-dashboard.json) | Grafana (Prometheus / OTLP data source) | Published on [Grafana.com](https://grafana.com/grafana/dashboards/25379-klag-kafka-lag-monitoring/) as dashboard ID **25379**. |
| [`klag-grafana-com.json`](./klag-grafana-com.json) | Grafana.com export (canonical copy of the published dashboard). | Mirror of `demo-dashboard.json`. |
| [`datadog-dashboard.json`](./datadog-dashboard.json) | Datadog, named clusters | Datadog dashboard v1 schema; cluster, group and topic filters. |
| [`datadog-dashboard-single-cluster.json`](./datadog-dashboard-single-cluster.json) | Datadog, one unnamed cluster | Same seven widgets, without a cluster tag filter. |

Consumer lag counts how far a consumer group trails the latest produced offset. When lag
passes topic retention, Kafka deletes messages the consumer never read. You lose data.
These dashboards show lag trends early, so you scale consumers or alert before that
happens. The Datadog dashboard mirrors the seven core Grafana panels (lag by group, lag
velocity, consumer group state history, commit staleness, hot partitions, retention / DLP
percent, missing in-sync replicas); the Grafana dashboard additionally covers
time-based lag, topic size skew, partition/offset detail, and JVM metrics.

## Features

- **Consumer lag** per group, color-coded by threshold
- **Lag velocity** shows whether lag grows or shrinks (messages/sec)
- **Consumer group state** tracking via state tags: Stable, Rebalancing, Dead
- **Partition & offset** detail: per-partition lag, log offsets, topic throughput
- **Hot partition detection** flags skewed partitions via statistical outliers
- **Topic data skew** scores uneven retained size across partitions (opt-in `DATA_SKEW_ENABLED`) — Grafana only
- **Time-based lag** in milliseconds plus estimated time to catch up — Grafana only
- **Data Loss Prevention** shows % of retention consumed and at-risk topics
- **JVM metrics**: heap, GC pause, threads, CPU — Grafana only
- Template variables filter by consumer group and topic; named clusters additionally support `cluster_name`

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

1. Download `datadog-dashboard.json` for named clusters, or `datadog-dashboard-single-cluster.json` for one unnamed cluster.
2. In Datadog, create a blank dashboard.
3. Open the dashboard's **Configure → Import dashboard JSON** menu.
4. Select the JSON file and import it. This replaces the selected dashboard's contents.

For named-cluster selection, set `KAFKA_CLUSTER_NAME` (or the cluster name
in `KAFKA_CLUSTERS`). For an existing unnamed single-cluster installation,
import `datadog-dashboard-single-cluster.json`: it removes `$cluster_name`
from every query and omits the corresponding template variable, so no
cluster tag is required. It is intended for one unnamed cluster only; name
your clusters before using the primary dashboard for multi-cluster selection.

Or provision it via the [Datadog Dashboard API](https://docs.datadoghq.com/api/latest/dashboards/).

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

See the [Datadog integration docs](https://klag.dev/integrations/datadog)
for end-to-end setup, including `DD_API_KEY`, `DD_SITE`, Helm Secret wiring, and the
metric-name mapping used by the dashboard queries.

## Keywords

Kafka, Kafka lag, consumer lag, consumer group, Kafka monitoring, lag exporter, Klag, Prometheus, Grafana Cloud, OTLP, Datadog, partition lag, hot partition, data loss prevention, consumer offset, topic retention, observability, SRE, Kafka alerting.

Source and docs: https://github.com/themoah/klag
