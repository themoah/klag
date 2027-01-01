package io.github.themoah.klag.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.themoah.klag.model.PartitionOffsets;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Runs the real AdminClient against broker states where Kafka reports a null node. The Vert.x
 * wrapper throws on those inside a Kafka callback, which leaves its future pending forever and
 * with it the in-flight guard of the collector or health monitor. Every wait is bounded, so a
 * regression shows up as a timeout.
 */
class KafkaClientServiceImplBrokerStateTest {

  private Vertx vertx;
  private FakeBroker broker;
  private KafkaClientServiceImpl service;

  @BeforeEach
  void setUp() throws Exception {
    vertx = Vertx.vertx();
    broker = new FakeBroker();
    service = new KafkaClientServiceImpl(vertx,
      KafkaClientConfig.builder().bootstrapServers(broker.bootstrapServers()).build());
  }

  @AfterEach
  void tearDown() throws Exception {
    await(service.close());
    broker.close();
    await(vertx.close());
  }

  @Test
  void leaderlessPartitionIsOfflineAndTheRestKeepTheirOffsets() throws Exception {
    broker.leaderless = Set.of(1);
    assertEquals(Map.of(0, false, 1, true), offlineByPartition());

    broker.leaderless = Set.of();
    assertEquals(Map.of(0, false, 1, false), offlineByPartition());
  }

  @Test
  void topicWithoutAnyLeaderIsEntirelyOffline() throws Exception {
    broker.leaderless = Set.of(0, 1);

    assertEquals(Map.of(0, true, 1, true), offlineByPartition());
  }

  @Test
  void describeClusterCompletesWithoutAController() throws Exception {
    broker.hasController = false;

    assertEquals(FakeBroker.CLUSTER_ID, await(service.describeCluster()));
  }

  @Test
  void resultsArriveOnTheCallersContext() throws Exception {
    Context caller = vertx.getOrCreateContext();
    CompletableFuture<Context> offsets = new CompletableFuture<>();
    CompletableFuture<Context> cluster = new CompletableFuture<>();
    caller.runOnContext(v -> {
      service.listPartitions(FakeBroker.TOPIC)
        .onComplete(ar -> offsets.complete(Vertx.currentContext()));
      service.describeCluster().onComplete(ar -> cluster.complete(Vertx.currentContext()));
    });

    assertSame(caller, offsets.get(10, TimeUnit.SECONDS));
    assertSame(caller, cluster.get(10, TimeUnit.SECONDS));
  }

  private Map<Integer, Boolean> offlineByPartition() throws Exception {
    return await(service.getLogEndOffsets(FakeBroker.TOPIC)).stream()
      .collect(Collectors.toMap(PartitionOffsets::partition, PartitionOffsets::isOffline));
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
