package raftkv.sim;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.TreeMap;
import raftkv.core.Applied;
import raftkv.core.LogEntry;
import raftkv.core.Mutation;
import raftkv.core.ProposeResult;
import raftkv.core.RaftConfig;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.storage.SimStorage;

/**
 * A simulated Raft cluster: a {@link Simulator} with servers 0..n-1, each a {@link RaftSimNode}
 * whose {@link SimStorage} survives its crashes (losing unsynced writes) and whose state machine is
 * a {@link CounterStateMachine}.
 *
 * <p>Used by the Raft tests and the chaos runner. It builds and inspects the cluster and keeps each
 * server's applied history; faults come from {@link FaultInjector} or from the test.
 */
public final class RaftCluster {
  /** How often every node gets a tick, in simulated milliseconds (ADR 0003). */
  public static final long TICK_MILLIS = 10;

  private final Simulator sim;
  private final List<Integer> serverIds = new ArrayList<>();
  private final TreeMap<Integer, SimStorage> storages = new TreeMap<>();
  private final TreeMap<Integer, List<LogEntry>> appliedSinceRestart = new TreeMap<>();
  private final List<ApplyListener> applyListeners = new ArrayList<>();
  private final EnumSet<Mutation> mutations;
  private int proposals = 0;

  public RaftCluster(long seed, int size, NetworkConfig network, Trace trace) {
    this(seed, size, network, trace, EnumSet.noneOf(Mutation.class));
  }

  /** A cluster whose servers run with deliberate bugs switched on (mutation tests only). */
  public RaftCluster(
      long seed, int size, NetworkConfig network, Trace trace, EnumSet<Mutation> mutations) {
    this.sim = new Simulator(seed, network, trace, TICK_MILLIS);
    this.mutations = mutations;
    for (int id = 0; id < size; id++) {
      serverIds.add(id);
      storages.put(id, new SimStorage());
    }
    for (int id : serverIds) {
      sim.addNode(id, this::newServer);
    }
  }

  private Node newServer(int id) {
    RaftConfig config = RaftConfig.withDefaults(id, serverIds).withMutations(mutations);
    // A (re)start after a crash: unsynced writes are lost, and the state machine starts empty.
    storages.get(id).crash();
    appliedSinceRestart.put(id, new ArrayList<>());
    RaftNode raft =
        new RaftNode(config, storages.get(id), sim.random(), new CounterStateMachine(), sim.now());
    return new RaftSimNode(raft, this::recordApplied);
  }

  private void recordApplied(int nodeId, Applied applied) {
    appliedSinceRestart.get(nodeId).add(applied.entry());
    for (ApplyListener listener : applyListeners) {
      listener.onApply(nodeId, applied);
    }
  }

  public void addApplyListener(ApplyListener listener) {
    applyListeners.add(listener);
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

  /** The storage of a server (it exists whether the server is up or down). */
  public SimStorage storage(int id) {
    return storages.get(id);
  }

  /** Entries a server has applied since it last (re)started, in order. */
  public List<LogEntry> appliedSinceRestart(int id) {
    return List.copyOf(appliedSinceRestart.get(id));
  }

  /**
   * Offers a numbered command to every running server that believes it is leader, the way a client
   * that does not know the leader would. Returns how many accepted it.
   */
  public int proposeToLeaders() {
    proposals++;
    String command = "cmd-" + proposals;
    int accepted = 0;
    for (int id : serverIds) {
      if (sim.node(id) instanceof RaftSimNode node && node.raft().role() == Role.LEADER) {
        ProposeResult result = node.propose(command, sim.now());
        for (Outgoing outgoing : node.handle(result.output())) {
          sim.send(id, outgoing.to(), outgoing.message());
        }
        if (result.accepted()) {
          accepted++;
        }
      }
    }
    return accepted;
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
