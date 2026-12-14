package raftkv.core;

/**
 * Deliberate bugs that tests switch on to prove the safety checks catch real mistakes. Only the
 * tests and the chaos runner's {@code -Pmutation} option enable them. Each names the rule it
 * breaks.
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
  SKIP_PERSISTING_VOTED_FOR,

  /**
   * Breaks linearizable reads (paper section 8, ADR 0008): a server that believes it is leader
   * answers a GET from its own state without going through the log. A deposed leader that has not
   * heard of its successor, or a new leader that has not yet applied its predecessor's last writes,
   * returns a stale value. Used by {@code raftkv.kv.KvServer}.
   */
  SERVE_READS_LOCALLY
}
