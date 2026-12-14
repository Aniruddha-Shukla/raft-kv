package raftkv.core;

/**
 * The answer to an {@link AppendEntries} (Figure 2, "AppendEntries RPC: Results").
 *
 * @param term the follower's currentTerm, so a stale leader can update itself
 * @param success true if the follower had an entry matching prevLogIndex and prevLogTerm
 */
public record AppendEntriesReply(long term, boolean success) implements RaftMessage {}
