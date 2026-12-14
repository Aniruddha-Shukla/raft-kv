package raftkv.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Static settings of one Raft server: who it is, who is in the cluster, and its timing. The values
 * are explained in ADR 0003.
 *
 * @param nodeId this server's id
 * @param clusterIds every server in the cluster, including this one
 * @param electionTimeoutMinMillis smallest randomized election timeout
 * @param electionTimeoutMaxMillis largest randomized election timeout (exclusive)
 * @param heartbeatIntervalMillis how often a leader sends AppendEntries when idle
 */
public record RaftConfig(
    int nodeId,
    List<Integer> clusterIds,
    long electionTimeoutMinMillis,
    long electionTimeoutMaxMillis,
    long heartbeatIntervalMillis) {

  public static final long DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS = 150;
  public static final long DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS = 300;
  public static final long DEFAULT_HEARTBEAT_INTERVAL_MILLIS = 50;

  public RaftConfig {
    clusterIds = List.copyOf(clusterIds);
    if (!clusterIds.contains(nodeId)) {
      throw new IllegalArgumentException("node " + nodeId + " is not in the cluster " + clusterIds);
    }
    if (heartbeatIntervalMillis >= electionTimeoutMinMillis) {
      throw new IllegalArgumentException("heartbeats must be more frequent than election timeouts");
    }
  }

  /** The default timing from ADR 0003. */
  public static RaftConfig withDefaults(int nodeId, List<Integer> clusterIds) {
    return new RaftConfig(
        nodeId,
        clusterIds,
        DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS,
        DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS,
        DEFAULT_HEARTBEAT_INTERVAL_MILLIS);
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
