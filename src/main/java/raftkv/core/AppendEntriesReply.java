package raftkv.core;

/**
 * The answer to an {@link AppendEntries} (Figure 2, "AppendEntries RPC: Results"), plus the fields
 * for faster conflict rollback (section 5.3, last paragraphs; ADR 0005).
 *
 * @param term the follower's currentTerm, so a stale leader can update itself
 * @param success true if the follower had an entry matching prevLogIndex and prevLogTerm
 * @param matchIndex on success: the index of the last entry known to match the leader's log
 * @param conflictTerm on failure: the term of the follower's entry at prevLogIndex, or 0 if its log
 *     is too short
 * @param conflictIndex on failure: where the leader should retry from (the first index of
 *     conflictTerm in the follower's log, or the follower's last index + 1)
 */
public record AppendEntriesReply(
    long term, boolean success, long matchIndex, long conflictTerm, long conflictIndex)
    implements RaftMessage {}
