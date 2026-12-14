package raftkv.net;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.LocalTime;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * The outgoing connection from this node to one peer, with its own thread. Messages are queued by
 * the event loop and written by this thread, so a slow or dead peer never blocks the loop.
 *
 * <p>If the peer is down or the connection breaks, queued messages are dropped and the link
 * reconnects with a growing pause (10 ms, doubling up to a cap, 50 ms by default). Dropping is
 * safe: Raft already copes with lost messages, and the leader resends whatever a follower still
 * needs (ADR 0011).
 *
 * <p>The cap must stay well under the election timeout (150 ms): a restarted follower waits only
 * that long for a heartbeat before it starts an election. With a 1 s cap, some restarted nodes did
 * start one and forced the leader to step down (the failover table in the README compares the two
 * caps).
 *
 * <p>The link also notices at once when the peer closes the connection (its process died), and
 * reconnects without waiting for something to send. Followers never send to each other between
 * elections, so without this a follower's link to a restarted peer still pointed at the dead
 * process; the first write there "succeeds" into the kernel and is lost, and that first write was a
 * vote request (BUILD_LOG Phase 8, bug 7). Created by {@link NodeRuntime}, one per peer.
 */
final class PeerLink {
  private static final int QUEUE_CAPACITY = 10_000;
  private static final int CONNECT_TIMEOUT_MILLIS = 1_000;
  private static final long MIN_BACKOFF_MILLIS = 10;

  private final int myId;
  private final int peerId;
  private final ClusterConfig.Address address;
  private final long maxBackoffMillis;
  private final ArrayBlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
  private final Thread thread;
  private volatile boolean running = true;
  private volatile Socket socket;
  private boolean wasConnected = false; // only this link's thread uses it; for the log line
  // Put in the outbox by the watcher of a connection the peer closed; see watchForClose.
  private volatile byte[] peerClosedMarker = null;

  PeerLink(int myId, int peerId, ClusterConfig.Address address, long maxBackoffMillis) {
    this.myId = myId;
    this.peerId = peerId;
    this.address = address;
    this.maxBackoffMillis = Math.max(MIN_BACKOFF_MILLIS, maxBackoffMillis);
    this.thread = new Thread(this::run, "peer-link-" + myId + "-to-" + peerId);
    this.thread.setDaemon(true);
  }

  void start() {
    thread.start();
  }

  /** Queues a frame payload; drops it if the queue is full (the peer is far behind or down). */
  void send(byte[] payload) {
    outbox.offer(payload);
  }

  void close() {
    running = false;
    thread.interrupt();
    closeSocket();
  }

  private void run() {
    long backoff = MIN_BACKOFF_MILLIS;
    while (running) {
      try {
        Socket connected = new Socket();
        socket = connected;
        connected.setTcpNoDelay(true); // Raft messages are small and latency matters
        connected.connect(
            new InetSocketAddress(address.host(), address.port()), CONNECT_TIMEOUT_MILLIS);
        DataOutputStream out =
            new DataOutputStream(new BufferedOutputStream(connected.getOutputStream()));
        Frames.write(out, WireCodec.encode(new Hello(Hello.PEER, myId)));
        out.flush();
        backoff = MIN_BACKOFF_MILLIS;
        wasConnected = true;
        byte[] marker = new byte[0]; // a new object for each connection, compared by identity
        peerClosedMarker = marker;
        startWatcher(connected, marker);
        writeUntilBroken(out, marker);
      } catch (IOException e) {
        // The peer is down or the connection broke. What was queued is stale by the time we
        // reconnect; Raft will send what is still needed.
        if (wasConnected) {
          System.out.printf(
              "node %d: lost the connection to node %d at %s: %s%n",
              myId, peerId, LocalTime.now(), e.getMessage());
          wasConnected = false;
        }
        closeSocket();
        outbox.clear();
        if (!pause(backoff)) {
          return;
        }
        backoff = Math.min(2 * backoff, maxBackoffMillis);
      } catch (InterruptedException e) {
        return; // closing
      }
    }
  }

  /**
   * Writes queued frames until the connection fails or its watcher reports that the peer closed it;
   * flushes once per batch.
   */
  private void writeUntilBroken(DataOutputStream out, byte[] marker)
      throws IOException, InterruptedException {
    while (running) {
      writeOrStop(out, outbox.take(), marker);
      byte[] more;
      while ((more = outbox.poll()) != null) {
        writeOrStop(out, more, marker);
      }
      out.flush();
    }
  }

  private static void writeOrStop(DataOutputStream out, byte[] payload, byte[] marker)
      throws IOException {
    if (payload.length == 0) { // a marker: real payloads are never empty
      if (payload == marker) {
        throw new IOException("the peer closed the connection");
      }
      return; // left over from an earlier connection
    }
    Frames.write(out, payload);
  }

  /**
   * Starts a thread that waits for the peer to close this connection. The peer never sends on it
   * (its replies come over its own link to us), so the only thing a read can return is the end of
   * the stream, which the kernel delivers as soon as the peer's process dies. The thread then wakes
   * the writer with this connection's marker so the link reconnects at once.
   */
  private void startWatcher(Socket connected, byte[] marker) {
    Thread watcher =
        new Thread(
            () -> {
              try {
                InputStream in = connected.getInputStream();
                while (in.read() != -1) {
                  // nothing is expected; ignore anything that arrives
                }
              } catch (IOException e) {
                // reset by the peer, or closed by us
              }
              if (running && peerClosedMarker == marker) {
                outbox.offer(marker);
              }
            },
            "peer-link-watch-" + myId + "-to-" + peerId);
    watcher.setDaemon(true);
    watcher.start();
  }

  private boolean pause(long millis) {
    try {
      Thread.sleep(millis);
      return running;
    } catch (InterruptedException e) {
      return false;
    }
  }

  private void closeSocket() {
    Socket current = socket;
    if (current != null) {
      try {
        current.close();
      } catch (IOException ignored) {
        // already closed
      }
    }
  }

  @Override
  public String toString() {
    return "link to node " + peerId + " at " + address;
  }
}
