package raftkv.core;

/**
 * Where a {@link RaftNode} gets randomness (for election timeouts). In the simulator this is the
 * run's one seeded RNG, so elections replay exactly; the real node process passes its own.
 */
public interface RandomSource {
  /** A uniformly random long in {@code [minInclusive, maxExclusive)}. */
  long between(long minInclusive, long maxExclusive);
}
