package raftkv.core;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Static settings of one Raft server: who it is, who is in the cluster, its timing (ADR 0003) and
 * how much it sends at once.
 *
 * @param nodeId this server's id
 * @param clusterIds every server in the cluster, including this one
 * @param electionTimeoutMinMillis smallest randomized election timeout
 * @param electionTimeoutMaxMillis largest randomized election timeout (exclusive)
 * @param heartbeatIntervalMillis how often a leader sends AppendEntries when idle
 * @param maxEntriesPerAppend most log entries in one AppendEntries message
 * @param snapshotEveryEntries take a snapshot once this many applied entries are not yet in one
 *     (ADR 0010); 0 means never
 * @param mutations deliberate bugs for mutation tests; always empty outside tests
 */
public record RaftConfig(
    int nodeId,
    List<Integer> clusterIds,
    long electionTimeoutMinMillis,
    long electionTimeoutMaxMillis,
    long heartbeatIntervalMillis,
    int maxEntriesPerAppend,
    long snapshotEveryEntries,
    EnumSet<Mutation> mutations) {

  public static final long DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS = 150;
  public static final long DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS = 300;
  public static final long DEFAULT_HEARTBEAT_INTERVAL_MILLIS = 50;
  public static final int DEFAULT_MAX_ENTRIES_PER_APPEND = 64;

  public RaftConfig {
    clusterIds = List.copyOf(clusterIds);
    mutations = EnumSet.copyOf(mutations);
    if (!clusterIds.contains(nodeId)) {
      throw new IllegalArgumentException("node " + nodeId + " is not in the cluster " + clusterIds);
    }
    if (heartbeatIntervalMillis >= electionTimeoutMinMillis) {
      throw new IllegalArgumentException("heartbeats must be more frequent than election timeouts");
    }
    if (maxEntriesPerAppend < 1) {
      throw new IllegalArgumentException("maxEntriesPerAppend must be at least 1");
    }
    if (snapshotEveryEntries < 0) {
      throw new IllegalArgumentException("snapshotEveryEntries must be 0 (never) or more");
    }
  }

  /** The default settings from ADR 0003: no snapshots, no mutations. */
  public static RaftConfig withDefaults(int nodeId, List<Integer> clusterIds) {
    return new RaftConfig(
        nodeId,
        clusterIds,
        DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS,
        DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS,
        DEFAULT_HEARTBEAT_INTERVAL_MILLIS,
        DEFAULT_MAX_ENTRIES_PER_APPEND,
        0,
        EnumSet.noneOf(Mutation.class));
  }

  /** The same settings, taking a snapshot every {@code entries} applied entries (0 = never). */
  public RaftConfig withSnapshotEvery(long entries) {
    return new RaftConfig(
        nodeId,
        clusterIds,
        electionTimeoutMinMillis,
        electionTimeoutMaxMillis,
        heartbeatIntervalMillis,
        maxEntriesPerAppend,
        entries,
        mutations);
  }

  /** The same settings with these deliberate bugs switched on (tests only). */
  public RaftConfig withMutations(EnumSet<Mutation> enabled) {
    return new RaftConfig(
        nodeId,
        clusterIds,
        electionTimeoutMinMillis,
        electionTimeoutMaxMillis,
        heartbeatIntervalMillis,
        maxEntriesPerAppend,
        snapshotEveryEntries,
        enabled);
  }

  /** True if this deliberate bug is switched on. */
  public boolean has(Mutation mutation) {
    return mutations.contains(mutation);
  }

  /** Every server except this one. */
  public List<Integer> peers() {
    List<Integer> peers = new ArrayList<>();
    for (int id : clusterIds) {
      if (id != nodeId) {
        peers.add(id);
      }
    }
    return peers;
  }

  /** Number of servers that make a majority of the cluster. */
  public int majority() {
    return clusterIds.size() / 2 + 1;
  }
}
