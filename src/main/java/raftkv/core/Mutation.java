package raftkv.core;

/**
 * Deliberate bugs that tests switch on to prove the safety checks catch real Raft mistakes. Never
 * enabled outside tests. Each names the rule it breaks.
 */
public enum Mutation {
  /**
   * Breaks section 5.4.2: lets a leader commit an entry from an earlier term just because a
   * majority stores it. Figure 8 of the paper shows how that loses a committed entry.
   */
  COMMIT_ENTRIES_FROM_PREVIOUS_TERMS,

  /**
   * Breaks Figure 2's "persistent state": votedFor is not written to storage, so a server that
   * crashes and restarts within a term can vote a second time, and two candidates can both win.
   */
  SKIP_PERSISTING_VOTED_FOR
}
