package raftkv.core;

/**
 * Figure 13 of the Raft paper: sent by the leader to a follower that needs entries the leader has
 * already compacted into its snapshot. The whole snapshot goes in one message, so Figure 13's
 * {@code offset} and {@code done} fields (for sending it in chunks) are not needed (ADR 0010).
 */
public record InstallSnapshot(
    long term, int leaderId, long lastIncludedIndex, long lastIncludedTerm, String data)
    implements RaftMessage {}
