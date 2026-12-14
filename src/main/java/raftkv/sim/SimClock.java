package raftkv.sim;

/**
 * Simulated time, in milliseconds since the start of a run.
 *
 * <p>Owned by the {@link Simulator}: time only moves when the simulator takes the next event off
 * its queue, and it jumps straight to that event's time. Nothing in the simulated world can read
 * the real clock, which is what makes a run repeatable.
 */
public final class SimClock {
  private long nowMillis = 0;

  /** The current simulated time in milliseconds. */
  public long now() {
    return nowMillis;
  }

  /** Moves time forward to {@code timeMillis}. Time never goes backwards. */
  void advanceTo(long timeMillis) {
    if (timeMillis < nowMillis) {
      throw new IllegalStateException(
          "time cannot go backwards: now=" + nowMillis + ", requested=" + timeMillis);
    }
    nowMillis = timeMillis;
  }
}
