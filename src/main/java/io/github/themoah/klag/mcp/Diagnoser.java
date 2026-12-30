package io.github.themoah.klag.mcp;

import io.github.themoah.klag.model.ConsumerGroupOffsets.TopicPartitionKey;
import io.github.themoah.klag.model.HotPartitionLag;
import io.github.themoah.klag.model.LagVelocity;
import io.github.themoah.klag.model.MetricsSnapshot.GroupSnapshot;
import io.github.themoah.klag.model.RetentionRisk;
import io.github.themoah.klag.model.StateTransition;
import io.github.themoah.klag.model.TimeToCloseEstimate;
import io.github.themoah.klag.model.TopicSizeSkew;
import io.github.themoah.klag.model.UnderReplicatedPartition;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Rule-based diagnosis of a single consumer group from its snapshot.
 *
 * <p>Pure and deterministic so it can be exhaustively eval-tested. Produces a structured
 * {@link Diagnosis} that the MCP {@code diagnose} tool formats for agents.
 */
public final class Diagnoser {

  private Diagnoser() {}

  /** Severity ordered from least to most urgent. */
  public enum Severity { OK, INFO, WARNING, CRITICAL }

  /**
   * A single diagnostic observation.
   *
   * @param severity how urgent the observation is
   * @param title short headline
   * @param detail explanation and likely-cause hint
   */
  public record Finding(Severity severity, String title, String detail) {}

  /**
   * Full diagnosis for a group.
   *
   * @param group the consumer group ID
   * @param overall the most urgent severity across findings
   * @param findings all observations
   * @param summary one-line human/agent summary
   */
  public record Diagnosis(String group, Severity overall, List<Finding> findings, String summary) {}

  // Retention risk percentage at/above which data loss is considered to have occurred.
  private static final double RETENTION_DATA_LOSS_PERCENT = 100.0;
  // Retention risk percentage at/above which we warn before data loss.
  private static final double RETENTION_WARN_PERCENT = 80.0;
  // Lag below this (messages) is treated as effectively caught up; trend is not noteworthy.
  private static final long NOTABLE_LAG = 100;
  // Number of recent state transitions at/above which the group is flagged as churning.
  private static final int CHURN_THRESHOLD = 3;
  // Commit staleness (seconds) at/above which a lagging group is flagged as a stuck consumer.
  // The raw klag.consumer.commit.staleness_seconds gauge supports alerting at any threshold.
  private static final long STUCK_STALENESS_SECONDS = 300;
  // Size-skew max/mean ratio at/above which a consumed topic is flagged. Alert on
  // klag.topic.size_skew at any threshold; diagnose uses 2.0 (fullest partition holds 2x the mean).
  private static final double SIZE_SKEW_WARN_RATIO = 2.0;

  /**
   * Diagnoses a consumer group.
   *
   * @param g the group snapshot
   * @return the structured diagnosis
   */
  public static Diagnosis diagnose(GroupSnapshot g) {
    List<Finding> findings = new ArrayList<>();

    addStateFinding(g, findings);
    addStateChurnFinding(g, findings);
    addRetentionFinding(g, findings);
    addOfflineFinding(g, findings);
    addUnderReplicatedFinding(g, findings);
    addVelocityFindings(g, findings);
    addHotPartitionFinding(g, findings);
    addStuckConsumerFinding(g, findings);
    addSizeSkewFinding(g, findings);

    Severity overall = findings.stream()
      .map(Finding::severity)
      .max(Severity::compareTo)
      .orElse(Severity.OK);

    if (findings.isEmpty()) {
      findings.add(new Finding(Severity.OK, "Healthy",
        "Group is stable with no lag growth, retention risk, or partition skew."));
    }

    return new Diagnosis(g.consumerGroup(), overall, List.copyOf(findings), summary(g, overall, findings));
  }

  private static void addStateFinding(GroupSnapshot g, List<Finding> findings) {
    // An expression with no default, so a State added without a case here fails to compile.
    Finding finding = switch (g.state()) {
      case DEAD -> new Finding(Severity.CRITICAL, "Group is DEAD",
        "The consumer group no longer exists or has no offsets/members. Consumers are not running.");
      case EMPTY -> new Finding(Severity.WARNING, "No active members",
        "Group has committed offsets but no consumers are attached. Likely all consumers are down.");
      // ASSIGNING/RECONCILING are the KIP-848 (consumer protocol) rebalance states.
      case PREPARING_REBALANCE, COMPLETING_REBALANCE, ASSIGNING, RECONCILING ->
        new Finding(Severity.INFO, "Rebalancing",
          "Group is rebalancing; lag may spike transiently while partitions are reassigned.");
      case UNKNOWN -> new Finding(Severity.INFO, "State unknown",
        "Could not determine group state from the last collection.");
      case STABLE -> null; // healthy baseline, no finding
    };
    if (finding != null) {
      findings.add(finding);
    }
  }

  private static void addStateChurnFinding(GroupSnapshot g, List<Finding> findings) {
    List<StateTransition> history = g.recentTransitions();
    if (history.size() < CHURN_THRESHOLD) {
      return;
    }
    String trail = history.stream()
      .map(t -> t.from().toMetricValue() + "→" + t.to().toMetricValue())
      .collect(Collectors.joining(", "));
    findings.add(new Finding(Severity.WARNING, "Frequent state changes",
      String.format(Locale.ROOT,
        "Group changed state %d times recently (%s). A rebalance storm or flapping members "
        + "destabilises consumption; check for crashing/restarting consumers, session "
        + "timeouts, or slow poll loops.", history.size(), trail)));
  }

  private static void addRetentionFinding(GroupSnapshot g, List<Finding> findings) {
    double maxPercent = g.retentionRisks().stream()
      .mapToDouble(RetentionRisk::percent)
      .max()
      .orElse(0.0);

    if (maxPercent >= RETENTION_DATA_LOSS_PERCENT) {
      findings.add(new Finding(Severity.CRITICAL, "Data loss risk",
        String.format(Locale.ROOT,
          "Lag has reached %.0f%% of the retention window; the consumer is at or behind the "
          + "earliest retained offset and unconsumed messages may be deleted.", maxPercent)));
    } else if (maxPercent >= RETENTION_WARN_PERCENT) {
      findings.add(new Finding(Severity.WARNING, "Approaching retention limit",
        String.format(Locale.ROOT,
          "Lag is %.0f%% of the retention window. If it keeps growing, messages will be lost "
          + "before they are consumed. Scale consumers or raise retention.", maxPercent)));
    }
  }

  private static void addOfflineFinding(GroupSnapshot g, List<Finding> findings) {
    Map<String, List<Integer>> byTopic = g.offlinePartitions().stream()
      .collect(Collectors.groupingBy(TopicPartitionKey::topic, TreeMap::new,
        Collectors.mapping(TopicPartitionKey::partition, Collectors.toList())));
    byTopic.forEach((topic, partitions) -> findings.add(
      new Finding(Severity.CRITICAL, "Offline partitions on " + topic,
        String.format(Locale.ROOT,
          "Topic %s has partitions with no leader: %s. They cannot be read or written, and their "
          + "lag is unknown and missing from this group's totals. Bring the brokers holding "
          + "their replicas back.", topic, partitions.stream().sorted().toList()))));
  }

  private static void addUnderReplicatedFinding(GroupSnapshot g, List<Finding> findings) {
    for (UnderReplicatedPartition u : g.underReplicatedPartitions()) {
      boolean noIsr = u.inSyncReplicaCount() == 0;
      Severity severity = noIsr ? Severity.CRITICAL : Severity.WARNING;
      String title = (noIsr ? "No in-sync replicas" : "Under-replicated partition") + " on " + u.topic();
      findings.add(new Finding(severity, title, String.format(Locale.ROOT,
        "Partition %d of topic %s has %d/%d in-sync replicas.%s", u.partition(), u.topic(),
        u.inSyncReplicaCount(), u.replicaCount(),
        noIsr
          ? " No replica is currently in sync — the partition is unavailable for durable writes and"
            + " at acute risk of data loss on leader failure."
          : " Reduced fault tolerance; a further broker/replica failure risks data loss or"
            + " unavailability for this partition.")));
    }
  }

  private static void addVelocityFindings(GroupSnapshot g, List<Finding> findings) {
    for (LagVelocity v : g.velocities()) {
      if (v.velocity() > 0 && g.totalLag() > 0) {
        findings.add(new Finding(Severity.WARNING, "Lag growing on " + v.topic(),
          String.format(Locale.ROOT,
            "Lag is growing at +%.1f msg/s on topic %s. Consumers are not keeping up with "
            + "producers; add consumers/partitions or speed up processing.", v.velocity(), v.topic())));
      } else if (v.velocity() < 0 && g.totalLag() > NOTABLE_LAG) {
        findings.add(new Finding(Severity.INFO, "Catching up on " + v.topic(),
          "Lag is shrinking on topic " + v.topic() + " (" + describeTimeToClose(g, v.topic()) + ")."));
      }
    }
  }

  private static String describeTimeToClose(GroupSnapshot g, String topic) {
    return g.timeToClose().stream()
      .filter(t -> t.topic().equals(topic))
      .map(TimeToCloseEstimate::estimatedTimeToCloseSeconds)
      .findFirst()
      .map(secs -> "est. " + secs + "s to clear")
      .orElse("recovering");
  }

  private static void addHotPartitionFinding(GroupSnapshot g, List<Finding> findings) {
    for (HotPartitionLag h : g.hotPartitionsByLag()) {
      findings.add(new Finding(Severity.WARNING, "Hot partition on " + h.topic(),
        String.format(Locale.ROOT,
          "Partition %d of topic %s is a lag hot spot (z=%.1f, lag=%d vs mean %.0f). Likely a key "
          + "skew or a slow/stuck consumer for that partition.", h.partition(), h.topic(),
          h.zScore(), h.lag(), h.mean())));
    }
  }

  private static void addStuckConsumerFinding(GroupSnapshot g, List<Finding> findings) {
    long staleness = g.maxCommitStalenessSeconds();
    if (g.totalLag() > 0 && staleness >= STUCK_STALENESS_SECONDS) {
      findings.add(new Finding(Severity.WARNING, "Stuck consumer",
        String.format(Locale.ROOT,
          "Lag is %d but the committed offset has not advanced for %ds. The consumer is likely "
          + "hung, deadlocked, or stuck on a poison message — its members appear alive but are "
          + "making no progress. (Staleness is measured since klag observed the last commit; it "
          + "resets on klag restart.)", g.totalLag(), staleness)));
    }
  }

  private static void addSizeSkewFinding(GroupSnapshot g, List<Finding> findings) {
    for (TopicSizeSkew skew : g.sizeSkews()) {
      if (skew.ratio() >= SIZE_SKEW_WARN_RATIO) {
        findings.add(new Finding(Severity.WARNING, "Size skew on " + skew.topic(),
          String.format(Locale.ROOT,
            "Topic %s has retained-size skew %.2f (fullest partition holds %.2f× the average). "
            + "Uneven partition keys, compaction, or idle partitions leave some partitions much "
            + "fuller than others.", skew.topic(), skew.ratio(), skew.ratio())));
      }
    }
  }

  private static String summary(GroupSnapshot g, Severity overall, List<Finding> findings) {
    if (overall == Severity.OK) {
      return "Group " + g.consumerGroup() + " looks healthy: stable, lag not growing, no retention risk.";
    }
    String top = findings.stream()
      .filter(f -> f.severity() == overall)
      .map(Finding::title)
      .findFirst()
      .orElse("issue detected");
    return "Group " + g.consumerGroup() + " — " + overall + ": " + top + ".";
  }
}
