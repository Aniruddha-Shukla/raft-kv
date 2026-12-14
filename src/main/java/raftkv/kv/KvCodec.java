package raftkv.kv;

import java.util.TreeMap;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns {@link KvCommand}s into the strings stored in the Raft log, and snapshots of the store into
 * strings, and back. JSON keeps the log readable in traces and files; TreeMaps keep the key order,
 * so the same state always gives the same text. Used by {@link KvServer} and {@link
 * KvStateMachine}.
 */
public final class KvCodec {
  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private KvCodec() {}

  public static String encode(KvCommand command) {
    return JSON.writeValueAsString(command);
  }

  public static KvCommand decode(String text) {
    return JSON.readValue(text, KvCommand.class);
  }

  /** What a snapshot of the store holds: the data and every client's session. */
  public record KvSnapshot(
      TreeMap<String, String> data, TreeMap<String, KvStateMachine.Session> sessions) {}

  public static String encodeSnapshot(KvSnapshot snapshot) {
    return JSON.writeValueAsString(snapshot);
  }

  public static KvSnapshot decodeSnapshot(String text) {
    return JSON.readValue(text, KvSnapshot.class);
  }
}
