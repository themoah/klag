package io.github.themoah.klag.kafka;

import static dev.hegel.Generators.integers;
import static dev.hegel.Generators.lists;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hegel.HegelTest;
import dev.hegel.TestCase;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Properties of greedy bin-packing for any item set, weight mix and chunk count. */
class ChunkProcessorPropertyTest {

  @HegelTest
  void chunksPartitionItemsWithinGreedyBound(TestCase tc) {
    // Zero included: a group with no committed offsets caches a partition count of 0.
    List<Integer> weights = tc.draw(lists(integers().min(0).max(10_000)).maxSize(60), "weights");
    int chunkCount = tc.draw(integers().min(1).max(20), "chunkCount");

    Map<String, Integer> weightOf = new HashMap<>();
    for (int i = 0; i < weights.size(); i++) {
      weightOf.put("item-" + i, weights.get(i));
    }

    List<List<String>> chunks =
      ChunkProcessor.balanceIntoChunks(weightOf.keySet(), chunkCount, weightOf::get);

    assertEquals(Math.min(chunkCount, weightOf.size()), chunks.size(), "chunk count");

    List<String> flattened = new ArrayList<>();
    chunks.forEach(flattened::addAll);
    List<String> expected = new ArrayList<>(weightOf.keySet());
    flattened.sort(Comparator.naturalOrder());
    expected.sort(Comparator.naturalOrder());
    assertEquals(expected, flattened, "every item in exactly one chunk");

    if (chunks.isEmpty()) {
      return;
    }
    // Bound is over effective weights: balanceIntoChunks floors each at 1.
    long total = weights.stream().mapToLong(w -> Math.max(1, w)).sum();
    long maxItem = weights.stream().mapToLong(w -> Math.max(1, w)).max().orElse(0);
    long k = chunks.size();
    for (List<String> chunk : chunks) {
      assertFalse(chunk.isEmpty(), "no empty chunk");
      long load = chunk.stream().mapToLong(item -> Math.max(1, weightOf.get(item))).sum();
      // List-scheduling bound: heaviest chunk <= average + largest item.
      assertTrue(load * k <= total + k * maxItem, "chunk load " + load + " exceeds greedy bound");
    }
  }
}
