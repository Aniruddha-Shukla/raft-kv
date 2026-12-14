package raftkv.sim;

import java.util.List;
import java.util.Random;
import raftkv.core.RandomSource;

/**
 * The one random number generator of a simulation run, created from the run's seed.
 *
 * <p>Every random choice in a run (message delays, drops, election timeouts, faults, client
 * workloads) is drawn from this object, in the order the single-threaded simulator makes them. So
 * the same seed gives the same sequence of choices and the same run, byte for byte. {@link
 * java.util.Random} is used because its algorithm is fixed by the Java specification, so a seed
 * means the same thing on every JVM.
 */
public final class SimRandom implements RandomSource {
  private final long seed;
  private final Random random;

  public SimRandom(long seed) {
    this.seed = seed;
    this.random = new Random(seed);
  }

  /** The seed this generator was created from. */
  public long seed() {
    return seed;
  }

  /**
   * Returns true with the given probability. Always draws one number, even for 0 or 1, so the
   * sequence of draws does not depend on the probability values.
   */
  public boolean chance(double probability) {
    return random.nextDouble() < probability;
  }

  /** A uniformly random long in {@code [minInclusive, maxExclusive)}. */
  @Override
  public long between(long minInclusive, long maxExclusive) {
    if (maxExclusive <= minInclusive) {
      throw new IllegalArgumentException(
          "empty range [" + minInclusive + ", " + maxExclusive + ")");
    }
    return minInclusive + random.nextLong(maxExclusive - minInclusive);
  }

  /** A uniformly random int in {@code [0, bound)}. */
  public int nextInt(int bound) {
    return random.nextInt(bound);
  }

  /** A uniformly random double in {@code [0, 1)}. */
  public double nextDouble() {
    return random.nextDouble();
  }

  /** A uniformly random element of a non-empty list. */
  public <T> T pick(List<T> items) {
    return items.get(random.nextInt(items.size()));
  }
}
