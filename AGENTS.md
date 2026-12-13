# AGENTS.md

Instructions for AI coding agents working in this repository (Claude Code reads this file
too; there is deliberately no `CLAUDE.md`. If you keep a personal `CLAUDE.local.md`, put
`@AGENTS.md` in it so this file still loads). The first sections are the rules that are easy to
violate; the rest is the full reference — architecture, every environment variable, every
metric.

## What this is

**Klag** — a Kafka consumer lag exporter. Java 21 on Vert.x 4.5.34, Micrometer for metrics,
Apache-2.0. It polls Kafka's AdminClient read-only and exports lag and derived signals to
Prometheus, Datadog, OTLP, or StatsD. Docs: https://klag.dev (machine-readable at
https://klag.dev/llms.txt).

Are you trying to *use* Klag rather than develop it — install it, connect it, read its
metrics? Then you want the skill, not this repo: `/plugin marketplace add themoah/klag`,
or fetch https://klag.dev/.well-known/agent-skills/index.json. There is also a read-only
documentation MCP server at `https://klag.dev/mcp`.

## Build and test

Java 21 required (`sdk use java 21.0.9-tem`). Use `./gradlew` locally; CI calls `gradle`
directly, as no wrapper JAR is committed. In a fresh clone, run `gradle wrapper` once to
generate it; `./gradlew run`'s hot reload also calls `./gradlew`.

```bash
./gradlew compileJava
./gradlew test
./gradlew assemble              # fat JAR
./gradlew run                   # run with hot-reload
./scripts/test-helm-chart.sh    # chart templating, offline
./scripts/check-plugin.sh       # plugin manifest shape
cd website && npm run build && npm test   # docs site + generators
```

`./scripts/e2e-test.sh` (k3d + real Kafka + chart + lag asserts),
`./scripts/e2e-strimzi-test.sh` (Strimzi-operator-managed Kafka, KRaft) and
`./scripts/e2e-strimzi-matrix.sh` (Strimzi across supported Kafka versions) spin up real
clusters — slow, and they need Docker. Do not run them speculatively.

### GraalVM Native Image (startup/memory optimized)

Requires a GraalVM JDK 21 (LTS) with `native-image` (e.g. `sdk install java 21.0.2-graalce`).
Run Gradle with that JDK as `JAVA_HOME`/`GRAALVM_HOME`.

```bash
gradle nativeCompile           # -> build/native/nativeCompile/klag (standalone binary)
docker build -f Dockerfile.native -t klag:native .   # distroless runtime image
scripts/benchmark-startup.sh native - build/native/nativeCompile/klag  # startup/RSS bench
```

Native config lives in `build.gradle.kts` (`graalvmNative` block) plus reachability
hints in `src/main/resources/META-INF/native-image/`. Reflection metadata for Netty,
kafka-clients, logback and micrometer comes from the GraalVM Reachability Metadata
Repository (auto-enabled). Entry point is `KlagLauncher` (direct `new MainVerticle()`,
no reflective Vert.x launcher).

**Measured (macOS arm64, prometheus reporter, Kafka up):** native ≈ 70-100 ms startup /
44 MB RSS vs JVM 21 ≈ 470-520 ms / 119 MB. JVM 25 (LTS) showed no startup/memory gain
over 21 for this workload (slightly higher RSS), so the runtime stays on JDK 21.

## Invariants — do not break these

1. **Admin request volume must stay independent of topic count.** Each collection cycle
   runs in two phases: committed offsets for every group (in waves of
   `KAFKA_MAX_CONCURRENT_GROUPS`), then **one** batched `getLogEndOffsets(Set<String>)` for
   the union of their topics — one `describeTopics` plus three `listOffsets` for the whole
   set, not per topic (with `KAFKA_CHUNK_COUNT > 1` the union is split into that many
   batches, so it is one such batched call *per chunk*, still not per topic). Lag assembly
   is then pure computation. Reintroducing a per-topic fetch regresses it to 4 requests ×
   every topic × every cycle. `MetricsCollectorBatchingTest` pins this.
2. **Deleted topics are filtered before `describeTopics`.** The Vert.x wrapper resolves
   `describeTopics` via `allTopicNames()`, so one unknown topic fails the whole batch — and
   committed offsets outlive a deleted topic until `offsets.retention.minutes` (7d), which
   would keep every cycle partial that long. The union is intersected with one cached
   `listTopics()` per cycle; absent topics are treated as deleted (series retired in 1–2
   cycles). Cost: asymmetric ACLs (offsets readable, topic not) look like deletion. A failed
   `listTopics` must propagate, never fall through unfiltered.
3. **Partial cycles hold the failed groups' series and clean up the rest.** Cleaning against
   the cycle's incomplete key set alone would delete live series, so the failed groups'
   previous keys are added back first (`holdFailedGroups`); a failed group keeps its last
   good values while every other group's stale series are retired. The MCP snapshot still
   publishes on a partial cycle; an *empty* snapshot is never published, since wiping the
   agent view is worse than a stale one.
4. **Adding a metric means updating `dashboard/demo-dashboard.json`** and the metrics tables
   in this file and in `website/src/content/docs/metrics/`, so the dashboard and docs stay
   complete.
5. **Version bumps.** One bump of `version` in `build.gradle.kts` per PR that changes the
   application, and `charts/klag/Chart.yaml` `appVersion` plus the artifacthub annotation
   must match it. Website-only or docs-only changes do not bump.

## Style

Async operations return `Future<T>`. Java 21 records for DTOs. SLF4J + Logback. Config
resolves classpath `application.properties` → external `KLAG_CONFIG_FILE` → `KAFKA_*` env
vars, and every `Env`-backed variable also resolves from `-DNAME` and `-Dname.dotted`.
Match the surrounding code's comment density and naming rather than importing a new style.

## Architecture

Vert.x reactive framework with `Future<T>`-based async API.

```
src/main/java/io/github/themoah/klag/
├── MainVerticle.java          # Entry point, HTTP router, lifecycle
├── KlagLauncher.java          # main(); direct new MainVerticle() (native-image friendly)
├── config/                    # AppConfig (HTTP_PORT, KAFKA_HEALTH_CHECK_INTERVAL_MS), Env, VertxConfig
├── health/                    # KafkaHealthMonitor, HealthCheckHandler, HealthStatus, VersionHandler
├── kafka/                     # KafkaClientService[Impl], KafkaClientConfig, KafkaClusters, KafkaClusterSpec, ChunkProcessor
├── mcp/                       # McpHandler, McpProtocol, McpTools, Diagnoser, McpConfig
├── metrics/                   # MetricsCollector, MicrometerReporter, MicrometerConfig, PrometheusHandler
│   ├── velocity/              # LagVelocityTracker, TopicLagHistory
│   ├── hotpartition/          # HotPartitionDetector, HotPartitionConfig, StatisticalUtils
│   ├── dataskew/              # DataSkewDetector, DataSkewConfig
│   ├── freshness/             # CommitFreshnessTracker, CommitFreshnessConfig
│   ├── snapshot/              # SnapshotBuilder, SnapshotStore (MCP snapshot)
│   ├── trend/                 # LagTrendClassifier
│   └── timelag/               # TimeLagEstimator, TimeLagConfig, OffsetTimestampTracker, PartitionOffsetHistory
└── model/                     # Records: ConsumerGroupLag, ConsumerGroupState, PartitionOffsets, LagVelocity, etc.
```

## The website (`website/`) and klag.dev agent surface

Astro + Starlight, Node >= 22.12. Content lives in `website/src/content/docs/`. The site is a
Cloudflare **Worker** with static assets (`website/src/worker.ts` + `wrangler.jsonc`; there is
no Pages project). **Cloudflare Workers Builds** (Git integration on the `klag` Worker)
publishes on push; `.github/workflows/website.yml` only builds, tests, and type-checks. There
is deliberately no local deploy script: do not run `wrangler deploy` from a working tree.

The Worker serves a read-only **documentation MCP server at `klag.dev/mcp`**
(`search_klag_docs`, `get_klag_doc`, `get_klag_config`, `get_klag_metric`), which answers
questions *about* Klag and must not be confused with a running instance's `/mcp`, which
answers questions about a user's consumer groups. Keep that distinction in tool
descriptions and docs.

Several agent-facing artifacts are **generated at build time and must not be hand-edited**:
`dist/llms.txt`, `dist/llms-full.txt`, the per-page `.md` twins, per-section `llms.txt`,
`dist/skills/**`, `dist/.well-known/agent-skills/index.json`, and `src/generated/docs.json`.
Change `website/scripts/gen-llms.mjs` or `gen-skills.mjs` instead. `docs.json` holds the
config/metric tables the MCP tools answer from, parsed out of the reference tables — a table
row that stops matching `| \`NAME\` | ... |` silently drops that key. `gen-skills.mjs` serves
`plugin/` at `/skills/**` with SHA-256 digests in `/.well-known/agent-skills/index.json`, and
re-stamps `openapi.json` with the Gradle version. Hand-written discovery files live in
`website/public/.well-known/`; add new resources to `ai-catalog.json` too, or agents will not
find them. `/developers/` is the human-facing index of all of it.

## Agent onboarding plugin

The repo doubles as a Claude Code marketplace: `.claude-plugin/marketplace.json` (root) points at
`./plugin`, which holds `plugin/.claude-plugin/plugin.json`, `plugin/commands/{install,connect,diagnose}.md`
(→ `/klag:install` etc.) and `plugin/skills/klag/`. Users get it with
`/plugin marketplace add themoah/klag` + `/plugin install klag@klag`. The plugin is the
single source of truth for the skills the site serves.

The `source: "./plugin"` subdir is deliberate: with `"./"` the plugin root is the repo root, so an
install copies the entire tree — a local directory install measured 620 MB (`website/node_modules`,
`build/`, even `.env`), and a GitHub install would clone every tracked file. With `./plugin` the
installed payload is 36 KB. Keep the skill thin — it fetches
`klag.dev/llms.txt` rather than duplicating the config reference, so it cannot drift.
`scripts/check-plugin.sh` pins manifest shape and runs in CI. User-facing page:
`website/src/content/docs/ai/agent-setup.mdx` (`klag.dev/agent-setup`).

## HTTP Endpoints

| Endpoint | Purpose |
|----------|---------|
| `/healthz` | Liveness probe (always 200) |
| `/readyz` | Readiness probe (200 if any configured Kafka cluster is UP, 503 if all are DOWN) |
| `/metrics` | Prometheus scrape endpoint (if enabled) |
| `/version` | Build information |
| `/mcp` | MCP endpoint for AI agents (JSON-RPC over POST; if `MCP_ENABLED=true`) |

## Environment Variables

**App:** `HTTP_PORT` (8888), `KAFKA_HEALTH_CHECK_INTERVAL_MS` (30000), `VERTX_USE_VIRTUAL_THREADS` (true), `KLAG_CONFIG_FILE` (path to external `application.properties`, optional)

Any `Env`-backed variable resolves in order (first non-blank wins): env var `NAME` → JVM property `-DNAME` → dotted `-Dname.dotted` (e.g. `HTTP_PORT` → `-Dhttp.port`). This lets jar/native users configure via `-D`; env keeps precedence. See `config/Env.java#resolve`.

**Kafka:** `KAFKA_BOOTSTRAP_SERVERS` (localhost:9092), `KAFKA_REQUEST_TIMEOUT_MS` (30000), `KAFKA_CHUNK_COUNT` (1 — chunking is *off*; only values >1 enable it), `KAFKA_CHUNK_DELAY_MS` (0), `KAFKA_MAX_CONCURRENT_GROUPS` (50 — caps how many consumer-group offset requests are in flight at once; a concurrency bound, not a throttle, so it applies regardless of chunking). `KAFKA_CLUSTER_NAME` optionally tags Kafka series with `cluster_name` for a single cluster. `KAFKA_CLUSTERS` is a JSON array of `{name, bootstrapServers, ...}` scraped in one process (unique non-blank `name` per entry); when set, `KAFKA_CLUSTER_NAME` is ignored. `KAFKA_CLUSTERS` and `KAFKA_CLUSTER_NAME` are process settings and are **not** forwarded to the AdminClient. Any other `KAFKA_X_Y_Z` env var maps to `kafka.x.y.z` and is forwarded to the AdminClient. Config precedence: classpath `application.properties` < external file at `KLAG_CONFIG_FILE` < `KAFKA_*` env vars. Shared SASL/SSL from process `KAFKA_*` apply as defaults, then each cluster overlay. One Micrometer registry; Kafka series get `cluster_name` on the reporter, not as registry `commonTags`. MCP snapshot is the first cluster only.

`KAFKA_CHUNK_COUNT` must be at least 1 and `KAFKA_CHUNK_DELAY_MS` must be non-negative.
Invalid values loaded through `Env` log a warning and fall back to the defaults above.

**Metrics:** `METRICS_REPORTER` (none/prometheus/datadog/otlp/statsd), `METRICS_INTERVAL_MS` (60000), `METRICS_GROUP_FILTER` (comma-separated glob patterns, default `*`), `METRICS_GROUP_EXCLUDE` (comma-separated glob patterns, default empty), `METRICS_JVM_ENABLED` (false), `CONSUMER_MEMBER_LABELS_ENABLED` (true — tag per-partition `klag.consumer.lag`, `klag.consumer.lag.ms`, and `klag.consumer.committed_offset` with `member_host`/`consumer_id`/`client_id` for the owning consumer instance; kafka-lag-exporter parity. Empty-string values for unowned partitions; set `false` to drop the labels and cut cardinality), `LAG_TREND_DEADBAND_MSG_PER_SEC` (1.0 — STABLE band for the MCP basic lag-trend classifier; |velocity| within the band is STABLE), `METRICS_ASSIGNED_TOPICS_ONLY` (false — when true, Stable groups omit lag for topics with committed offsets but no member assignment; Empty/rebalancing groups are unchanged so outages stay visible). Every setting in this list is `Env`-backed and accepts both exact-name and dotted JVM properties, including `-DMETRICS_REPORTER=prometheus` and `-Dmetrics.reporter=prometheus`. A group is monitored iff it matches any include segment AND no exclude segment.

**Hot Partition Detection:**
- `HOT_PARTITION_ENABLED` (true) - Enable/disable hot partition detection
- `HOT_PARTITION_SIGMA_MULTIPLIER` (2.0) - Standard deviations for outlier threshold
- `HOT_PARTITION_MIN_PARTITIONS` (3) - Minimum partitions per topic for detection
- `HOT_PARTITION_MIN_SAMPLES` (3) - Minimum samples for throughput calculation
- `HOT_PARTITION_BUFFER_SIZE` (20) - Samples to retain per partition

The sigma multiplier must be finite and positive, minimum partitions and samples must be at
least 2, and the buffer size must be at least the minimum sample count. Invalid values log a
warning and fall back to the documented defaults. If the buffer size is smaller than a valid
minimum sample count, it is raised to the minimum sample count.

**Time-Based Lag Estimation:**
- `TIME_LAG_ENABLED` (true) - Enable/disable time-based lag estimation
- `TIME_LAG_MIN_MESSAGES` (100) - Minimum lag messages required for time-to-close estimates
- `TIME_LAG_INTERPOLATION_BUFFER_SIZE` (60) - Number of offset/timestamp points per partition for interpolation
- `TIME_LAG_STALE_PRODUCER_THRESHOLD_MS` (180000) - Time in ms before a producer with no offset progress is considered stale

Minimum lag messages must be non-negative, the interpolation buffer must contain at least 2
points, and the stale-producer threshold must be positive. Invalid values log a warning and
fall back to the documented defaults.

**Commit Freshness:**
- `COMMIT_FRESHNESS_ENABLED` (true) - Track time since each group+topic last advanced its committed offset. Kafka exposes no commit timestamp, so freshness is *inferred*: klag timestamps when the observed committed offset changes. The clock starts at klag startup and resets on restart (it measures time since klag last *observed* a commit, not the absolute commit time). Staleness is only reported while lag > 0. The MCP `diagnose` stuck-consumer flag fires at 300s (constant; alert on the raw gauge at any threshold).

**ISR (In-Sync Replica) Monitoring:**
- `ISR_ENABLED` (true) - Detect and report under-replicated partitions (replica count > ISR count). Uses topic/partition metadata already fetched every cycle (`describeTopics`) — no additional Kafka calls or ACLs beyond what klag already requires.

**Topic data skew (opt-in):**
- `DATA_SKEW_ENABLED` (false) - Score retained-size imbalance across a topic's partitions as `max/mean` of `logEndOffset − logStartOffset`. No extra Kafka calls. When off: no gauges, no MCP diagnose findings.
- `DATA_SKEW_MIN_PARTITIONS` (2) - Minimum partitions per topic before a score is emitted.

**MCP (AI agent access):** (all `Env`-backed, so `-DMCP_AUTH_TOKEN` / `-Dmcp.auth.token` work too)
- `MCP_ENABLED` (false) - Expose the `/mcp` endpoint for AI agents (SRE/dev). Opt-in; zero impact when off.
- `MCP_AUTH_TOKEN` (empty) - When set, requires `Authorization: Bearer <token>`. Empty = open (logged warning).
- `MCP_PATH` (/mcp) - HTTP path of the MCP endpoint.

MCP is read-only and served from an in-memory snapshot the metrics collector publishes after each
cycle — it never queries Kafka or touches the collection flow. Transport: Streamable HTTP (JSON-RPC
2.0 over POST; GET returns 405). Tools: `list_consumer_groups`, `get_consumer_group_lag`,
`find_lagging_groups`, `diagnose` (composite severity assessment). Requires `METRICS_REPORTER` set
(snapshot is only populated when metrics collection runs).

Each group snapshot also carries a **basic lag trend** (`growing`/`shrinking`/`stable`, per-topic +
`overallTrend` rollup, derived from lag velocity via `LAG_TREND_DEADBAND_MSG_PER_SEC`) and a rolling
**state-change history** (last 10 `from→to` transitions). `get_consumer_group_lag` returns `trends`,
`overallTrend`, and `recentTransitions`; `list_consumer_groups`/`find_lagging_groups` include
`overallTrend`; `diagnose` flags frequent state changes (rebalance storm / flapping), **stuck
consumers** (lag > 0 but committed offset frozen), and **size skew** on consumed topics
(ratio ≥ 2.0 when `DATA_SKEW_ENABLED`). `get_consumer_group_lag`/`find_lagging_groups`
also expose `commitStalenessSeconds` (max across the group's lagging topics; -1 when none).

**Logging:** `LOG_LEVEL`, `LOG_LEVEL_KLAG` (falls back to `LOG_LEVEL`, then `INFO`), `LOG_LEVEL_KAFKA`, `LOG_LEVEL_HEALTH`, `LOG_LEVEL_METRICS`, `LOG_LEVEL_KAFKA_CLIENT` (Apache kafka-clients, default `INFO`), `LOG_LEVEL_KAFKA_LIST_OFFSETS_HANDLER` (Apache `ListOffsetsHandler`, default `ERROR` — silences the redundant per-scrape MAX_TIMESTAMP WARN on Kafka <3.0; raise to `WARN`/`DEBUG` when investigating other listOffsets issues)


**OTLP Configuration (when METRICS_REPORTER=otlp):**

*Standard OpenTelemetry Variables:*
- `OTEL_EXPORTER_OTLP_ENDPOINT` - Base endpoint (e.g., http://localhost:4318)
- `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` - Metrics-specific endpoint (overrides base)
- `OTEL_EXPORTER_OTLP_HEADERS` - Authentication headers (format: key1=value1,key2=value2)
- `OTEL_EXPORTER_OTLP_METRICS_HEADERS` - Metrics-specific headers (overrides general)
- `OTEL_METRIC_EXPORT_INTERVAL` - Export interval in milliseconds (default: 60000)
- `OTEL_SERVICE_NAME` - Service name for resource attributes (default: klag)
- `OTEL_RESOURCE_ATTRIBUTES` - Additional resource attributes (format: key1=value1,key2=value2)
- `OTEL_EXPORTER_OTLP_CERTIFICATE` - Path to a PEM CA bundle the exporter additionally trusts (for an HTTPS collector with an internally-signed cert). Added on top of the JVM default trust, never replacing it, and scoped to the OTLP exporter (Kafka TLS is unaffected).

*Custom Variables (override OTEL_* vars):*
- `OTLP_ENDPOINT` - Direct endpoint URL (default: http://localhost:4318/v1/metrics)
- `OTLP_STEP_MS` - Export interval in milliseconds (default: 60000)
- `OTLP_HEADERS` - Authentication headers (format: key1=value1,key2=value2)
- `OTLP_RESOURCE_ATTRIBUTES` - Resource attributes (format: key1=value1,key2=value2)
- `OTLP_CA_CERT_PATH` (overrides `OTEL_EXPORTER_OTLP_CERTIFICATE`) - Path to a PEM CA bundle the exporter additionally trusts, for an HTTPS collector with an internally-signed cert. Trust is additive over the JVM defaults (never reduced). If set but the file is missing/empty/unparseable, OTLP registry creation fails fast rather than silently falling back to default trust.

*Note:* Protocol is HTTP only (port 4318); both `http://` and `https://` endpoints are supported (point `OTLP_CA_CERT_PATH` at the CA bundle for an internally-signed HTTPS collector). Aggregation temporality is cumulative.

*Example for Grafana Cloud:*
```bash
METRICS_REPORTER=otlp
OTEL_EXPORTER_OTLP_ENDPOINT=https://otlp-gateway-prod-us-east-0.grafana.net/otlp
OTEL_EXPORTER_OTLP_HEADERS=Authorization=Basic <base64-encoded-credentials>
OTEL_SERVICE_NAME=klag-production
```

*Example for Local OpenTelemetry Collector:*
```bash
METRICS_REPORTER=otlp
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318
OTEL_SERVICE_NAME=klag-dev
OTEL_RESOURCE_ATTRIBUTES=environment=development,cluster=local
```

**StatsD Configuration (when METRICS_REPORTER=statsd):**
- `STATSD_HOST` (localhost) - StatsD agent host (Datadog Agent, Telegraf, etc.)
- `STATSD_PORT` (8125) - StatsD agent UDP port; must be 1-65535
- `STATSD_FLAVOR` (datadog) - Line protocol: `datadog` (DogStatsD), `telegraf`, `sysdig`, or `etsy`. `etsy` has no tags, so tags are folded into metric names (warning logged).

All three are `Env`-backed (`-DSTATSD_HOST` / `-Dstatsd.host` work). Invalid port or flavor logs a warning and falls back to the default. Transport is UDP (fire-and-forget: a missing agent never blocks or fails Klag). Gauges are sent every 10s (Micrometer's polling frequency) though values change once per `METRICS_INTERVAL_MS`. Tag volume matters for Datadog custom-metric billing; `CONSUMER_MEMBER_LABELS_ENABLED=false` cuts it.

## Metrics Exposed

- `klag.consumer.lag[.sum/.max/.min]` - Consumer lag: base metric per partition; `.sum/.max/.min` aggregated per `consumer_group`+`topic` (group total via `sum by(consumer_group)(klag_consumer_lag_sum)`)
- `klag.partition.log_end_offset`, `klag.partition.log_start_offset`
- `klag.consumer.committed_offset`, `klag.consumer.group.state`
- `klag.topic.partitions` - Partition count per topic
- `klag.consumer.lag.velocity` - Lag velocity (messages/second × 100)

**Hot Partition Metrics (conditional - only reported when outliers exist):**
- `klag.hot_partition.lag` - Partition lag when statistically high (outlier)
- `klag.hot_partition` - Partition throughput × 100 when statistically high (outlier)

**Time-Based Lag Metrics:**
- `klag.consumer.lag.ms` - Lag in milliseconds (`lag_ms = currentTime - committedMessageTimestamp`). **Primary:** linear interpolation between Kafka `listOffsets` log start/end timestamps and offsets. **Fallback:** poll-time `(logEndOffset, systemTime)` history when Kafka timestamps are invalid (e.g. `logStartTimestamp=0`); requires 2+ poll intervals and does not extrapolate beyond the oldest retained sample (`TIME_LAG_INTERPOLATION_BUFFER_SIZE`). Emitted both per-partition (`partition` tag, plus member labels when enabled) and as a topic-level aggregate = max across partitions (no `partition` tag or member labels); select the rollup with `{partition=""}`, drill down with `{partition!=""}`.
- `klag.consumer.lag.time_to_close_seconds` - Estimated seconds until lag reaches zero (only when catching up and lag > threshold)

**Data Loss Prevention (DLP) Metrics:**
- `klag.consumer.lag.retention_percent` - Percentage of retention window consumed by lag (value × 100 for precision); enables alerting before data loss. Formula: `(lag / (logEndOffset - logStartOffset)) * 100`. Value of 100% means data loss has occurred (consumer behind logStartOffset). Excludes empty partitions. Emitted both per-partition (`partition` tag) and as a topic-level aggregate = max across partitions (no `partition` tag); same `{partition=""}` / `{partition!=""}` selection as `klag.consumer.lag.ms`.

**Commit Freshness Metrics:**
- `klag.consumer.commit.staleness_seconds` - Seconds since the committed offset last advanced for a group+topic. Only reported while lag > 0 (a frozen-but-idle consumer is not stuck). High/rising = a wedged consumer with pending work that lag alone misses. Inferred — Kafka exposes no commit timestamp, so this measures time since klag *observed* a commit and resets on klag restart.

**ISR Metrics (conditional - only reported when a partition is under-replicated):**
- `klag.partition.under_replicated` - Count of missing in-sync replicas (`replicaCount - inSyncReplicaCount`) for a partition currently under-replicated. Detects fault-tolerance loss (isr.size() < replicas.size()); does not compare against `min.insync.replicas`.

**Topic data skew (opt-in — only when `DATA_SKEW_ENABLED=true`):**
- `klag.topic.size_skew` - `max(retained) / mean(retained)` × 100 per topic, where `retained = max(0, logEndOffset − logStartOffset)`. 100 = even; 200 = fullest partition holds 2× the average. Tags: `topic`, plus `cluster_name` when the cluster is named. Topics with fewer than `DATA_SKEW_MIN_PARTITIONS` partitions are skipped; all-empty topics score 100. Complementary to hot partitions (produce-rate outliers vs stored-size imbalance). MCP `diagnose` warns at ratio ≥ 2.0.

Note: `klag.hot_partition` only has `topic` and `partition` tags (throughput is partition-level, independent of consumers)
Note: `klag.partition.under_replicated` only has `topic` and `partition` tags (ISR status is partition-level, independent of consumers)
Note: `klag.topic.size_skew` has a `topic` tag (retained-size skew is topic-level, independent of consumers) and `cluster_name` when the cluster is named. Gauge is stored ×100; Grafana divides by 100.
Note: `klag.consumer.lag.time_to_close_seconds` has only `consumer_group` and `topic` tags (per-topic granularity, trend metric)
Note: `klag.consumer.lag.ms` and `klag.consumer.lag.retention_percent` have `consumer_group`+`topic` for the aggregate series and additionally `partition` for the per-partition series (aggregate = topic-level max, no `partition` tag; select rollups with `{partition=""}`, per-partition with `{partition!=""}`). Per-partition `klag.consumer.lag.ms` also has member labels when enabled.
Note: Commit freshness metric only has `consumer_group` and `topic` tags (per-topic granularity)
Note: when `CONSUMER_MEMBER_LABELS_ENABLED=true` (default), per-partition `klag.consumer.lag`, `klag.consumer.lag.ms`, and `klag.consumer.committed_offset` also carry `member_host`/`consumer_id`/`client_id` for the owning consumer instance (empty strings when unowned). Partition-level `klag.partition.log_*_offset` metrics stay member-agnostic. Members rotate on rebalance, so these series churn; the two-phase stale-gauge cleanup retires old owners within 1–2 intervals.
Note: `klag.consumer.group.state` carries the state as a *tag*; on a state change the old-state series survives 1–2 collection intervals (two-phase stale-gauge cleanup), so both states export during that window. Key alerts on the most recent sample rather than series existence.

## Grafana Dashboard

A pre-built comprehensive Grafana dashboard is available in `dashboard/demo-dashboard.json`.

**Dashboard Features:**
- **Consumer Lag Overview** - Real-time lag monitoring by consumer group with color-coded thresholds
- **Lag Velocity Tracking** - Identifies if lag is growing or shrinking over time
- **Consumer Group Health** - State monitoring with visual alerts for unhealthy states
- **Partition & Offset Details** - Topic throughput and per-partition lag visualization
- **Template Variables** - Filter by consumer group and topic dynamically
- **Auto-refresh** - Updates every 1 minute by default

**Panels Included:**
- Current Lag by Consumer Group (time series)
- Max Lag stat with thresholds
- Active consumer groups count
- Lag velocity trends
- Consumer group state table
- Lag distribution bar gauge
- Partition count by topic
- Topic throughput (log end offset rate)
- Top 10 partition offset gaps
- Hot Partition Detection (count, table, time series)
- Topic Data Skew (max ratio, per-topic table/time series, retained messages by partition; requires `DATA_SKEW_ENABLED`)
- Under-Replicated Partitions (ISR) (count, table, time series)
- Time-Based Lag Estimation (max time lag, groups catching up, time lag chart, time-to-close chart)
- Commit Staleness by Consumer Group (seconds since last observed commit, while lagging)
- Data Loss Prevention (max retention risk, at-risk topics count, retention percent chart, at-risk table)
- JVM Memory Usage (heap/non-heap)
- JVM GC Pause Time
- JVM Thread States (stacked)
- Process CPU Usage
- JVM Memory Allocation Rate
- JVM Loaded Classes

When you add a metric, add a panel for it to `dashboard/demo-dashboard.json` and add it to the
metrics tables here and in `website/src/content/docs/metrics/`, so the dashboard and docs stay complete.

**Import to Grafana Cloud:**
1. Navigate to Grafana → Dashboards → Import
2. Upload `dashboard/demo-dashboard.json`
3. Select your OTLP/Prometheus-compatible data source
4. Customize refresh interval and time range as needed

**Requirements:**
- Klag running with `METRICS_REPORTER=otlp` (or `prometheus`)
- Metrics flowing to Grafana Cloud or Prometheus-compatible backend
- Data source configured in Grafana with PromQL support
