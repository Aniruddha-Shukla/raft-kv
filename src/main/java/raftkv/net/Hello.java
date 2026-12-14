package raftkv.net;

/**
 * The first frame on every connection: says who is calling. {@code kind} is {@code "peer"} (then
 * {@code nodeId} is the calling server) or {@code "client"} (then {@code nodeId} is ignored and the
 * server gives the connection its own id). Sent by {@link PeerLink} and {@link KvClient}, read by
 * {@link NodeRuntime}.
 */
public record Hello(String kind, int nodeId) {
  public static final String PEER = "peer";
  public static final String CLIENT = "client";
}
