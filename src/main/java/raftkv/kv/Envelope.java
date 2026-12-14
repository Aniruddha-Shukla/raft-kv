package raftkv.kv;

/**
 * A message a {@link KvServer} wants delivered to node {@code to}: a Raft message to another server
 * or a {@link ClientReply} to a client. The runtime (simulator or TCP) sends it.
 */
public record Envelope(int to, Object message) {}
