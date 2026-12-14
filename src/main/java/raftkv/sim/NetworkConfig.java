package raftkv.sim;

/**
 * How badly the {@link SimNetwork} behaves.
 *
 * @param minDelayMillis smallest one-way delay of a message
 * @param maxDelayMillis largest normal one-way delay (exclusive)
 * @param dropProbability chance that a message is lost
 * @param duplicateProbability chance that a message is delivered twice
 * @param reorderProbability chance that a message gets a long extra delay, so that later messages
 *     overtake it
 */
public record NetworkConfig(
    long minDelayMillis,
    long maxDelayMillis,
    double dropProbability,
    double duplicateProbability,
    double reorderProbability) {

  public NetworkConfig {
    if (minDelayMillis < 0 || maxDelayMillis <= minDelayMillis) {
      throw new IllegalArgumentException("need 0 <= minDelay < maxDelay");
    }
  }

  /** A network that delivers everything, once, with 1 to 10 ms delay. */
  public static NetworkConfig reliable() {
    return new NetworkConfig(1, 10, 0.0, 0.0, 0.0);
  }

  public NetworkConfig withDropProbability(double p) {
    return new NetworkConfig(
        minDelayMillis, maxDelayMillis, p, duplicateProbability, reorderProbability);
  }

  public NetworkConfig withDuplicateProbability(double p) {
    return new NetworkConfig(
        minDelayMillis, maxDelayMillis, dropProbability, p, reorderProbability);
  }

  public NetworkConfig withReorderProbability(double p) {
    return new NetworkConfig(
        minDelayMillis, maxDelayMillis, dropProbability, duplicateProbability, p);
  }
}
