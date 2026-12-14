package raftkv.sim;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.TreeMap;
import raftkv.core.Applied;
import raftkv.core.Mutation;
import raftkv.core.RaftConfig;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.kv.History;
import raftkv.kv.KvServer;
import raftkv.kv.KvStateMachine;
import raftkv.storage.SimStorage;

/**
 * A simulated key-value cluster: servers 0..n-1 (each a {@link KvSimNode} with {@link SimStorage}
 * that survives crashes) and clients numbered from {@link #FIRST_CLIENT_ID} (each a {@link
 * SimKvClient}), all sharing one {@link History}.
 *
 * <p>Used by the key-value tests and the chaos runner. Servers can be crashed; clients cannot (a
 * client crash is just a client that stops), but they can be partitioned like any node.
 */
public final class KvCluster {
  public static final long TICK_MILLIS = RaftCluster.TICK_MILLIS;
  public static final int FIRST_CLIENT_ID = 100;

  /**
   * Deliberate bugs for mutation tests; {@code none()} outside tests.
   *
   * @param raft bugs in the Raft core
   * @param detectDuplicates false switches off the session table's duplicate detection
   * @param sessionsInSnapshot false leaves the session table out of snapshots
   */
  public record Bugs(EnumSet<Mutation> raft, boolean detectDuplicates, boolean sessionsInSnapshot) {
    public static Bugs none() {
      return new Bugs(EnumSet.noneOf(Mutation.class), true, true);
    }

    /** Only Raft mutations. */
    public static Bugs raft(Mutation mutation) {
      return new Bugs(EnumSet.of(mutation), true, true);
    }

    /**
     * The bugs for a mutation name used on the command line: {@code none}, {@code no-dedup}, {@code
     * snapshot-without-sessions}, {@code local-reads}, {@code commit-old-terms} or {@code
     * forget-vote}.
     */
    public static Bugs named(String name) {
      return switch (name) {
        case "none" -> none();
        case "no-dedup" -> noDuplicateDetection();
        case "snapshot-without-sessions" -> new Bugs(EnumSet.noneOf(Mutation.class), true, false);
        case "local-reads" -> raft(Mutation.SERVE_READS_LOCALLY);
        case "commit-old-terms" -> raft(Mutation.COMMIT_ENTRIES_FROM_PREVIOUS_TERMS);
        case "forget-vote" -> raft(Mutation.SKIP_PERSISTING_VOTED_FOR);
        default -> throw new IllegalArgumentException("unknown mutation: " + name);
      };
    }

    /** The state machine forgets client sessions and applies every copy of a request. */
    public static Bugs noDuplicateDetection() {
      return new Bugs(EnumSet.noneOf(Mutation.class), false, true);
    }
  }

  private final Simulator sim;
  private final Bugs bugs;
  private final long snapshotEvery;
  private final List<Integer> serverIds = new ArrayList<>();
  private final List<Integer> clientIds = new ArrayList<>();
  private final TreeMap<Integer, SimStorage> storages = new TreeMap<>();
  private final List<ApplyListener> applyListeners = new ArrayList<>();
  private final History history = new History();

  public KvCluster(
      long seed,
      int servers,
      int clients,
      NetworkConfig network,
      Trace trace,
      SimKvClient.Settings clientSettings,
      Bugs bugs) {
    this(seed, servers, clients, network, trace, clientSettings, bugs, 0);
  }

  /**
   * @param snapshotEvery each server takes a snapshot every this many applied entries (0 = never)
   */
  public KvCluster(
      long seed,
      int servers,
      int clients,
      NetworkConfig network,
      Trace trace,
      SimKvClient.Settings clientSettings,
      Bugs bugs,
      long snapshotEvery) {
    this.sim = new Simulator(seed, network, trace, TICK_MILLIS);
    this.bugs = bugs;
    this.snapshotEvery = snapshotEvery;
    for (int id = 0; id < servers; id++) {
      serverIds.add(id);
      storages.put(id, new SimStorage());
    }
    for (int id : serverIds) {
      sim.addNode(id, this::newServer);
    }
    for (int i = 0; i < clients; i++) {
      int id = FIRST_CLIENT_ID + i;
      clientIds.add(id);
      sim.addNode(
          id,
          nodeId ->
              new SimKvClient(nodeId, serverIds, sim.random(), history, trace, clientSettings));
    }
  }

  private Node newServer(int id) {
    storages.get(id).crash(); // a (re)start: unsynced writes are lost
    RaftConfig config =
        RaftConfig.withDefaults(id, serverIds)
            .withMutations(bugs.raft())
            .withSnapshotEvery(snapshotEvery);
    KvServer server =
        new KvServer(
            config,
            storages.get(id),
            sim.random(),
            new KvStateMachine(bugs.detectDuplicates(), bugs.sessionsInSnapshot()),
            applied -> reportApplied(id, applied),
            sim.now());
    return new KvSimNode(server);
  }

  private void reportApplied(int id, Applied applied) {
    for (ApplyListener listener : applyListeners) {
      listener.onApply(id, applied);
    }
  }

  /** The storage of server {@code id} (it outlives the server's crashes). */
  public SimStorage storage(int id) {
    return storages.get(id);
  }

  public void addApplyListener(ApplyListener listener) {
    applyListeners.add(listener);
  }

  public Simulator sim() {
    return sim;
  }

  public History history() {
    return history;
  }

  public List<Integer> serverIds() {
    return List.copyOf(serverIds);
  }

  public List<Integer> clientIds() {
    return List.copyOf(clientIds);
  }

  /** The key-value server with this id, or null if it is crashed. */
  public KvServer server(int id) {
    Node node = sim.node(id);
    return node == null ? null : ((KvSimNode) node).server();
  }

  /** The Raft state of a running server, or null if it is crashed. */
  public RaftNode raft(int id) {
    KvServer server = server(id);
    return server == null ? null : server.raft();
  }

  public SimKvClient client(int id) {
    return (SimKvClient) sim.node(id);
  }

  /** The id of the stable leader, or {@code fallback} if there is none. */
  public int stableLeaderIdOr(int fallback) {
    RaftNode leader = stableLeader();
    return leader == null ? fallback : leader.id();
  }

  /** The leader of the highest term among running servers, if one claims it; else null. */
  public RaftNode stableLeader() {
    long highestTerm = -1;
    for (int id : serverIds) {
      RaftNode raft = raft(id);
      if (raft != null) {
        highestTerm = Math.max(highestTerm, raft.currentTerm());
      }
    }
    for (int id : serverIds) {
      RaftNode raft = raft(id);
      if (raft != null && raft.role() == Role.LEADER && raft.currentTerm() == highestTerm) {
        return raft;
      }
    }
    return null;
  }
}
