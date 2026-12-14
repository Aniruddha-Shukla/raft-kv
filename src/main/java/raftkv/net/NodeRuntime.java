package raftkv.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import raftkv.core.RaftConfig;
import raftkv.core.RaftMessage;
import raftkv.core.RaftNode;
import raftkv.core.RandomSource;
import raftkv.kv.ClientRequest;
import raftkv.kv.Envelope;
import raftkv.kv.KvServer;
import raftkv.kv.KvStateMachine;
import raftkv.storage.FileStorage;

/**
 * One real RaftKV server: the same {@link KvServer} (and so the same {@code RaftNode}) as in the
 * simulator, driven by a real clock, real TCP connections and {@link FileStorage}.
 *
 * <p>Threads (ADR 0011):
 *
 * <ul>
 *   <li><b>The event loop</b>: the only thread that touches the KvServer, Raft state and storage.
 *       It takes the events waiting in a queue one at a time and hands each to the server; every 10
 *       ms it also calls {@code onTick}. So the Raft code stays single-threaded, exactly as in the
 *       simulator. After a batch of events it syncs storage once and only then sends what the batch
 *       produced (group commit, see {@link GroupCommitStorage}).
 *   <li>An acceptor thread, and one reader thread per incoming connection: they decode frames and
 *       put them on the queue.
 *   <li>One {@link PeerLink} thread per peer, writing outgoing messages to it.
 * </ul>
 *
 * <p>Started by {@link NodeMain} (one process per node) and by tests (several in one JVM).
 */
public final class NodeRuntime implements AutoCloseable {
  public static final long TICK_MILLIS = 10;

  /**
   * How a node runs.
   *
   * @param snapshotEvery take a snapshot after this many applied entries (0 = never; ADR 0010)
   * @param maxBatch the most inputs handled before one sync; 1 = sync after every input
   * @param reconnectMaxBackoffMillis the longest pause between attempts to reach a down peer
   */
  public record Settings(long snapshotEvery, int maxBatch, long reconnectMaxBackoffMillis) {
    /** What {@link NodeMain} uses unless told otherwise. */
    public static final Settings DEFAULTS = new Settings(1_000, 256, 50);

    public Settings {
      if (snapshotEvery < 0 || maxBatch < 1 || reconnectMaxBackoffMillis < 1) {
        throw new IllegalArgumentException(
            "bad node settings: "
                + snapshotEvery
                + ", "
                + maxBatch
                + ", "
                + reconnectMaxBackoffMillis);
      }
    }

    public Settings withSnapshotEvery(long entries) {
      return new Settings(entries, maxBatch, reconnectMaxBackoffMillis);
    }
  }

  /** Client connections get ids from here up, so they never clash with node ids. */
  private static final int FIRST_CLIENT_CONNECTION_ID = 1_000_000;

  /** Something for the event loop: a message that arrived from a peer or a client connection. */
  private record Incoming(int from, Object message) {}

  private final int nodeId;
  private final ClusterConfig cluster;
  private final GroupCommitStorage storage;
  private final int maxBatch;
  private final KvServer server;
  private final ServerSocket serverSocket;
  private final LinkedBlockingQueue<Incoming> events = new LinkedBlockingQueue<>();
  private final TreeMap<Integer, PeerLink> peers = new TreeMap<>();
  private final ConcurrentHashMap<Integer, ClientConnection> clients = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Socket, Boolean> openSockets = new ConcurrentHashMap<>();
  private final AtomicInteger nextClientId = new AtomicInteger(FIRST_CLIENT_CONNECTION_ID);
  // Time 0 for the Raft code, set when the event loop starts (see eventLoop); only the loop uses
  // it.
  private long startNanos;
  private final CountDownLatch stopped = new CountDownLatch(1);
  private final Thread loopThread;
  private final Thread acceptThread;
  private volatile boolean running = true;

  // Only the event loop reads or writes these.
  private String lastLoggedState = "";
  private long lastLoggedSnapshot = 0;

  /** A connected client: replies are written back on the connection the request came in on. */
  private static final class ClientConnection {
    private final Socket socket;
    private final DataOutputStream out;

    ClientConnection(Socket socket) throws IOException {
      this.socket = socket;
      this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
    }

    /**
     * Writes a reply. Called from the event loop; a client that stops reading could block it, so a
     * failed or slow connection is closed (clients in this project always read their replies).
     */
    synchronized void send(byte[] payload) {
      try {
        Frames.write(out, payload);
        out.flush();
      } catch (IOException e) {
        try {
          socket.close();
        } catch (IOException ignored) {
          // already closed
        }
      }
    }
  }

  private NodeRuntime(int nodeId, ClusterConfig cluster, Path dataDir, Settings settings)
      throws IOException {
    this.nodeId = nodeId;
    this.cluster = cluster;
    this.maxBatch = settings.maxBatch();
    WireCodec.warmUp(); // before the election timer starts (see warmUp)
    this.storage = new GroupCommitStorage(FileStorage.open(dataDir));
    RaftConfig config =
        RaftConfig.withDefaults(nodeId, cluster.ids()).withSnapshotEvery(settings.snapshotEvery());
    Random random = new Random(); // real nodes want different timeouts every run
    RandomSource randomSource = (min, max) -> min + random.nextLong(max - min);
    this.server =
        new KvServer(config, storage, randomSource, new KvStateMachine(), applied -> {}, 0);
    this.serverSocket = new ServerSocket();
    serverSocket.setReuseAddress(true);
    serverSocket.bind(new InetSocketAddress(cluster.address(nodeId).port()));
    for (int peer : config.peers()) {
      peers.put(
          peer,
          new PeerLink(nodeId, peer, cluster.address(peer), settings.reconnectMaxBackoffMillis()));
    }
    this.loopThread = new Thread(this::eventLoop, "event-loop-" + nodeId);
    this.acceptThread = new Thread(this::acceptConnections, "acceptor-" + nodeId);
    acceptThread.setDaemon(true);
  }

  /** Opens storage, listens on this node's port, connects to the peers and starts the loop. */
  public static NodeRuntime start(
      int nodeId, ClusterConfig cluster, Path dataDir, Settings settings) throws IOException {
    NodeRuntime runtime = new NodeRuntime(nodeId, cluster, dataDir, settings);
    for (PeerLink link : runtime.peers.values()) {
      link.start();
    }
    runtime.acceptThread.start();
    runtime.loopThread.start();
    return runtime;
  }

  /** Milliseconds since this runtime started, from a monotonic clock. */
  private long now() {
    return (System.nanoTime() - startNanos) / 1_000_000;
  }

  // ---- The event loop ---------------------------------------------------------------------------

  private void eventLoop() {
    // The Raft code was created with now = 0, so its first election deadline is 150-300 ms after
    // time 0. Time 0 must therefore be the moment this node can hear its leader, not the moment
    // it started loading: loading a long log file took up to 3 s, and with the clock started then,
    // every restarted node began an election on its very first tick (BUILD_LOG Phase 8).
    startNanos = System.nanoTime();
    long nextTick = 0;
    try {
      while (running) {
        List<Envelope> outgoing = new ArrayList<>();
        // Wait for an event or the next tick, then take every event already waiting (up to
        // maxBatch): under load many requests arrive together and share one sync.
        Incoming event = events.poll(Math.max(0, nextTick - now()), TimeUnit.MILLISECONDS);
        long batchStart = System.nanoTime();
        int handled = 0;
        while (event != null) {
          outgoing.addAll(handle(event, now()));
          event = ++handled < maxBatch ? events.poll() : null;
        }
        long now = now();
        if (now >= nextTick) {
          outgoing.addAll(server.onTick(now));
          nextTick = now + TICK_MILLIS;
        }
        long syncStart = System.nanoTime();
        storage.commit(); // persist before replying: one fsync for the whole batch
        long sendStart = System.nanoTime();
        route(outgoing);
        logSlowBatch(handled, batchStart, syncStart, sendStart, System.nanoTime());
        logStateChanges();
      }
    } catch (InterruptedException e) {
      // close() interrupts the loop
    } catch (RuntimeException e) {
      // A bug or a storage failure: stop rather than continue in an unknown state.
      System.err.println("node " + nodeId + ": fatal error in the event loop: " + e);
      e.printStackTrace();
      running = false;
    } finally {
      shutDownConnections();
      storage.close();
      stopped.countDown();
    }
  }

  /** Hands one event to the server; returns what should be sent once the batch is durable. */
  private List<Envelope> handle(Incoming event, long now) {
    return switch (event.message()) {
      case RaftMessage message when peers.containsKey(event.from()) ->
          server.onMessage(event.from(), message, now);
      case ClientRequest request -> server.onMessage(event.from(), request, now);
      case StatusRequest ignored -> List.of(new Envelope(event.from(), status()));
      default -> List.of(); // nothing else is expected from a connection after its Hello
    };
  }

  /** Sends each envelope to the peer or client connection it is addressed to. */
  private void route(List<Envelope> envelopes) {
    for (Envelope envelope : envelopes) {
      PeerLink peer = peers.get(envelope.to());
      if (peer != null) {
        peer.send(WireCodec.encode(envelope.message()));
      } else {
        reply(envelope.to(), envelope.message());
      }
    }
  }

  private void reply(int clientConnection, Object message) {
    ClientConnection client = clients.get(clientConnection);
    if (client != null) { // the client may have gone; then the reply is dropped
      client.send(WireCodec.encode(message));
    }
  }

  private StatusReply status() {
    RaftNode raft = server.raft();
    return new StatusReply(
        nodeId,
        raft.role().name(),
        raft.currentTerm(),
        raft.leaderId(),
        raft.log().lastIndex(),
        raft.commitIndex(),
        raft.lastApplied(),
        raft.log().snapshotIndex());
  }

  /**
   * Prints a line when one turn of the event loop took over 100 ms: something (the disk, a
   * snapshot, garbage collection, a slow client socket) held up every message on this node.
   */
  private void logSlowBatch(int inputs, long start, long syncStart, long sendStart, long end) {
    if (end - start > 100_000_000L) {
      System.out.printf(
          "node %d: slow batch at t=%d ms (%s): %d inputs; handling %d ms, sync %d ms,"
              + " sending %d ms%n",
          nodeId,
          now(),
          LocalTime.now(),
          inputs,
          (syncStart - start) / 1_000_000,
          (sendStart - syncStart) / 1_000_000,
          (end - sendStart) / 1_000_000);
    }
  }

  /** Prints a line whenever this node's role, term or snapshot changes, for the logs. */
  private void logStateChanges() {
    RaftNode raft = server.raft();
    String state = raft.role() + " in term " + raft.currentTerm();
    if (!state.equals(lastLoggedState)) {
      lastLoggedState = state;
      System.out.println("node " + nodeId + ": " + state + " (t=" + now() + " ms)");
    }
    long snapshotIndex = raft.log().snapshotIndex();
    if (snapshotIndex != lastLoggedSnapshot) {
      lastLoggedSnapshot = snapshotIndex;
      System.out.printf(
          "node %d: snapshot up to index %d (t=%d ms, %s)%n",
          nodeId, snapshotIndex, now(), LocalTime.now());
    }
  }

  // ---- Incoming connections ---------------------------------------------------------------------

  private void acceptConnections() {
    while (running) {
      try {
        Socket socket = serverSocket.accept();
        socket.setTcpNoDelay(true);
        openSockets.put(socket, Boolean.TRUE);
        Thread reader = new Thread(() -> serve(socket), "reader-" + nodeId);
        reader.setDaemon(true);
        reader.start();
      } catch (IOException e) {
        return; // the server socket was closed
      }
    }
  }

  /** Reads the Hello, then every frame of one connection, and queues them for the event loop. */
  private void serve(Socket socket) {
    int connectionId = -1;
    try (socket) {
      DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
      byte[] first = Frames.read(in);
      if (first == null || !(WireCodec.decode(first) instanceof Hello hello)) {
        return;
      }
      if (Hello.PEER.equals(hello.kind()) && peers.containsKey(hello.nodeId())) {
        connectionId = hello.nodeId();
      } else if (Hello.CLIENT.equals(hello.kind())) {
        connectionId = nextClientId.getAndIncrement();
        clients.put(connectionId, new ClientConnection(socket));
      } else {
        return;
      }
      while (running) {
        byte[] frame = Frames.read(in);
        if (frame == null) {
          return;
        }
        events.add(new Incoming(connectionId, WireCodec.decode(frame)));
      }
    } catch (IOException | IllegalArgumentException e) {
      // connection lost, or a frame we could not understand: drop the connection
    } finally {
      openSockets.remove(socket);
      if (connectionId >= FIRST_CLIENT_CONNECTION_ID) {
        clients.remove(connectionId);
      }
    }
  }

  // ---- Stopping ---------------------------------------------------------------------------------

  /**
   * Stops the node: no more input, every connection closed, storage closed. Like a crash, except
   * that whatever was synced is all that survives anyway (nothing is flushed on the way out).
   */
  @Override
  public void close() {
    running = false;
    loopThread.interrupt();
    awaitStop();
  }

  /** Blocks until the event loop has ended (after {@link #close()} or a fatal error). */
  public void awaitStop() {
    try {
      stopped.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void shutDownConnections() {
    try {
      serverSocket.close();
    } catch (IOException ignored) {
      // already closed
    }
    for (PeerLink link : peers.values()) {
      link.close();
    }
    for (Socket socket : openSockets.keySet()) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // already closed
      }
    }
  }

  public int nodeId() {
    return nodeId;
  }

  public ClusterConfig cluster() {
    return cluster;
  }
}
