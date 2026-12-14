package raftkv.core;

/**
 * One entry of the replicated log: the term in which a leader created it, its position (1-based)
 * and an opaque command for the state machine (Figure 2, "log[]").
 *
 * <p>Commands are strings so the core does not need to know what the state machine does; the
 * key-value layer encodes its commands as text. An empty command is a no-op.
 */
public record LogEntry(long term, long index, String command) {}
