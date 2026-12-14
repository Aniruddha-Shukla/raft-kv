package raftkv.core;

/**
 * Every message Raft servers exchange. Each one carries the sender's term, because of the rule
 * every server applies to every message (Figure 2, "Rules for Servers / All Servers"): if it
 * contains a term greater than currentTerm, adopt that term and become a follower.
 */
public sealed interface RaftMessage
    permits RequestVote,
        RequestVoteReply,
        AppendEntries,
        AppendEntriesReply,
        InstallSnapshot,
        InstallSnapshotReply {
  long term();
}
