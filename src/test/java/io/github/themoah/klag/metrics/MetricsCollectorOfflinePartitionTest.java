package io.github.themoah.klag.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.themoah.klag.kafka.ChunkConfig;
import io.github.themoah.klag.kafka.KafkaClientService;
import io.github.themoah.klag.mcp.Diagnoser;
import io.github.themoah.klag.mcp.Diagnoser.Diagnosis;
import io.github.themoah.klag.mcp.Diagnoser.Severity;
import io.github.themoah.klag.metrics.hotpartition.HotPartitionConfig;
import io.github.themoah.klag.metrics.snapshot.SnapshotStore;
import io.github.themoah.klag.metrics.timelag.TimeLagConfig;
import io.github.themoah.klag.metrics.velocity.LagVelocityTracker;
import io.github.themoah.klag.model.ConsumerGroupOffsets;
import io.github.themoah.klag.model.ConsumerGroupOffsets.TopicPartitionKey;
import io.github.themoah.klag.model.ConsumerGroupState;
import io.github.themoah.klag.model.ConsumerGroupState.State;
import io.github.themoah.klag.model.PartitionInfo;
import io.github.themoah.klag.model.PartitionOffsets;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A partition losing or regaining its leader is not consumer progress: it must not restart the
 * commit-staleness clock or show up as lag velocity.
 *
 * <p>The fake returns offline partitions without offsets, as the real client does, while the
 * group coordinator keeps serving their committed offsets. Its futures are already completed, so
 * every cycle finishes synchronously.
 */
class MetricsCollectorOfflinePartitionTest {

  private static final long LOG_END = 1000;

  private final Vertx vertx = Vertx.vertx();
  private final FakeKafka kafka = new FakeKafka();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LagVelocityTracker velocity = new LagVelocityTracker();
  private final MetricsCollector collector = new MetricsCollector(vertx, kafka,
    new MicrometerReporter(registry), 60_000, "*", "", velocity,
    new HotPartitionConfig(false, 2.0, 3, 3, 20),
    new TimeLagConfig(false, 100, 60, 180_000),
    new ChunkConfig(1, 0));

  @AfterEach
  void close() {
    vertx.close();
  }

  @Test
  void leaderLossAndRecoveryKeepStalenessOfStuckConsumer() throws Exception {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    cycle();
    Thread.sleep(1100);

    kafka.offline = Set.of(1);
    cycle();
    assertTrue(staleness() >= 1, "leader loss must not look like a commit");

    kafka.offline = Set.of();
    cycle();
    assertTrue(staleness() >= 1, "leader recovery must not look like a commit");
  }

  @Test
  void stalenessSurvivesWhenOnlyTheOfflinePartitionHasLag() throws Exception {
    kafka.committed = Map.of(0, LOG_END, 1, 100L);
    cycle();
    Thread.sleep(1100);

    kafka.offline = Set.of(1);
    cycle();
    cycle();
    kafka.offline = Set.of();
    cycle();
    assertTrue(staleness() >= 1, "the baseline must outlive the outage");
  }

  @Test
  void stalenessSurvivesWhenEveryPartitionIsOffline() throws Exception {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    cycle();
    Thread.sleep(1100);

    kafka.offline = Set.of(0, 1);
    cycle();
    cycle();
    kafka.offline = Set.of();
    cycle();
    assertTrue(staleness() >= 1, "the baseline must outlive the outage");
  }

  @Test
  void commitDuringOutageStillResetsStaleness() throws Exception {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    cycle();
    Thread.sleep(1100);

    kafka.offline = Set.of(1);
    kafka.committed = Map.of(0, 150L, 1, 100L);
    cycle();
    assertEquals(0, staleness());
  }

  @Test
  void leaderLossAndRecoveryAreNotLagVelocity() throws Exception {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    for (int i = 0; i < 3; i++) {
      cycle();
      Thread.sleep(5);
    }
    assertVelocityIsZeroOrUnknown();

    kafka.offline = Set.of(1);
    for (int i = 0; i < 4; i++) {
      cycle();
      assertVelocityIsZeroOrUnknown();
      Thread.sleep(5);
    }
    assertEquals(1, velocity.calculateVelocities().size(), "velocity resumes while offline");

    kafka.offline = Set.of();
    for (int i = 0; i < 4; i++) {
      cycle();
      assertVelocityIsZeroOrUnknown();
      Thread.sleep(5);
    }
    assertEquals(1, velocity.calculateVelocities().size(), "velocity resumes after recovery");
  }

  @Test
  void partitionCountIncludesOfflinePartitions() {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    cycle();
    assertEquals(2, partitionCount());

    kafka.offline = Set.of(1);
    cycle();
    assertEquals(2, partitionCount(), "the highest partition is offline, not gone");

    kafka.offline = Set.of(0, 1);
    for (int i = 0; i < 3; i++) {
      cycle();
    }
    assertEquals(2, partitionCount(), "the topic outlives stale-gauge cleanup while offline");
  }

  @Test
  void failedGroupHoldsThePartitionCountOfItsOfflineTopic() {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    kafka.offline = Set.of(0, 1);
    cycle();

    kafka.failOffsets = true;
    for (int i = 0; i < 3; i++) {
      cycle();
    }
    assertEquals(2, partitionCount());
  }

  @Test
  void offlinePartitionsStillReportMissingReplicas() {
    kafka.committed = Map.of(0, 100L, 1, 100L);
    kafka.offline = Set.of(0, 1);
    cycle();

    assertEquals(2, registry.find("klag.partition.under_replicated").gauges().size());
  }

  @Test
  void diagnoseReportsOfflinePartitionsUntilTheyRecover() {
    kafka.committed = Map.of(0, LOG_END, 1, LOG_END);
    kafka.offline = Set.of(0, 1);
    Diagnosis offline = diagnoseAfterCycle();
    assertEquals(Severity.CRITICAL, offline.overall());
    assertEquals(1, offline.findings().size(), "one finding per topic, not per partition");
    assertTrue(offline.findings().get(0).title().contains("Offline"), offline::toString);

    kafka.offline = Set.of(1);
    assertEquals(Severity.CRITICAL, diagnoseAfterCycle().overall());

    kafka.offline = Set.of();
    assertEquals(Severity.OK, diagnoseAfterCycle().overall());
  }

  @Test
  void committedOffsetOfAPartitionThatNoLongerExistsIsNotOffline() {
    kafka.committed = Map.of(0, LOG_END, 7, LOG_END);
    kafka.missing = Set.of(7);

    assertEquals(Severity.OK, diagnoseAfterCycle().overall());
    assertEquals(1, partitionCount());
  }

  private Diagnosis diagnoseAfterCycle() {
    SnapshotStore store = new SnapshotStore();
    collector.setSnapshotStore(store);
    cycle();
    return Diagnoser.diagnose(store.latest().orElseThrow().group("g").orElseThrow());
  }

  private double partitionCount() {
    Gauge gauge = registry.find("klag.topic.partitions").gauge();
    assertNotNull(gauge, "partition count must be reported");
    return gauge.value();
  }

  private void assertVelocityIsZeroOrUnknown() {
    velocity.calculateVelocities().forEach(v ->
      assertEquals(0.0, v.velocity(), 1e-6, "nothing was produced or consumed"));
  }

  private void cycle() {
    Future<Void> cycle = collector.collectOnce();
    assertTrue(cycle.succeeded(), () -> "cycle failed: " + cycle.cause());
  }

  private double staleness() {
    Gauge gauge = registry.find("klag.consumer.commit.staleness_seconds").gauge();
    assertNotNull(gauge, "staleness must be reported while lag > 0");
    return gauge.value();
  }

  private static class FakeKafka implements KafkaClientService {
    Map<Integer, Long> committed = Map.of();
    Set<Integer> offline = Set.of();
    Set<Integer> missing = Set.of();
    boolean failOffsets;

    @Override public Future<Set<String>> listConsumerGroups() {
      return Future.succeededFuture(Set.of("g"));
    }

    @Override public Future<ConsumerGroupOffsets> getConsumerGroupOffsets(String groupId) {
      if (failOffsets) {
        return Future.failedFuture("coordinator down");
      }
      Map<TopicPartitionKey, Long> offsets = new HashMap<>();
      committed.forEach((p, offset) -> offsets.put(new TopicPartitionKey("t", p), offset));
      return Future.succeededFuture(new ConsumerGroupOffsets(groupId, offsets));
    }

    @Override public Future<List<PartitionOffsets>> getLogEndOffsets(String topic) {
      List<PartitionOffsets> partitions = new ArrayList<>();
      for (int p : committed.keySet()) {
        if (!missing.contains(p)) {
          partitions.add(offline.contains(p)
            ? PartitionOffsets.offline(topic, p, 3, 1)
            : new PartitionOffsets(topic, p, LOG_END, 0, 0, LOG_END, 0, 3, 3));
        }
      }
      return Future.succeededFuture(partitions);
    }

    @Override public Future<Map<String, ConsumerGroupState>> describeConsumerGroups(Set<String> ids) {
      return Future.succeededFuture(Map.of("g", new ConsumerGroupState("g", State.STABLE)));
    }

    @Override public Future<Set<String>> listTopics() { return Future.succeededFuture(Set.of("t")); }
    @Override public Future<List<PartitionInfo>> listPartitions(String topic) { return Future.succeededFuture(List.of()); }
    @Override public Future<String> describeCluster() { return Future.succeededFuture("cluster"); }
    @Override public Future<Map<String, Long>> getTopicRetentionMs(Set<String> topics) { return Future.succeededFuture(Map.of()); }
    @Override public Future<Void> close() { return Future.succeededFuture(); }
  }
}
