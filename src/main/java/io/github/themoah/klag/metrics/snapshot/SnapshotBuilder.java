package io.github.themoah.klag.metrics.snapshot;

import io.github.themoah.klag.model.ConsumerGroupLag;
import io.github.themoah.klag.model.ConsumerGroupState;
import io.github.themoah.klag.model.ConsumerGroupState.State;
import io.github.themoah.klag.metrics.trend.LagTrendClassifier;
import io.github.themoah.klag.model.HotPartitionLag;
import io.github.themoah.klag.model.HotPartitionThroughput;
import io.github.themoah.klag.model.LagMs;
import io.github.themoah.klag.model.LagTrend;
import io.github.themoah.klag.model.LagTrend.Direction;
import io.github.themoah.klag.model.LagVelocity;
import io.github.themoah.klag.model.MetricsSnapshot;
import io.github.themoah.klag.model.MetricsSnapshot.GroupSnapshot;
import io.github.themoah.klag.model.RetentionRisk;
import io.github.themoah.klag.model.StateTransition;
import io.github.themoah.klag.model.TimeToCloseEstimate;
import io.github.themoah.klag.model.TopicSizeSkew;
import io.github.themoah.klag.model.UnderReplicatedPartition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Pure assembly of a {@link MetricsSnapshot} from the per-cycle data the collector already
 * computes. Side-effect free so it is fully unit-testable and safe to run best-effort.
 */
public final class SnapshotBuilder {

  private SnapshotBuilder() {}

  /**
   * Builds an immutable snapshot from the collector's reporting data.
   *
   * @param timestampMs wall-clock time of assembly
   * @param lagData per-group lag detail (defines the set of groups in the snapshot)
   * @param stateData group ID to state (missing entries default to UNKNOWN)
   * @param velocities per group+topic lag velocity
   * @param lagMsData per group+topic lag in ms
   * @param timeToClose per group+topic time-to-close estimates
   * @param retentionRisks per group+topic retention risk
   * @param hotByLag per group+topic+partition lag outliers
   * @param hotByThroughput topic-level throughput outliers (no consumer dimension)
   * @return the assembled snapshot with no transition history and the default trend deadband
   */
  public static MetricsSnapshot build(
    long timestampMs,
    List<ConsumerGroupLag> lagData,
    Map<String, ConsumerGroupState> stateData,
    List<LagVelocity> velocities,
    List<LagMs> lagMsData,
    List<TimeToCloseEstimate> timeToClose,
    List<RetentionRisk> retentionRisks,
    List<HotPartitionLag> hotByLag,
    List<HotPartitionThroughput> hotByThroughput
  ) {
    return build(timestampMs, lagData, stateData, velocities, lagMsData, timeToClose,
      retentionRisks, hotByLag, hotByThroughput, Map.of(), 1.0, Map.of());
  }

  /**
   * Builds an immutable snapshot including state-transition history and lag-trend classification.
   * See the 9-argument overload for the shared parameters.
   *
   * @param timestampMs wall-clock time of assembly
   * @param lagData per-group lag detail (defines the set of groups in the snapshot)
   * @param stateData group ID to state (missing entries default to UNKNOWN)
   * @param velocities per group+topic lag velocity
   * @param lagMsData per group+topic lag in ms
   * @param timeToClose per group+topic time-to-close estimates
   * @param retentionRisks per group+topic retention risk
   * @param hotByLag per group+topic+partition lag outliers
   * @param hotByThroughput topic-level throughput outliers (no consumer dimension)
   * @param transitionsByGroup recent state transitions per group (empty if untracked)
   * @param lagTrendDeadband STABLE band magnitude (msg/s) for trend classification
   * @param stalenessByGroup max commit staleness seconds per group (missing = -1, unknown/none)
   * @return the assembled snapshot
   */
  public static MetricsSnapshot build(
    long timestampMs,
    List<ConsumerGroupLag> lagData,
    Map<String, ConsumerGroupState> stateData,
    List<LagVelocity> velocities,
    List<LagMs> lagMsData,
    List<TimeToCloseEstimate> timeToClose,
    List<RetentionRisk> retentionRisks,
    List<HotPartitionLag> hotByLag,
    List<HotPartitionThroughput> hotByThroughput,
    Map<String, List<StateTransition>> transitionsByGroup,
    double lagTrendDeadband
  ) {
    return build(timestampMs, lagData, stateData, velocities, lagMsData, timeToClose,
      retentionRisks, hotByLag, hotByThroughput, transitionsByGroup, lagTrendDeadband, Map.of());
  }

  /**
   * Builds a snapshot including commit staleness. See the 11-argument overload for shared params.
   *
   * @param stalenessByGroup max commit staleness seconds per group (missing = -1, unknown/none)
   * @return the assembled snapshot
   */
  public static MetricsSnapshot build(
    long timestampMs,
    List<ConsumerGroupLag> lagData,
    Map<String, ConsumerGroupState> stateData,
    List<LagVelocity> velocities,
    List<LagMs> lagMsData,
    List<TimeToCloseEstimate> timeToClose,
    List<RetentionRisk> retentionRisks,
    List<HotPartitionLag> hotByLag,
    List<HotPartitionThroughput> hotByThroughput,
    Map<String, List<StateTransition>> transitionsByGroup,
    double lagTrendDeadband,
    Map<String, Long> stalenessByGroup
  ) {
    return build(timestampMs, lagData, stateData, velocities, lagMsData, timeToClose,
      retentionRisks, hotByLag, hotByThroughput, transitionsByGroup, lagTrendDeadband,
      stalenessByGroup, List.of(), List.of());
  }

  /**
   * Builds a snapshot including under-replicated partition (ISR) data. See the 14-argument
   * overload for the shared parameters.
   *
   * @param underReplicatedPartitions topic-level under-replicated partitions detected this cycle
   *        (no consumer dimension); denormalized per group by matching against each group's own
   *        consumed partitions
   * @return the assembled snapshot
   */
  public static MetricsSnapshot build(
    long timestampMs,
    List<ConsumerGroupLag> lagData,
    Map<String, ConsumerGroupState> stateData,
    List<LagVelocity> velocities,
    List<LagMs> lagMsData,
    List<TimeToCloseEstimate> timeToClose,
    List<RetentionRisk> retentionRisks,
    List<HotPartitionLag> hotByLag,
    List<HotPartitionThroughput> hotByThroughput,
    Map<String, List<StateTransition>> transitionsByGroup,
    double lagTrendDeadband,
    Map<String, Long> stalenessByGroup,
    List<UnderReplicatedPartition> underReplicatedPartitions
  ) {
    return build(timestampMs, lagData, stateData, velocities, lagMsData, timeToClose,
      retentionRisks, hotByLag, hotByThroughput, transitionsByGroup, lagTrendDeadband,
      stalenessByGroup, underReplicatedPartitions, List.of());
  }

  /**
   * Builds a snapshot including topic size-skew scores. See the 13-argument overload for
   * the shared parameters.
   *
   * @param sizeSkews topic-level retained-size skew scores (no consumer dimension);
   *        denormalized per group by matching against each group's consumed topics
   * @return the assembled snapshot
   */
  public static MetricsSnapshot build(
    long timestampMs,
    List<ConsumerGroupLag> lagData,
    Map<String, ConsumerGroupState> stateData,
    List<LagVelocity> velocities,
    List<LagMs> lagMsData,
    List<TimeToCloseEstimate> timeToClose,
    List<RetentionRisk> retentionRisks,
    List<HotPartitionLag> hotByLag,
    List<HotPartitionThroughput> hotByThroughput,
    Map<String, List<StateTransition>> transitionsByGroup,
    double lagTrendDeadband,
    Map<String, Long> stalenessByGroup,
    List<UnderReplicatedPartition> underReplicatedPartitions,
    List<TopicSizeSkew> sizeSkews
  ) {
    Map<String, List<LagVelocity>> velByGroup = groupBy(velocities, LagVelocity::consumerGroup);
    Map<String, List<LagMs>> lagMsByGroup = groupBy(lagMsData, LagMs::consumerGroup);
    Map<String, List<TimeToCloseEstimate>> ttcByGroup = groupBy(timeToClose, TimeToCloseEstimate::consumerGroup);
    Map<String, List<RetentionRisk>> riskByGroup = groupBy(retentionRisks, RetentionRisk::consumerGroup);
    Map<String, List<HotPartitionLag>> hotByGroup = groupBy(hotByLag, HotPartitionLag::consumerGroup);
    Map<String, UnderReplicatedPartition> underReplicatedByKey = underReplicatedPartitions.stream()
      .collect(Collectors.toMap(u -> tpKey(u.topic(), u.partition()), u -> u, (a, b) -> a));
    Map<String, TopicSizeSkew> sizeSkewByTopic = sizeSkews.stream()
      .collect(Collectors.toMap(TopicSizeSkew::topic, s -> s, (a, b) -> a));

    List<GroupSnapshot> groups = new ArrayList<>(lagData.size());
    for (ConsumerGroupLag lag : lagData) {
      String group = lag.consumerGroup();
      State state = stateData.containsKey(group) ? stateData.get(group).state() : State.UNKNOWN;
      List<LagVelocity> groupVelocities = velByGroup.getOrDefault(group, List.of());
      List<LagTrend> trends = LagTrendClassifier.perTopic(groupVelocities, lagTrendDeadband);
      Direction overallTrend = LagTrendClassifier.overall(trends, lag.totalLag());
      List<UnderReplicatedPartition> groupUnderReplicated = lag.partitions().stream()
        .map(p -> underReplicatedByKey.get(tpKey(p.topic(), p.partition())))
        .filter(Objects::nonNull)
        .toList();
      List<TopicSizeSkew> groupSizeSkews = lag.partitions().stream()
        .map(p -> sizeSkewByTopic.get(p.topic()))
        .filter(Objects::nonNull)
        .distinct()
        .toList();
      groups.add(new GroupSnapshot(
        group,
        state,
        lag.totalLag(),
        lag.maxLag(),
        lag.minLag(),
        lag.partitions(),
        groupVelocities,
        lagMsByGroup.getOrDefault(group, List.of()),
        ttcByGroup.getOrDefault(group, List.of()),
        riskByGroup.getOrDefault(group, List.of()),
        hotByGroup.getOrDefault(group, List.of()),
        transitionsByGroup.getOrDefault(group, List.of()),
        trends,
        overallTrend,
        stalenessByGroup.getOrDefault(group, -1L),
        groupUnderReplicated,
        groupSizeSkews,
        lag.offlinePartitions()
      ));
    }

    return new MetricsSnapshot(timestampMs, List.copyOf(groups), List.copyOf(hotByThroughput));
  }

  private static String tpKey(String topic, int partition) {
    return topic + ":" + partition;
  }

  private static <T> Map<String, List<T>> groupBy(List<T> items, Function<T, String> keyFn) {
    return items.stream().collect(Collectors.groupingBy(keyFn));
  }
}
