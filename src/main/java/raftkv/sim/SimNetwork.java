package raftkv.sim;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;

/**
 * The simulated network: decides, for each message, whether it is lost and how long it takes.
 *
 * <p>Used by the {@link Simulator} when a node sends a message and again when the message is due to
 * arrive. All choices come from the run's {@link SimRandom}, so they replay exactly.
 *
 * <p>Partitions: every node belongs to a group (group 0 by default). Two nodes can talk only if
 * they are in the same group. {@link #partition} puts the listed node sets into groups 1, 2, ...;
 * nodes not listed stay together in group 0. {@link #heal} puts everyone back in group 0.
 */
public final class SimNetwork {
  private final SimRandom random;
  private NetworkConfig config;
  private final TreeMap<Integer, Integer> groupOfNode = new TreeMap<>();

  public SimNetwork(SimRandom random, NetworkConfig config) {
    this.random = random;
    this.config = config;
  }

  public NetworkConfig config() {
    return config;
  }

  /** Changes how the network behaves from now on (messages already in flight are unaffected). */
  public void setConfig(NetworkConfig config) {
    this.config = config;
  }

  /** Splits the network: nodes can only reach nodes in the same set. */
  public void partition(List<? extends Collection<Integer>> groups) {
    groupOfNode.clear();
    int group = 1;
    for (Collection<Integer> members : groups) {
      for (int node : members) {
        groupOfNode.put(node, group);
      }
      group++;
    }
  }

  /** Removes every partition. */
  public void heal() {
    groupOfNode.clear();
  }

  /** True if no partition is in place. */
  public boolean isHealed() {
    return groupOfNode.isEmpty();
  }

  /** True if a message from {@code from} can currently reach {@code to}. */
  public boolean canReach(int from, int to) {
    return groupOfNode.getOrDefault(from, 0).intValue()
        == groupOfNode.getOrDefault(to, 0).intValue();
  }

  /** The partition groups for the trace: node id to group number (empty when healed). */
  public TreeMap<Integer, Integer> groups() {
    return new TreeMap<>(groupOfNode);
  }

  /**
   * Decides what happens to one message that can reach its destination: the list of delays after
   * which a copy arrives. Empty means the message is lost; two entries mean it is duplicated.
   */
  List<Long> decideDelays() {
    List<Long> delays = new ArrayList<>(2);
    if (random.chance(config.dropProbability())) {
      return delays;
    }
    delays.add(oneDelay());
    if (random.chance(config.duplicateProbability())) {
      delays.add(oneDelay());
    }
    return delays;
  }

  private long oneDelay() {
    long delay = random.between(config.minDelayMillis(), config.maxDelayMillis());
    if (random.chance(config.reorderProbability())) {
      // A long extra delay lets messages sent later arrive first.
      delay += random.between(config.maxDelayMillis(), 10 * config.maxDelayMillis());
    }
    return delay;
  }
}
