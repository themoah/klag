---
title: Kubernetes (Helm)
description: Deploy Klag on Kubernetes with the official Helm chart, including SASL authentication and ServiceMonitor support.
---

The official Helm chart is the recommended way to run Klag on Kubernetes. It is
published to a Helm repository served from GitHub Pages and indexed on
[Artifact Hub](https://artifacthub.io/packages/helm/klag/klag).

## Install

```bash
helm repo add klag https://themoah.github.io/klag
helm repo update
helm search repo klag   # find the latest version

helm install klag klag/klag \
  --set kafka.bootstrapServers="kafka-broker:9092"
```

For repeatable deployments, choose a release from
`helm search repo klag --versions` and pass `--version <chart-version>`.

## With SASL authentication

```bash
helm install klag klag/klag \
  --set kafka.bootstrapServers="kafka:9092" \
  --set kafka.securityProtocol="SASL_SSL" \
  --set kafka.saslMechanism="PLAIN" \
  --set kafka.saslJaasConfig="org.apache.kafka.common.security.plain.PlainLoginModule required username='user' password='pass';"
```

## With Amazon MSK IAM

Use the JVM image and the IAM bootstrap servers from MSK. Run Klag with AWS
credentials that have access to the cluster.

For a single MSK cluster, use these Helm values.

```yaml
kafka:
  bootstrapServers: "b-1.example.kafka.us-east-1.amazonaws.com:9098"
  securityProtocol: SASL_SSL
  saslMechanism: AWS_MSK_IAM
  saslJaasConfig: 'software.amazon.msk.auth.iam.IAMLoginModule required;'
extraEnv:
  - name: KAFKA_SASL_CLIENT_CALLBACK_HANDLER_CLASS
    value: software.amazon.msk.auth.iam.IAMClientCallbackHandler
```

When MSK IAM and SCRAM or PLAIN clusters share a deployment, set the IAM configuration only on the MSK entry in `kafka.clusters`. Top-level Kafka settings and `KAFKA_*` variables in `extraEnv` apply as defaults to every cluster. An IAM callback handler set through `extraEnv` also reaches the SCRAM or PLAIN clients and rejects those mechanisms.

```yaml
kafka:
  clusters:
    - name: msk-iam
      bootstrapServers: "b-1.example.kafka.us-east-1.amazonaws.com:9098"
      properties:
        security.protocol: SASL_SSL
        sasl.mechanism: AWS_MSK_IAM
        sasl.jaas.config: 'software.amazon.msk.auth.iam.IAMLoginModule required;'
        sasl.client.callback.handler.class: software.amazon.msk.auth.iam.IAMClientCallbackHandler
```

### AWS credentials on EKS

With the MSK IAM configuration above, Klag uses the AWS SDK default credential chain. Choose either EKS Pod Identity or IAM roles for service accounts (IRSA). Grant the IAM role the [MSK permissions below](#iam-permissions).

#### EKS Pod Identity

Enable EKS Pod Identity on the cluster and configure an IAM role for Pod Identity. Set the service account name in the Klag Helm values. [EKS Pod Identity setup](https://docs.aws.amazon.com/eks/latest/userguide/pod-id-association.html)

```yaml
serviceAccount:
  name: klag
```

Before deploying Klag, create a Pod Identity association for that service account. Use the namespace where you deploy Klag. This example uses `monitoring`.

```bash
aws eks create-pod-identity-association \
  --region '<aws-region>' \
  --cluster-name '<eks-cluster-name>' \
  --namespace monitoring \
  --service-account klag \
  --role-arn 'arn:aws:iam::<account-id>:role/<role-name>'
```

#### IAM roles for service accounts (IRSA)

Configure the IAM role to trust the Klag service account in its namespace, then set the role ARN in the Helm values. [IRSA setup](https://docs.aws.amazon.com/eks/latest/userguide/associate-service-account-role.html)

```yaml
serviceAccount:
  annotations:
    eks.amazonaws.com/role-arn: "arn:aws:iam::<account-id>:role/<role-name>"
```

### IAM permissions

Grant the Klag IAM role these permissions on the corresponding MSK resource ARNs.

| Resource | IAM actions |
| --- | --- |
| Cluster | `kafka-cluster:Connect`, `kafka-cluster:DescribeCluster` |
| Monitored topics | `kafka-cluster:DescribeTopic` |
| Monitored consumer groups | `kafka-cluster:DescribeGroup` |

If `kafka-cluster:DescribeGroup` is scoped to specific consumer groups, set
`metrics.groupFilter` to match the groups covered by the IAM policy. In a
multi-cluster Helm deployment, set `kafka.clusters[].groupFilter` on the MSK
cluster entry.

MSK authorizes IAM identities through IAM policies. See the [MSK IAM action reference](https://docs.aws.amazon.com/msk/latest/developerguide/kafka-actions.html).

## From a local checkout (development)

```bash
helm install klag ./charts/klag \
  --set kafka.bootstrapServers="kafka-broker:9092"
```

## Configuration

The chart exposes Kafka connection, metrics reporter, resource limits, and (optionally) a
`ServiceMonitor` for the Prometheus Operator. See the
[chart README](https://github.com/themoah/klag/blob/main/charts/klag/README.md) for the
full list of values, and the [Configuration Reference](/configuration/reference/) for the
underlying environment variables.

The chart defaults `metrics.reporter` to `prometheus`. The bare application defaults
`METRICS_REPORTER` to `none`, so non-Helm deployments must select a reporter.

## Production guidance

### Keep one replica unless you deduplicate

Klag has no leader election. Each replica polls the same Kafka data and reports the same
metrics. Keep `replicaCount: 1` unless your backend deduplicates them. Multiple
Prometheus replicas create pod-distinguished duplicate series; Datadog and OTLP replicas
double-report the values and may increase ingestion cost.

### Prometheus ServiceMonitor

Set the reporter and ServiceMonitor together:

```bash
helm upgrade --install klag klag/klag \
  --set kafka.bootstrapServers="kafka:9092" \
  --set metrics.reporter="prometheus" \
  --set serviceMonitor.enabled=true
```

The chart rejects a ServiceMonitor with a non-Prometheus reporter because `/metrics`
would return `404`. Add labels under `serviceMonitor.labels` when your Prometheus
Operator uses a label selector. Use `serviceMonitor.metricRelabelings` (post-scrape)
and `serviceMonitor.relabelings` (pre-scrape) to drop high-cardinality labels or mint
extra labels without a second ServiceMonitor. Dropping `member_host`, `consumer_id`,
and `client_id` with `labeldrop` overlaps
`CONSUMER_MEMBER_LABELS_ENABLED=false`, which is cheaper — Klag never builds those
series. See
[Troubleshooting](/guides/troubleshooting/#prometheus-does-not-discover-the-servicemonitor)
for namespace and selector checks.

### Credentials and truststores

Use `kafka.existingSecret` for SASL credentials instead of putting JAAS text in release
values. Mount private truststores or CA material with `extraVolumes` and
`extraVolumeMounts`, then set `kafka.sslTruststoreLocation` to the mounted path. Inject
passwords and settings without first-class chart values through `extraEnv` secret
references or `extraEnvFrom`. The
[chart README](https://github.com/themoah/klag/blob/main/charts/klag/README.md)
documents the expected Secret keys and a truststore mount example.

### Probes and resources

The chart sends liveness checks to `/healthz` and readiness checks to `/readyz`.
`/healthz` only confirms that the process runs. `/readyz` uses the Kafka health
monitors' cached state: it is ready when **any** configured cluster is up, so one
unreachable cluster does not take the Prometheus scrape target down. The JSON body
keeps a top-level `kafka` field (`connected` when any cluster is up) and a
`clusters` array with per-cluster `kafka` status and `name` when the cluster is
named. Increasing the probe `timeoutSeconds` does not give an in-flight Kafka check
more time. Keep the probe roles separate. For slow startup, increase
`readinessProbe.initialDelaySeconds` or `readinessProbe.failureThreshold`.
Tune `kafka.requestTimeoutMs` and `app.healthCheckIntervalMs` when Kafka requests or
health-state refreshes need different timing.

The defaults request `100m` CPU and `256Mi` memory and limit the container to `500m` CPU
and `512Mi` memory. Treat them as a starting point. Measure collection duration and
memory for your group and partition count, then raise requests or limits before reducing
`metrics.intervalMs`; overlapping demand can otherwise cause skipped collection ticks.

### Multiple Kafka clusters

One process can scrape several Kafka clusters. Set `kafka.clusters` with a unique `name` and `bootstrapServers` per entry. Shared SASL/SSL settings apply as defaults to every cluster. Use `clusters[].properties` for non-secret overrides and `kafka.existingSecret` for shared credentials. Helm renders `kafka.clusters` as the plaintext `KAFKA_CLUSTERS` env value, so keep passwords and other secrets in the Secret.

```yaml
kafka:
  clusters:
    - name: msk-a
      bootstrapServers: "b-1.a.example:9092"
    - name: msk-b
      bootstrapServers: "b-1.b.example:9092"
```

Each series is tagged with `cluster_name`. Prometheus Operator target `relabelings`
(for example a scrape-level `cluster` label) apply to the **whole** pod scrape and
cannot split those series; use `cluster_name` in PromQL (the bundled Grafana
dashboard has a Cluster variable). A single cluster can set `kafka.clusterName`
instead of `kafka.clusters`. Without a name, Kafka series omit `cluster_name` and
that dashboard filter matches nothing — set `kafka.clusterName` if you use it.

## Permissions

Klag needs only read-only Kafka access. See [ACL Permissions](/kafka/acl-permissions/).
On Kubernetes-managed Kafka, [Strimzi](/deployment/strimzi/) is fully supported.
