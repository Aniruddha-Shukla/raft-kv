package raftkv.kv;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns {@link KvCommand}s into the strings stored in the Raft log, and back. JSON keeps the log
 * readable in traces and files. Used by {@link KvServer} and {@link KvStateMachine}.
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
}
