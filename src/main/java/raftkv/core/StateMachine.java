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
}
