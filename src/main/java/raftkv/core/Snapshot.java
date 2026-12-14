package raftkv.core;

/**
 * A snapshot (section 7 of the Raft paper, Figure 12): the state machine's whole state after
 * applying every entry up to and including {@code lastIncludedIndex}, plus that entry's index and
 * term, which the consistency check of the next AppendEntries needs once the entries are gone.
 *
 * <p>Taken by {@link RaftNode} every few entries (ADR 0010), saved through {@code Storage}, and
 * sent to followers that are too far behind in an {@link InstallSnapshot} message.
 *
 * @param data the state machine's state, as produced by {@link StateMachine#takeSnapshot()}
 */
public record Snapshot(long lastIncludedIndex, long lastIncludedTerm, String data) {}
