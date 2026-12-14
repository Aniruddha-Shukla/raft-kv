package raftkv.core;

/**
 * The answer to a {@link RequestVote} (Figure 2, "RequestVote RPC: Results").
 *
 * @param term the voter's currentTerm, so a stale candidate can update itself
 * @param voteGranted true means the voter voted for this candidate in this term
 */
public record RequestVoteReply(long term, boolean voteGranted) implements RaftMessage {}
