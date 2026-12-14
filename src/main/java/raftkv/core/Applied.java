package raftkv.core;

/**
 * A committed log entry that a {@link RaftNode} has just applied to its {@link StateMachine}, with
 * the state machine's result. Returned in {@link Output} so the caller can answer clients.
 */
public record Applied(LogEntry entry, String result) {}
