package raftkv.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import raftkv.core.RaftConfig;
import raftkv.net.KvClient;
import raftkv.net.NodeRuntime;
import raftkv.net.Options;
import raftkv.net.StatusReply;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Leader failover time on a real 3-node cluster: a client writes continuously; the leader process
 * is killed with SIGKILL; the stall is the time from the kill to the first write acknowledged by
 * another node. The killed node is restarted and allowed to catch up before the next kill.
 *
 * <p>It also counts terms: a kill should cost about one election, and a restart none. A restart
 * that raises the term means the returning node started an election (it did not hear from the
 * leader in time) and forced the leader to step down. {@code -Preconnect-max-ms=1000} runs the
 * nodes with the old 1 s reconnect cap that caused exactly that (see {@code PeerLink}).
 *
 * <pre>
 *   ./gradlew failover -Pkills=25 -Pout=bench/results/failover.json
 *   ./gradlew failover -Pkills=25 -Preconnect-max-ms=1000 -Pout=bench/results/failover-reconnect-1000ms.json
 * </pre>
 */
public final class FailoverBench {
  static final long CLIENT_ATTEMPT_TIMEOUT_MILLIS = 100;

  private FailoverBench() {}

  /** What the writer thread shares with the main thread. */
  private static final class Writer implements Runnable {
    private final KvClient client;
    private volatile boolean running = true;
    // The latest acknowledged write: when, and which node answered. Written by the writer only.
    private final AtomicLong lastAckNanos = new AtomicLong();
    private volatile int lastAckBy = -1;
    private long writes = 0;

    Writer(KvClient client) {
      this.client = client;
    }

    @Override
    public void run() {
      while (running) {
        try {
          client.put("failover", Long.toString(++writes));
          lastAckBy = client.lastServedBy();
          lastAckNanos.set(System.nanoTime());
        } catch (KvClient.Unavailable e) {
          // keep trying; the stall measurement covers it
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = Options.parse(args);
    int kills = Integer.parseInt(options.getOrDefault("kills", "25"));
    int port = Integer.parseInt(options.getOrDefault("port", "17200"));
    String out = options.getOrDefault("out", Results.SCRATCH_DIR + "failover.json");
    long reconnectMaxMillis =
        Long.parseLong(
            options.getOrDefault(
                "reconnect-max-ms",
                String.valueOf(NodeRuntime.Settings.DEFAULTS.reconnectMaxBackoffMillis())));

    List<Double> stalls = new ArrayList<>();
    ArrayNode details = Results.JSON.createArrayNode();
    int restartsWithElection = 0;
    try (LocalCluster cluster =
            new LocalCluster("failover", 3, port, 10_000)
                .nodeOption("reconnect-max-ms", reconnectMaxMillis);
        KvClient client =
            new KvClient(
                cluster.config(), "failover-writer", CLIENT_ATTEMPT_TIMEOUT_MILLIS, 60_000)) {
      Results.SleepWatch sleepWatch = new Results.SleepWatch();
      cluster.startAll();
      cluster.awaitLeader(20_000);
      Writer writer = new Writer(client);
      Thread writerThread = new Thread(writer, "failover-writer");
      writerThread.setDaemon(true); // if the benchmark fails, the JVM must still exit
      writerThread.start();

      ObjectNode previous = null;
      for (int kill = 1; kill <= kills + 1; kill++) {
        cluster.awaitCaughtUp(30_000);
        Thread.sleep(1_000); // a steady state with writes flowing
        int leader = cluster.awaitLeader(10_000);
        long termBefore = termOf(cluster, leader);
        if (previous != null) {
          // Did the node restarted after the previous kill start an election when it came back?
          previous.put("term_after_restart", termBefore);
          if (termBefore > previous.get("term_after_failover").asLong()) {
            restartsWithElection++;
          }
        }
        if (kill > kills) {
          break; // this last round only checked the last restart
        }
        long killedAt = System.nanoTime();
        cluster.kill(leader);
        // Wait for a write that completed after the kill and was answered by another node.
        while (!(writer.lastAckNanos.get() > killedAt && writer.lastAckBy != leader)) {
          Thread.sleep(1);
        }
        double stallMillis = (writer.lastAckNanos.get() - killedAt) / 1e6;
        int newLeader = writer.lastAckBy;
        long termAfter = termOf(cluster, newLeader);
        stalls.add(stallMillis);
        ObjectNode detail = details.addObject();
        detail.put("kill", kill);
        detail.put("killed_leader", leader);
        detail.put("new_leader", newLeader);
        detail.put("stall_ms", Math.round(stallMillis * 100) / 100.0);
        detail.put("term_before", termBefore);
        detail.put("term_after_failover", termAfter);
        previous = detail;
        System.out.printf(
            "kill %2d: leader %d (term %d) killed, writes resumed on node %d (term %d) after %.1f"
                + " ms%n",
            kill, leader, termBefore, newLeader, termAfter, stallMillis);
        cluster.start(leader); // it rejoins as a follower and catches up
      }
      writer.running = false;
      writerThread.join(5_000);

      List<Double> sorted = new ArrayList<>(stalls);
      sorted.sort(Double::compare);
      ObjectNode result = Results.newResult("failover");
      result.put("nodes", 3);
      result.put("kills", kills);
      ObjectNode stall = result.putObject("stall_ms");
      stall.put("median", round(percentile(sorted, 50)));
      stall.put("p95", round(percentile(sorted, 95)));
      stall.put("min", round(sorted.getFirst()));
      stall.put("max", round(sorted.getLast()));
      stall.put(
          "mean", round(sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
      result.put("writes_total", writer.writes);
      result.put("restarts_followed_by_an_election", restartsWithElection);
      result.put(
          "method",
          "one client writes back to back; SIGKILL the leader; stall = time from the kill to the"
              + " first write acknowledged by another node; the killed node is restarted and"
              + " caught up before the next kill");
      ObjectNode settings = result.putObject("settings");
      settings.put(
          "election_timeout_ms",
          RaftConfig.DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS
              + "-"
              + RaftConfig.DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS);
      settings.put("heartbeat_ms", RaftConfig.DEFAULT_HEARTBEAT_INTERVAL_MILLIS);
      settings.put("client_attempt_timeout_ms", CLIENT_ATTEMPT_TIMEOUT_MILLIS);
      settings.put("peer_reconnect_max_backoff_ms", reconnectMaxMillis);
      settings.put("network", "localhost TCP");
      sleepWatch.close();
      sleepWatch.requireAwake("failover run");
      // The longest the benchmark process itself went without running (see Results.SleepWatch).
      result.put("longest_benchmark_pause_ms", sleepWatch.longestGapMillis());
      result.set("kills_detail", details);
      System.out.println("stall (ms): " + stall);
      Results.write(result, out);
    }
  }

  /** The node's current term, asking it directly; retries briefly if it does not answer. */
  private static long termOf(LocalCluster cluster, int node) throws InterruptedException {
    for (int attempt = 0; attempt < 50; attempt++) {
      StatusReply status = cluster.statuses().get(node);
      if (status != null) {
        return status.term();
      }
      Thread.sleep(20);
    }
    throw new IllegalStateException("node " + node + " does not answer status requests");
  }

  /** Nearest-rank percentile of sorted values. */
  static double percentile(List<Double> sorted, double percent) {
    int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
    return sorted.get(Math.max(0, rank - 1));
  }

  private static double round(double value) {
    return Math.round(value * 10) / 10.0;
  }
}
