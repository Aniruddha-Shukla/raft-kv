package raftkv.net;

/**
 * Asks a node for its Raft state; answered with a {@link StatusReply}. Used by the CLI's {@code
 * status} command and by the benchmarks to find the leader. Not part of Raft.
 */
public record StatusRequest() {}
