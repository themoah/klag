package io.github.themoah.klag.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.themoah.klag.model.CommitStaleness;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The reporter behind a registry carrying the StatsD tag-value filter, which rewrites
 * delimiters in tag values. Group identity must survive that rewrite.
 */
class MicrometerReporterStatsdTagsTest {

  private static final String STALENESS = "klag.consumer.commit.staleness_seconds";

  private static SimpleMeterRegistry statsdLikeRegistry() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    registry.config().meterFilter(MicrometerConfig.STATSD_TAG_VALUE_SANITIZER);
    return registry;
  }

  private static double stalenessOf(SimpleMeterRegistry registry, String exportedGroup) {
    Gauge gauge = registry.find(STALENESS).tag("consumer_group", exportedGroup).gauge();
    assertNotNull(gauge, "no gauge exported for " + exportedGroup);
    return gauge.value();
  }

  @Test
  void groupsDifferingOnlyInADelimiterKeepSeparateGauges() {
    SimpleMeterRegistry registry = statsdLikeRegistry();
    MicrometerReporter reporter = new MicrometerReporter(registry);

    Set<String> both = new HashSet<>();
    reporter.reportCommitStaleness(List.of(
      new CommitStaleness("pay,prod", "orders", 1, 10),
      new CommitStaleness("pay_prod", "orders", 100, 10)), both);
    reporter.cleanupStaleGauges(both);

    assertEquals(2, registry.find(STALENESS).gauges().size());
    assertEquals(1, stalenessOf(registry, "pay%2Cprod"));
    assertEquals(100, stalenessOf(registry, "pay_prod"));

    // Retiring one group must leave the other exported.
    for (int cycle = 0; cycle < 2; cycle++) {
      Set<String> onlyUnderscore = new HashSet<>();
      reporter.reportCommitStaleness(
        List.of(new CommitStaleness("pay_prod", "orders", 100, 10)), onlyUnderscore);
      reporter.cleanupStaleGauges(onlyUnderscore);
    }
    assertEquals(1, registry.find(STALENESS).gauges().size());
    assertEquals(100, stalenessOf(registry, "pay_prod"));
  }

  @Test
  void failedGroupWithDelimiterInNameIsHeld() {
    SimpleMeterRegistry registry = statsdLikeRegistry();
    MicrometerReporter reporter = new MicrometerReporter(registry);

    Set<String> first = new HashSet<>();
    reporter.reportCommitStaleness(
      List.of(new CommitStaleness("x,env:prod", "orders", 7, 10)), first);
    reporter.cleanupStaleGauges(first);

    for (int cycle = 0; cycle < 2; cycle++) {
      Set<String> failed = new HashSet<>();
      reporter.holdGauges(Set.of("x,env:prod"), Set.of(), failed);
      assertTrue(!failed.isEmpty(), "the failed group's gauge was not held");
      reporter.cleanupStaleGauges(failed);
    }
    assertEquals(7, stalenessOf(registry, "x%2Cenv:prod"));
  }
}
