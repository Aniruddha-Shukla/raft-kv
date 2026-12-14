package raftkv.core;

/**
 * Sent by a candidate to ask for a vote (Figure 2, "RequestVote RPC: Arguments").
 *
 * @param term the candidate's term
 * @param candidateId the candidate asking for the vote
 * @param lastLogIndex index of the candidate's last log entry (section 5.4.1)
 * @param lastLogTerm term of the candidate's last log entry (section 5.4.1)
 */
public record RequestVote(long term, int candidateId, long lastLogIndex, long lastLogTerm)
    implements RaftMessage {}
