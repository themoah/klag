package io.github.themoah.klag.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.themoah.klag.model.PartitionInfo;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * One offline partition must not fail the batched offset fetch for everything else.
 */
class KafkaClientServiceImplOfflinePartitionsTest {

  private static PartitionInfo partition(String topic, int partition, int leader) {
    return new PartitionInfo(topic, partition, leader, List.of(1, 2), List.of(1));
  }

  @Test
  void offlinePartitionsAreDroppedBeforeListOffsets() {
    Map<String, List<PartitionInfo>> online = KafkaClientServiceImpl.withoutOfflinePartitions(Map.of(
      "orders", List.of(partition("orders", 0, 1), partition("orders", 1, -1)),
      "dead", List.of(partition("dead", 0, -1))));

    assertEquals(List.of(0), online.get("orders").stream().map(PartitionInfo::partition).toList());
    assertTrue(online.get("dead").isEmpty(), "topic kept, with no partitions to query");
  }
}
