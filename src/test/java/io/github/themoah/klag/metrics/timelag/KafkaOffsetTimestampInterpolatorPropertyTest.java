package io.github.themoah.klag.metrics.timelag;

import static dev.hegel.Generators.longs;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hegel.HegelTest;
import dev.hegel.TestCase;
import io.github.themoah.klag.model.ConsumerGroupLag.PartitionLag;

/** Interpolated committed-message time over any valid partition shape. */
class KafkaOffsetTimestampInterpolatorPropertyTest {

  // Year ~9999 in epoch ms: keeps timestamps realistic while offsets span the full long range.
  private static final long MAX_TS = 253_402_300_799_000L;

  @HegelTest
  void interpolationStaysInBoundsAndIsMonotonic(TestCase tc) {
    long logStart = tc.draw(longs().min(0).max(Long.MAX_VALUE / 4), "logStart");
    long maxTsOffset = logStart + tc.draw(longs().min(1).max(Long.MAX_VALUE / 4), "anchorSpan");
    long logEnd = maxTsOffset + tc.draw(longs().min(0).max(Long.MAX_VALUE / 4), "tailSpan");
    long t1 = tc.draw(longs().min(1).max(MAX_TS), "logStartTimestamp");
    long t2 = tc.draw(longs().min(t1).max(MAX_TS), "logEndTimestamp");
    long c1 = tc.draw(longs().min(logStart).max(logEnd), "committed");
    long c2 = tc.draw(longs().min(c1).max(logEnd), "laterCommitted");
    long now = tc.draw(longs().min(0).max(MAX_TS), "now");

    PartitionLag p1 = partition(logStart, maxTsOffset, logEnd, t1, t2, c1);
    PartitionLag p2 = partition(logStart, maxTsOffset, logEnd, t1, t2, c2);

    long ts1 = KafkaOffsetTimestampInterpolator.interpolateCommittedTimestamp(p1).orElseThrow();
    long ts2 = KafkaOffsetTimestampInterpolator.interpolateCommittedTimestamp(p2).orElseThrow();
    assertTrue(t1 <= ts1 && ts1 <= t2, "timestamp " + ts1 + " outside [" + t1 + ", " + t2 + "]");
    assertTrue(ts1 <= ts2, "later offset got earlier timestamp: " + ts1 + " > " + ts2);

    long lag1 = KafkaOffsetTimestampInterpolator.estimateLagMs(p1, now).orElseThrow();
    long lag2 = KafkaOffsetTimestampInterpolator.estimateLagMs(p2, now).orElseThrow();
    assertTrue(lag1 >= 0, "negative lag ms " + lag1);
    assertTrue(lag2 <= lag1, "consumer moved ahead but lag ms grew: " + lag1 + " -> " + lag2);
  }

  private static PartitionLag partition(
      long logStart, long maxTsOffset, long logEnd, long t1, long t2, long committed) {
    return new PartitionLag("t", 0, logEnd, logStart, t2, maxTsOffset, t1, committed, logEnd - committed);
  }
}
