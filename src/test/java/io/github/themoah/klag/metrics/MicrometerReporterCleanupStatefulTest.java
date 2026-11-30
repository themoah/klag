package io.github.themoah.klag.metrics;

import static dev.hegel.Generators.sampledFrom;
import static dev.hegel.Generators.sets;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hegel.HegelTest;
import dev.hegel.Invariant;
import dev.hegel.Rule;
import dev.hegel.Stateful;
import dev.hegel.TestCase;
import io.github.themoah.klag.model.UnderReplicatedPartition;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Two-phase stale-gauge cleanup against a model, over random sequences of full and partial
 * cycles: a series reported or held in a cycle survives it, and a series retires exactly on
 * its second consecutive cleanup without being reported or held.
 */
class MicrometerReporterCleanupStatefulTest {

  private static final List<String> TOPICS = List.of("a", "b", "c");
  private static final List<String> SERIES = TOPICS.stream()
    .flatMap(t -> java.util.stream.IntStream.range(0, 3).mapToObj(p -> t + "/" + p))
    .toList();

  @HegelTest
  void cleanupMatchesModel(TestCase tc) {
    Stateful.run(new Machine(), tc);
  }

  static final class Machine {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerReporter reporter = new MicrometerReporter(registry);
    /** Registered series -> consecutive cleanups without being reported or held. */
    private final Map<String, Integer> missStreak = new HashMap<>();

    @Rule
    public void cycle(TestCase tc) {
      Set<String> reported = tc.draw(sets(sampledFrom(SERIES)), "reported");
      // Non-empty = partial cycle: series of these topics are held (failed-group path).
      Set<String> heldTopics = tc.draw(sets(sampledFrom(TOPICS)), "heldTopics");

      List<UnderReplicatedPartition> partitions = new ArrayList<>();
      for (String s : reported) {
        String[] tp = s.split("/");
        partitions.add(new UnderReplicatedPartition(tp[0], Integer.parseInt(tp[1]), 3, 2));
      }
      Set<String> active = new HashSet<>();
      reporter.reportUnderReplicatedPartitions(partitions, active);
      reporter.holdGauges(Set.of(), heldTopics, active);
      reporter.cleanupStaleGauges(active);

      reported.forEach(s -> missStreak.put(s, 0));
      missStreak.replaceAll((s, streak) ->
        reported.contains(s) || heldTopics.contains(s.split("/")[0]) ? 0 : streak + 1);
      missStreak.values().removeIf(streak -> streak >= 2);
    }

    @Invariant
    public void registryMatchesModel(TestCase tc) {
      Set<String> live = registry.find("klag.partition.under_replicated").gauges().stream()
        .map(g -> g.getId().getTag("topic") + "/" + g.getId().getTag("partition"))
        .collect(Collectors.toSet());
      assertEquals(missStreak.keySet(), live);
    }
  }
}
