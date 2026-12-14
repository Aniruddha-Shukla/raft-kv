package raftkv.core;

/**
 * What Raft replicates: a deterministic machine that applies committed commands in log order. Every
 * server applies the same commands in the same order, so they all end in the same state (Figure 2,
 * "If commitIndex > lastApplied: ... apply log[lastApplied] to state machine").
 *
 * <p>Implemented by a counter in the Phase 3 tests and by the key-value store from Phase 5.
 */
public interface StateMachine {

  /** Applies one committed entry and returns its result (may be null). Must be deterministic. */
  String apply(LogEntry entry);

  /**
   * The whole state as a string, for a snapshot (section 7). It must contain everything that {@link
   * #apply} depends on, or a server restored from it would behave differently from one that applied
   * the entries (ADR 0010).
   */
  String takeSnapshot();

  /** Replaces the whole state with one taken by {@link #takeSnapshot()}. */
  void restoreSnapshot(String data);
}
