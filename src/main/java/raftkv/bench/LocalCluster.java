package raftkv.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;
import raftkv.net.ClusterConfig;
import raftkv.net.KvClient;
import raftkv.net.StatusReply;

/**
 * A cluster of real node processes on localhost, started and killed by the benchmarks. Each node is
 * a separate JVM ({@code raftkv.net.NodeMain}) with its own data directory, and {@link #kill(int)}
 * sends it SIGKILL: no shutdown code runs, exactly like a crash.
 *
 * <p>Used by {@link LoadBench}, {@link FailoverBench} and {@link ClusterCheck}. Logs go to {@code
 * run/<name>/node-N.log}; data to {@code run/<name>/node-N/}. Everything is deleted at the start.
 */
public final class LocalCluster implements AutoCloseable {
  private final ClusterConfig cluster;
  private final Path root;
  private final long snapshotEvery;
  private final TreeMap<String, String> nodeOptions = new TreeMap<>();
  private final TreeMap<Integer, Process> processes = new TreeMap<>();

  public LocalCluster(String name, int size, int basePort, long snapshotEvery) throws IOException {
    StringBuilder spec = new StringBuilder();
    for (int id = 0; id < size; id++) {
      spec.append(id == 0 ? "" : ",").append(id).append("=127.0.0.1:").append(basePort + id);
    }
    this.cluster = ClusterConfig.parse(spec.toString());
    this.root = Path.of("run", name);
    this.snapshotEvery = snapshotEvery;
    deleteRecursively(root);
    Files.createDirectories(root);
  }

  /** Passes {@code --name value} to every node started from now on (see {@code NodeMain}). */
  public LocalCluster nodeOption(String name, Object value) {
    nodeOptions.put(name, String.valueOf(value));
    return this;
  }

  public ClusterConfig config() {
    return cluster;
  }

  /** Starts every node. */
  public void startAll() throws IOException {
    for (int id : cluster.ids()) {
      start(id);
    }
  }

  /** Starts (or restarts) node {@code id} as a new JVM, with the same data directory. */
  public void start(int id) throws IOException {
    String java = ProcessHandle.current().info().command().orElse("java");
    List<String> command =
        new ArrayList<>(
            List.of(
                java,
                "-Xmx256m",
                "-cp",
                System.getProperty("java.class.path"),
                "raftkv.net.NodeMain",
                "--id",
                String.valueOf(id),
                "--cluster",
                cluster.toString(),
                "--data",
                root.resolve("node-" + id).toString(),
                "--snapshot-every",
                String.valueOf(snapshotEvery)));
    for (var option : nodeOptions.entrySet()) {
      command.add("--" + option.getKey());
      command.add(option.getValue());
    }
    ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
    builder.redirectOutput(
        ProcessBuilder.Redirect.appendTo(root.resolve("node-" + id + ".log").toFile()));
    processes.put(id, builder.start());
  }

  /** SIGKILL: the process dies at once, with no chance to flush or say goodbye. */
  public void kill(int id) throws InterruptedException {
    Process process = processes.remove(id);
    if (process != null) {
      process.destroyForcibly();
      process.waitFor();
    }
  }

  public boolean isRunning(int id) {
    Process process = processes.get(id);
    return process != null && process.isAlive();
  }

  /** The status of every running node that answers (nodes that do not answer are left out). */
  public TreeMap<Integer, StatusReply> statuses() {
    TreeMap<Integer, StatusReply> result = new TreeMap<>();
    for (int id : processes.keySet()) {
      try {
        result.put(id, KvClient.status(cluster, id, 300));
      } catch (IOException e) {
        // not up yet, or cut off
      }
    }
    return result;
  }

  /** The node that reports itself leader with the highest term, or -1. */
  public int leader() {
    return leaderIn(statuses());
  }

  private static int leaderIn(TreeMap<Integer, StatusReply> statuses) {
    int leader = -1;
    long term = -1;
    for (StatusReply status : statuses.values()) {
      if (status.role().equals("LEADER") && status.term() > term) {
        leader = status.nodeId();
        term = status.term();
      }
    }
    return leader;
  }

  /** Waits until some node is leader; returns it. */
  public int awaitLeader(long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000;
    while (System.nanoTime() < deadline) {
      int leader = leader();
      if (leader >= 0) {
        return leader;
      }
      Thread.sleep(20);
    }
    throw new IllegalStateException("no leader within " + timeoutMillis + " ms");
  }

  /**
   * Waits until every running node has applied everything the leader had committed when this was
   * called. The target is read once, on purpose: while a client keeps writing, the leader's commit
   * index keeps moving, and a moving target can stay one entry ahead of the followers for good.
   * (That is how the first failover runs failed: node 0 at 12,077 applied, the leader at 12,078
   * committed, for 30 s, in a healthy cluster.)
   */
  public void awaitCaughtUp(long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000;
    long target = -1;
    TreeMap<Integer, StatusReply> statuses = new TreeMap<>();
    while (System.nanoTime() < deadline) {
      statuses = statuses();
      if (target < 0) {
        int leader = leaderIn(statuses);
        target = leader < 0 ? -1 : statuses.get(leader).commitIndex();
      }
      if (target >= 0 && statuses.size() == processes.size()) {
        boolean allThere = true;
        for (StatusReply status : statuses.values()) {
          allThere &= status.lastApplied() >= target;
        }
        if (allThere) {
          return;
        }
      }
      Thread.sleep(20);
    }
    throw new IllegalStateException(
        "nodes did not reach applied index "
            + target
            + " within "
            + timeoutMillis
            + " ms: "
            + statuses.values());
  }

  @Override
  public void close() throws InterruptedException {
    for (int id : new ArrayList<>(processes.keySet())) {
      kill(id);
    }
  }

  private static void deleteRecursively(Path path) throws IOException {
    if (!Files.exists(path)) {
      return;
    }
    try (Stream<Path> paths = Files.walk(path)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }
  }
}
