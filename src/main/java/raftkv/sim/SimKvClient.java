package raftkv.sim;

import java.util.List;
import raftkv.kv.ClientReply;
import raftkv.kv.ClientRequest;
import raftkv.kv.History;
import raftkv.kv.KvCommand;
import raftkv.kv.Op;
import tools.jackson.databind.node.ObjectNode;

/**
 * A simulated client of the key-value store. It issues random operations one at a time, finds the
 * leader from redirect hints, and retries the same request (same sequence number) when an answer
 * does not come in time. Every operation is recorded in the {@link History} and in the trace.
 *
 * <p>Created by {@link KvCluster}. Its random choices come from the run's RNG, so they replay.
 */
public final class SimKvClient implements Node {

  /**
   * How a client behaves.
   *
   * @param maxOperations how many operations to issue in total
   * @param retryTimeoutMillis resend to another server if no answer comes within this time
   * @param maxThinkMillis pause up to this long between operations
   * @param keys the keys it uses (few keys, so clients contend)
   * @param appendOnly only APPEND operations (used by the exactly-once test)
   */
  public record Settings(
      int maxOperations,
      long retryTimeoutMillis,
      long maxThinkMillis,
      List<String> keys,
      boolean appendOnly) {

    public static Settings defaults() {
      return new Settings(1_000_000, 500, 50, List.of("k0", "k1", "k2"), false);
    }
  }

  /** Wait this long before retrying when a server says "not leader" without a hint. */
  static final long NO_HINT_BACKOFF_MILLIS = 50;

  private final int nodeId;
  private final String clientId;
  private final List<Integer> servers;
  private final SimRandom random;
  private final History history;
  private final Trace trace;
  private final Settings settings;

  private long sequence = 0;
  private KvCommand outstanding = null;
  private int outstandingOperationId = -1;
  private long resendAt = 0;
  private long nextOperationAt = 0;
  private int target;
  private int issued = 0;
  private long retries = 0;

  public SimKvClient(
      int nodeId,
      List<Integer> servers,
      SimRandom random,
      History history,
      Trace trace,
      Settings settings) {
    this.nodeId = nodeId;
    this.clientId = "c" + nodeId;
    this.servers = List.copyOf(servers);
    this.random = random;
    this.history = history;
    this.trace = trace;
    this.settings = settings;
    this.target = random.pick(servers);
  }

  @Override
  public List<Outgoing> onTick(long now) {
    if (outstanding == null) {
      if (issued < settings.maxOperations() && now >= nextOperationAt) {
        startNewOperation(now);
        return send(now);
      }
      return List.of();
    }
    if (now >= resendAt) {
      // No answer in time: the server may be down, cut off, or no longer leader. Try the next
      // server with the same request; the sequence number makes the retry harmless.
      retries++;
      target = nextServerAfter(target);
      return send(now);
    }
    return List.of();
  }

  @Override
  public List<Outgoing> onMessage(int from, Object message, long now) {
    if (!(message instanceof ClientReply reply)
        || outstanding == null
        || reply.sequence() != outstanding.sequence()) {
      return List.of(); // a late or duplicated answer to an earlier request
    }
    if (!reply.ok()) {
      if (reply.leaderHint() != null) {
        target = reply.leaderHint();
        return send(now);
      }
      target = nextServerAfter(target);
      resendAt = now + NO_HINT_BACKOFF_MILLIS;
      return List.of();
    }
    history.complete(outstandingOperationId, reply.value(), now);
    recordInTrace(now, "return", reply.value());
    outstanding = null;
    nextOperationAt = now + random.between(0, settings.maxThinkMillis() + 1);
    return List.of();
  }

  private void startNewOperation(long now) {
    Op op = settings.appendOnly() ? Op.APPEND : randomOp();
    String key = random.pick(settings.keys());
    sequence++;
    issued++;
    // Values name the client and request, so every write is unique and traceable.
    String value =
        switch (op) {
          case PUT -> clientId + "-" + sequence;
          case APPEND -> clientId + "." + sequence + ",";
          case GET, DELETE -> null;
        };
    outstanding = new KvCommand(clientId, sequence, op, key, value);
    outstandingOperationId = history.invoke(clientId, op, key, value, now);
    recordInTrace(now, "invoke", value);
  }

  private Op randomOp() {
    int roll = random.nextInt(100);
    if (roll < 40) {
      return Op.GET;
    } else if (roll < 60) {
      return Op.PUT;
    } else if (roll < 90) {
      return Op.APPEND;
    }
    return Op.DELETE;
  }

  private List<Outgoing> send(long now) {
    resendAt = now + settings.retryTimeoutMillis();
    return List.of(new Outgoing(target, new ClientRequest(outstanding)));
  }

  private int nextServerAfter(int server) {
    int position = servers.indexOf(server);
    return servers.get((position + 1) % servers.size());
  }

  private void recordInTrace(long now, String event, String value) {
    if (!trace.isEnabled()) {
      return;
    }
    ObjectNode line = trace.newEvent(now, event);
    line.put("client", clientId);
    line.put("node", nodeId);
    line.put("seq", outstanding.sequence());
    line.put("op", outstanding.op().name());
    line.put("key", outstanding.key());
    line.put("value", value);
    trace.write(line);
  }

  public String clientId() {
    return clientId;
  }

  /** How many times this client resent a request after a timeout. */
  public long retries() {
    return retries;
  }

  /** True while an operation is waiting for its answer. */
  public boolean hasOutstanding() {
    return outstanding != null;
  }
}
