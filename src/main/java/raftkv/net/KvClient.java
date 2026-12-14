package raftkv.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import raftkv.kv.ClientReply;
import raftkv.kv.ClientRequest;
import raftkv.kv.KvCommand;
import raftkv.kv.Op;

/**
 * A blocking client for a real cluster, used by the CLI ({@link Cli}) and the benchmarks. It works
 * like the simulated client: one request at a time, each with the client's id and a new sequence
 * number; on a redirect it follows the leader hint; on a timeout or a broken connection it tries
 * the next node with the <b>same</b> request, which the session table makes safe (ADR 0007).
 *
 * <p>Not thread-safe: give each thread its own client.
 */
public final class KvClient implements AutoCloseable {

  /** No node answered within the overall timeout (for example, no majority is up). */
  public static final class Unavailable extends RuntimeException {
    Unavailable(String message) {
      super(message);
    }
  }

  private static final int CONNECT_TIMEOUT_MILLIS = 500;
  private static final long NO_LEADER_PAUSE_MILLIS = 20;

  private final ClusterConfig cluster;
  private final String clientId;
  private final long attemptTimeoutMillis;
  private final long overallTimeoutMillis;

  private long sequence = 0;
  private int target;
  private Socket socket;
  private DataInputStream in;
  private DataOutputStream out;
  private long retries = 0;
  private long redirects = 0;
  private long timeouts = 0;
  private long connectionErrors = 0;
  private int lastServedBy = -1;

  /**
   * @param attemptTimeoutMillis how long to wait for one node's answer before trying the next
   * @param overallTimeoutMillis how long to keep trying before giving up with {@link Unavailable}
   */
  public KvClient(
      ClusterConfig cluster,
      String clientId,
      long attemptTimeoutMillis,
      long overallTimeoutMillis) {
    this.cluster = cluster;
    this.clientId = clientId;
    this.attemptTimeoutMillis = attemptTimeoutMillis;
    this.overallTimeoutMillis = overallTimeoutMillis;
    this.target = cluster.ids().get(Math.floorMod(clientId.hashCode(), cluster.ids().size()));
  }

  public String get(String key) {
    return execute(Op.GET, key, null);
  }

  public void put(String key, String value) {
    execute(Op.PUT, key, value);
  }

  public void append(String key, String value) {
    execute(Op.APPEND, key, value);
  }

  public void delete(String key) {
    execute(Op.DELETE, key, null);
  }

  /** Runs one operation to completion (or throws {@link Unavailable}); returns a GET's value. */
  public String execute(Op op, String key, String value) {
    sequence++;
    ClientRequest request = new ClientRequest(new KvCommand(clientId, sequence, op, key, value));
    byte[] payload = WireCodec.encode(request);
    long deadline = System.nanoTime() + overallTimeoutMillis * 1_000_000;
    while (System.nanoTime() < deadline) {
      try {
        connectIfNeeded();
        Frames.write(out, payload);
        out.flush();
        ClientReply reply = awaitReply(sequence);
        if (reply.ok()) {
          lastServedBy = target;
          return reply.value();
        }
        // Not the leader. Follow the hint if there is one; else an election is on: wait a bit.
        retries++;
        redirects++;
        if (reply.leaderHint() != null && reply.leaderHint() != target) {
          moveTo(reply.leaderHint());
        } else {
          moveTo(cluster.next(target));
          pause(NO_LEADER_PAUSE_MILLIS);
        }
      } catch (IOException e) {
        // Timed out, refused or broken: the node may be down or cut off. Try the next one.
        retries++;
        if (e instanceof SocketTimeoutException) {
          timeouts++;
        } else {
          connectionErrors++;
        }
        moveTo(cluster.next(target));
        pause(NO_LEADER_PAUSE_MILLIS);
      }
    }
    throw new Unavailable(
        "no answer from the cluster within " + overallTimeoutMillis + " ms for " + op + " " + key);
  }

  /** Asks one node for its state, on a separate short-lived connection. */
  public static StatusReply status(ClusterConfig cluster, int node, long timeoutMillis)
      throws IOException {
    ClusterConfig.Address address = cluster.address(node);
    try (Socket statusSocket = new Socket()) {
      statusSocket.connect(
          new InetSocketAddress(address.host(), address.port()), (int) timeoutMillis);
      statusSocket.setSoTimeout((int) timeoutMillis);
      DataOutputStream statusOut =
          new DataOutputStream(new BufferedOutputStream(statusSocket.getOutputStream()));
      Frames.write(statusOut, WireCodec.encode(new Hello(Hello.CLIENT, -1)));
      Frames.write(statusOut, WireCodec.encode(new StatusRequest()));
      statusOut.flush();
      DataInputStream statusIn =
          new DataInputStream(new BufferedInputStream(statusSocket.getInputStream()));
      byte[] frame = Frames.read(statusIn);
      if (frame == null || !(WireCodec.decode(frame) instanceof StatusReply reply)) {
        throw new IOException("no status from node " + node);
      }
      return reply;
    }
  }

  private ClientReply awaitReply(long expectedSequence) throws IOException {
    long deadline = System.nanoTime() + attemptTimeoutMillis * 1_000_000;
    while (true) {
      long remaining = (deadline - System.nanoTime()) / 1_000_000;
      if (remaining <= 0) {
        throw new SocketTimeoutException("no reply within " + attemptTimeoutMillis + " ms");
      }
      socket.setSoTimeout((int) remaining);
      byte[] frame = Frames.read(in);
      if (frame == null) {
        throw new IOException("connection closed by node " + target);
      }
      if (WireCodec.decode(frame) instanceof ClientReply reply
          && reply.sequence() == expectedSequence) {
        return reply;
      }
      // an answer to an earlier, already retried request: skip it
    }
  }

  private void connectIfNeeded() throws IOException {
    if (socket != null) {
      return;
    }
    ClusterConfig.Address address = cluster.address(target);
    Socket connected = new Socket();
    try {
      connected.setTcpNoDelay(true);
      connected.connect(
          new InetSocketAddress(address.host(), address.port()), CONNECT_TIMEOUT_MILLIS);
      in = new DataInputStream(new BufferedInputStream(connected.getInputStream()));
      out = new DataOutputStream(new BufferedOutputStream(connected.getOutputStream()));
      Frames.write(out, WireCodec.encode(new Hello(Hello.CLIENT, -1)));
      socket = connected;
    } catch (IOException e) {
      connected.close();
      throw e;
    }
  }

  private void moveTo(int node) {
    disconnect();
    target = node;
  }

  private void disconnect() {
    if (socket != null) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // already closed
      }
      socket = null;
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** How many times a request was resent (redirects, timeouts, broken connections). */
  public long retries() {
    return retries;
  }

  /** Retries because a node said it was not the leader. */
  public long redirects() {
    return redirects;
  }

  /** Retries because no reply came within the attempt timeout. */
  public long timeouts() {
    return timeouts;
  }

  /** Retries because a connection was refused or broke. */
  public long connectionErrors() {
    return connectionErrors;
  }

  /** The node that answered the last successful request. */
  public int lastServedBy() {
    return lastServedBy;
  }

  public String clientId() {
    return clientId;
  }

  @Override
  public void close() {
    disconnect();
  }
}
