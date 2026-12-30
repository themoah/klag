package io.github.themoah.klag.model;

/**
 * Offset information for a topic partition, including timestamps.
 *
 * <p>{@code logEndOffset} is the true end-of-log (LATEST) offset used for lag, throughput, and
 * retention. {@code maxTimestampOffset} is the offset of the record carrying {@code logEndTimestamp}
 * (the MAX_TIMESTAMP record), used as the end anchor for time-based interpolation.
 *
 * <p>An offline partition (no leader) has replica counts but no offsets; check {@link #isOffline()}
 * before using them.
 */
public record PartitionOffsets(
  String topic,
  int partition,
  long logEndOffset,
  long logStartOffset,
  long logEndTimestamp,
  long maxTimestampOffset,
  long logStartTimestamp,
  int replicaCount,
  int inSyncReplicaCount
) {

  /** A partition without a leader: its offsets cannot be fetched, only its replica counts. */
  public static PartitionOffsets offline(
      String topic, int partition, int replicaCount, int inSyncReplicaCount) {
    return new PartitionOffsets(
      topic, partition, -1, -1, -1, -1, -1, replicaCount, inSyncReplicaCount);
  }

  public boolean isOffline() {
    return logEndOffset < 0;
  }
}
