package raftkv.sim;

import raftkv.core.RaftNode;

/**
 * A simulated node that runs a Raft server ({@link RaftSimNode} or {@link KvSimNode}). The safety
 * checker looks for this to find the servers among all simulated nodes (clients are not hosts).
 */
public interface RaftHost {
  RaftNode raft();
}
