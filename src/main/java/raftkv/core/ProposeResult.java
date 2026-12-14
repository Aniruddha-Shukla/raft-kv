package raftkv.core;

/**
 * The answer to {@link RaftNode#propose}: either the command was appended to the leader's log at
 * {@code index} in {@code term} (it is not committed yet), or this server is not the leader and
 * {@code leaderHint} says who might be (null if unknown).
 */
public record ProposeResult(
    boolean accepted, long index, long term, Integer leaderHint, Output output) {

  static ProposeResult notLeader(Integer leaderHint, Output output) {
    return new ProposeResult(false, 0, 0, leaderHint, output);
  }
}
