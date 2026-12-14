package raftkv.sim;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The record of a simulation run: one JSON line per event (send, deliver, drop, tick, crash,
 * restart, node state changes, client operations, ...).
 *
 * <p>Written by the {@link Simulator} and by the code it runs. A trace is used three ways: its
 * SHA-256 hash proves that a seed replays byte for byte; its last lines are printed when a check
 * fails; and the full file is replayed by the visualizer. Tracing can be switched off for speed
 * ({@link #off()}); that never changes what the run does, only what is recorded.
 */
public final class Trace {
  /** How many recent lines are kept in memory for failure reports. */
  public static final int RECENT_LINES = 400;

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private final boolean enabled;
  private final Appendable out; // may be null: then lines are only hashed and kept as "recent"
  private final MessageDigest sha256;
  private final ArrayDeque<String> recent = new ArrayDeque<>();
  private long lineCount = 0;

  private Trace(boolean enabled, Appendable out) {
    this.enabled = enabled;
    this.out = out;
    this.sha256 = enabled ? newSha256() : null;
  }

  /** A trace that records nothing (fastest; used for large chaos runs). */
  public static Trace off() {
    return new Trace(false, null);
  }

  /** A trace that keeps only a running hash and the most recent lines. */
  public static Trace hashing() {
    return new Trace(true, null);
  }

  /** A trace that also writes every line to {@code out}. */
  public static Trace writingTo(Appendable out) {
    return new Trace(true, out);
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** Starts a new event line; fill in more fields, then pass it to {@link #write}. */
  public ObjectNode newEvent(long timeMillis, String eventType) {
    ObjectNode event = JSON.createObjectNode();
    event.put("t", timeMillis);
    event.put("e", eventType);
    return event;
  }

  /** Converts a message or state record to JSON with its type name first. */
  public JsonNode toJson(Object value) {
    if (value == null) {
      return JSON.nullNode();
    }
    JsonNode body = JSON.valueToTree(value);
    if (!(body instanceof ObjectNode fields)) {
      return body;
    }
    ObjectNode typed = JSON.createObjectNode();
    typed.put("type", value.getClass().getSimpleName());
    typed.setAll(fields);
    return typed;
  }

  /** Appends one event line. Does nothing when the trace is off. */
  public void write(ObjectNode event) {
    if (!enabled) {
      return;
    }
    String line = JSON.writeValueAsString(event);
    sha256.update(line.getBytes(StandardCharsets.UTF_8));
    sha256.update((byte) '\n');
    lineCount++;
    recent.addLast(line);
    if (recent.size() > RECENT_LINES) {
      recent.removeFirst();
    }
    if (out != null) {
      try {
        out.append(line).append('\n');
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** Number of lines written so far. */
  public long lineCount() {
    return lineCount;
  }

  /** Hex SHA-256 of every line written so far (each followed by a newline). */
  public String hash() {
    if (!enabled) {
      throw new IllegalStateException("trace is off");
    }
    try {
      MessageDigest copy = (MessageDigest) sha256.clone();
      return HexFormat.of().formatHex(copy.digest());
    } catch (CloneNotSupportedException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The most recent lines (at most {@link #RECENT_LINES}), oldest first. */
  public List<String> recentLines() {
    return new ArrayList<>(recent);
  }

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
