package raftkv.net;

import java.util.List;
import java.util.TreeMap;
import raftkv.core.AppendEntries;
import raftkv.core.AppendEntriesReply;
import raftkv.core.InstallSnapshot;
import raftkv.core.InstallSnapshotReply;
import raftkv.core.LogEntry;
import raftkv.core.RequestVote;
import raftkv.core.RequestVoteReply;
import raftkv.kv.ClientReply;
import raftkv.kv.ClientRequest;
import raftkv.kv.KvCommand;
import raftkv.kv.Op;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns messages into frame payloads and back: JSON of the form {@code {"type": "AppendEntries",
 * "body": {...}}}. The same records the simulator passes around (Raft messages, client requests and
 * replies) go on the wire unchanged, plus {@link Hello} and the status messages (ADR 0011).
 *
 * <p>Only the types listed here are accepted, so a peer cannot make us build arbitrary classes.
 * Used by {@link NodeRuntime}, {@link PeerLink} and {@link KvClient}.
 */
public final class WireCodec {
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final TreeMap<String, Class<?>> TYPES = new TreeMap<>();

  static {
    for (Class<?> type :
        new Class<?>[] {
          RequestVote.class,
          RequestVoteReply.class,
          AppendEntries.class,
          AppendEntriesReply.class,
          InstallSnapshot.class,
          InstallSnapshotReply.class,
          ClientRequest.class,
          ClientReply.class,
          Hello.class,
          StatusRequest.class,
          StatusReply.class
        }) {
      TYPES.put(type.getSimpleName(), type);
    }
  }

  /** The envelope on the wire. */
  private record Wire(String type, JsonNode body) {}

  private WireCodec() {}

  public static byte[] encode(Object message) {
    String type = message.getClass().getSimpleName();
    if (!TYPES.containsKey(type)) {
      throw new IllegalArgumentException("cannot send a " + type);
    }
    return JSON.writeValueAsBytes(new Wire(type, JSON.valueToTree(message)));
  }

  /**
   * Encodes and decodes one message of each kind, so the JSON library builds its serializers now
   * and not while the node is handling its first messages. Measured without this: the first batch
   * of sends on each node took about 600 ms, long enough to disturb the first election. Called by
   * {@link NodeRuntime} at start-up.
   */
  public static void warmUp() {
    List<Object> samples =
        List.of(
            new RequestVote(1, 0, 0, 0),
            new RequestVoteReply(1, true),
            new AppendEntries(1, 0, 0, 0, List.of(new LogEntry(1, 1, "{}")), 0),
            new AppendEntriesReply(1, true, 1, 0, 0),
            new InstallSnapshot(1, 0, 1, 1, "{}"),
            new InstallSnapshotReply(1, 1),
            new ClientRequest(new KvCommand("warm-up", 1, Op.GET, "k", null)),
            new ClientReply("warm-up", 1, true, null, null),
            new Hello(Hello.PEER, 0),
            new StatusRequest(),
            new StatusReply(0, "FOLLOWER", 0, null, 0, 0, 0, 0));
    for (Object sample : samples) {
      decode(encode(sample));
    }
  }

  /** Decodes a payload; throws {@link IllegalArgumentException} for anything not understood. */
  public static Object decode(byte[] payload) {
    Wire wire;
    try {
      wire = JSON.readValue(payload, Wire.class);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("not a message: " + e.getMessage(), e);
    }
    Class<?> type = wire.type() == null ? null : TYPES.get(wire.type());
    if (type == null || wire.body() == null) {
      throw new IllegalArgumentException("unknown message type " + wire.type());
    }
    return JSON.treeToValue(wire.body(), type);
  }
}
