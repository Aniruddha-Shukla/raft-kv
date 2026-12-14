package raftkv.sim;

import raftkv.core.Applied;

/**
 * Told about every entry a simulated server applies to its state machine. The safety checker uses
 * it for State Machine Safety; {@link RaftCluster} uses it to keep each server's applied history.
 */
@FunctionalInterface
public interface ApplyListener {
  void onApply(int nodeId, Applied applied);
}
