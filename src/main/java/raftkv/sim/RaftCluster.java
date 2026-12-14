package raftkv.sim;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import raftkv.core.RaftConfig;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.storage.MemoryStorage;

/**
 * A simulated Raft cluster: a {@link Simulator} with servers 0..n-1, each a {@link RaftSimNode}
 * whose storage survives its crashes.
 *
 * <p>Used by the Raft tests and the chaos runner. It only builds and inspects the cluster; faults
 * come from {@link FaultInjector} or from the test itself.
 */
public final class RaftCluster {
  /** How often every node gets a tick, in simulated milliseconds (ADR 0003). */
  public static final long TICK_MILLIS = 10;

  private final Simulator sim;
  private final List<Integer> serverIds = new ArrayList<>();
  private final TreeMap<Integer, MemoryStorage> storages = new TreeMap<>();

  public RaftCluster(long seed, int size, NetworkConfig network, Trace trace) {
    this.sim = new Simulator(seed, network, trace, TICK_MILLIS);
    for (int id = 0; id < size; id++) {
      serverIds.add(id);
      storages.put(id, new MemoryStorage());
    }
    for (int id : serverIds) {
      sim.addNode(id, this::newServer);
    }
  }

  private Node newServer(int id) {
    RaftConfig config = RaftConfig.withDefaults(id, serverIds);
    return new RaftSimNode(new RaftNode(config, storages.get(id), sim.random(), sim.now()));
  }

  public Simulator sim() {
    return sim;
  }

  public List<Integer> serverIds() {
    return List.copyOf(serverIds);
  }

  /** The Raft state of a running server, or null if it is crashed. */
  public RaftNode raft(int id) {
    Node node = sim.node(id);
    return node == null ? null : ((RaftSimNode) node).raft();
  }

  /** Running servers that currently believe they are leader (in any term). */
  public List<RaftNode> leaders() {
    List<RaftNode> leaders = new ArrayList<>();
    for (int id : serverIds) {
      RaftNode raft = raft(id);
      if (raft != null && raft.role() == Role.LEADER) {
        leaders.add(raft);
      }
    }
    return leaders;
  }

  /**
   * The one leader that every running, connected server agrees on, or null. "Agrees" means: it is
   * leader in the highest term among running servers and no other server claims that term.
   */
  public RaftNode stableLeader() {
    long highestTerm = -1;
    for (int id : serverIds) {
      RaftNode raft = raft(id);
      if (raft != null) {
        highestTerm = Math.max(highestTerm, raft.currentTerm());
      }
    }
    RaftNode found = null;
    for (RaftNode leader : leaders()) {
      if (leader.currentTerm() == highestTerm) {
        found = leader;
      }
    }
    return found;
  }
}
