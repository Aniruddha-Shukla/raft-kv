package raftkv.core;

/**
 * The follower's answer to {@link InstallSnapshot}. Figure 13 has only {@code term}; {@code
 * matchIndex} is added (as in our AppendEntries reply) so the leader knows which snapshot this
 * answers without remembering what it sent: the follower now holds everything up to it.
 */
public record InstallSnapshotReply(long term, long matchIndex) implements RaftMessage {}
