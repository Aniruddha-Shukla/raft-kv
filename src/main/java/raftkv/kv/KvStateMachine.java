package raftkv.kv;

import java.util.TreeMap;
import raftkv.core.LogEntry;
import raftkv.core.StateMachine;

/**
 * The replicated key-value store: the {@link StateMachine} that every server applies committed
 * {@link KvCommand}s to, in log order.
 *
 * <p>It also keeps one session per client: the sequence number and result of the client's latest
 * request. A request whose sequence number was already applied is not executed again; the saved
 * result is returned instead (ADR 0007). That turns the client's "at least once" retries into
 * "exactly once" effects. Created by {@link KvServer}, one per server.
 */
public final class KvStateMachine implements StateMachine {

  /** The latest request applied for one client and its result. */
  public record Session(long lastSequence, String lastResult) {}

  private final TreeMap<String, String> data = new TreeMap<>();
  private final TreeMap<String, Session> sessions = new TreeMap<>();
  private final boolean detectDuplicates;
  private long duplicatesSkipped = 0;

  /**
   * @param detectDuplicates false only for the mutation test that proves the linearizability
   *     checker notices duplicate execution
   */
  public KvStateMachine(boolean detectDuplicates) {
    this.detectDuplicates = detectDuplicates;
  }

  @Override
  public String apply(LogEntry entry) {
    KvCommand command = KvCodec.decode(entry.command());
    Session session = sessions.get(command.clientId());
    if (detectDuplicates && session != null && command.sequence() <= session.lastSequence()) {
      duplicatesSkipped++;
      // A retry of the latest request gets the saved result. An older one can only be a very
      // late copy that nobody is waiting for any more.
      return command.sequence() == session.lastSequence() ? session.lastResult() : null;
    }
    String result = execute(command);
    sessions.put(command.clientId(), new Session(command.sequence(), result));
    return result;
  }

  private String execute(KvCommand command) {
    String key = command.key();
    return switch (command.op()) {
      case GET -> data.get(key);
      case PUT -> {
        data.put(key, command.value());
        yield null;
      }
      case DELETE -> {
        data.remove(key);
        yield null;
      }
      case APPEND -> {
        data.put(key, data.getOrDefault(key, "") + command.value());
        yield null;
      }
    };
  }

  /** The current value of a key (null if absent). For tests and for local reads. */
  public String get(String key) {
    return data.get(key);
  }

  /** A copy of all data, in key order. */
  public TreeMap<String, String> data() {
    return new TreeMap<>(data);
  }

  /** How many duplicate requests were recognized and not executed again. */
  public long duplicatesSkipped() {
    return duplicatesSkipped;
  }
}
