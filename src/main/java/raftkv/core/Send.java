package raftkv.core;

/** A message a {@link RaftNode} wants delivered to server {@code to}. The caller sends it. */
public record Send(int to, RaftMessage message) {}
