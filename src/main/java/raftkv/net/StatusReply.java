package raftkv.net;

/** A node's Raft state, answering a {@link StatusRequest}. Built by {@link NodeRuntime}. */
public record StatusReply(
    int nodeId,
    String role,
    long term,
    Integer leaderId,
    long lastIndex,
    long commitIndex,
    long lastApplied,
    long snapshotIndex) {}
