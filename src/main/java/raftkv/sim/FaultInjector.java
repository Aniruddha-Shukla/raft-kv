package raftkv.sim;

import java.util.ArrayList;
import java.util.List;

/**
 * Injects random crashes, restarts and partitions into a simulation, using the run's own RNG so
 * that the faults replay exactly with the seed.
 *
 * <p>Used by the chaos tests and the chaos runner. After {@code untilMillis} it stops injecting,
 * heals the network and restarts every crashed node, so tests can check that the cluster recovers.
 */
public final class FaultInjector {

  /**
   * How often and how hard to hit the cluster.
   *
   * @param minGapMillis shortest time between two fault decisions
   * @param maxGapMillis longest time between two fault decisions
   * @param crashProbability chance that a decision crashes a node
   * @param partitionProbability chance that a decision partitions the network
   * @param minDowntimeMillis shortest time a crashed node stays down
   * @param maxDowntimeMillis longest time a crashed node stays down
   * @param minPartitionMillis shortest time a partition lasts
   * @param maxPartitionMillis longest time a partition lasts
   * @param maxNodesDown never crash a node when this many are already down
   */
  public record Settings(
      long minGapMillis,
      long maxGapMillis,
      double crashProbability,
      double partitionProbability,
      long minDowntimeMillis,
      long maxDowntimeMillis,
      long minPartitionMillis,
      long maxPartitionMillis,
      int maxNodesDown) {

    /** Frequent faults: a decision every 50 to 500 ms. */
    public static Settings aggressive(int clusterSize) {
      return new Settings(50, 500, 0.3, 0.3, 10, 1_000, 50, 2_000, clusterSize);
    }
  }

  private final Simulator sim;
  private final List<Integer> crashable;
  private final Settings settings;
  private long stopAt;
  private int partitionGeneration = 0;
  private int crashes = 0;
  private int partitions = 0;

  /**
   * @param crashable the nodes that may be crashed (servers); every node may be partitioned
   */
  public FaultInjector(Simulator sim, List<Integer> crashable, Settings settings) {
    this.sim = sim;
    this.crashable = List.copyOf(crashable);
    this.settings = settings;
  }

  /** Injects faults until {@code untilMillis} (absolute simulated time), then lets things heal. */
  public void start(long untilMillis) {
    this.stopAt = untilMillis;
    scheduleNextDecision();
    sim.schedule(untilMillis - sim.now(), "faults end: heal and restart all", this::healEverything);
  }

  private void scheduleNextDecision() {
    long gap = sim.random().between(settings.minGapMillis(), settings.maxGapMillis() + 1);
    if (sim.now() + gap >= stopAt) {
      return;
    }
    sim.schedule(gap, "fault decision", this::decide);
  }

  private void decide() {
    double roll = sim.random().nextDouble();
    if (roll < settings.crashProbability()) {
      crashSomeone();
    } else if (roll < settings.crashProbability() + settings.partitionProbability()) {
      partitionRandomly();
    }
    scheduleNextDecision();
  }

  private void crashSomeone() {
    List<Integer> up = new ArrayList<>();
    for (int id : crashable) {
      if (sim.isUp(id)) {
        up.add(id);
      }
    }
    if (up.isEmpty() || crashable.size() - up.size() >= settings.maxNodesDown()) {
      return;
    }
    int victim = sim.random().pick(up);
    sim.crash(victim);
    crashes++;
    long downtime =
        sim.random().between(settings.minDowntimeMillis(), settings.maxDowntimeMillis() + 1);
    sim.schedule(downtime, "restart " + victim, () -> sim.restart(victim));
  }

  private void partitionRandomly() {
    // Each node goes to side A or side B at random; one side may end up empty (no partition).
    List<Integer> sideA = new ArrayList<>();
    List<Integer> sideB = new ArrayList<>();
    for (int id : sim.nodeIds()) {
      if (sim.random().chance(0.5)) {
        sideA.add(id);
      } else {
        sideB.add(id);
      }
    }
    sim.network().partition(List.of(sideA, sideB));
    partitions++;
    sim.note("partition " + sideA + " | " + sideB);
    partitionGeneration++;
    int generation = partitionGeneration;
    long duration =
        sim.random().between(settings.minPartitionMillis(), settings.maxPartitionMillis() + 1);
    sim.schedule(
        duration,
        "heal",
        () -> {
          if (generation == partitionGeneration) { // a newer partition replaced this one
            sim.network().heal();
            sim.note("heal");
          }
        });
  }

  /** How many crashes were injected so far. */
  public int crashes() {
    return crashes;
  }

  /** How many partitions were injected so far. */
  public int partitions() {
    return partitions;
  }

  private void healEverything() {
    partitionGeneration++;
    sim.network().heal();
    sim.note("heal");
    for (int id : crashable) {
      sim.restart(id);
    }
  }
}
