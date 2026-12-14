package raftkv.bench;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.HdrHistogram.Histogram;
import raftkv.core.RaftConfig;
import raftkv.kv.Op;
import raftkv.net.KvClient;
import raftkv.net.NodeRuntime;
import raftkv.net.Options;
import tools.jackson.databind.node.ObjectNode;

/**
 * Throughput and latency of a real local cluster: starts N node processes, runs C concurrent
 * clients (one thread and one {@link KvClient} each, one request at a time) doing a mix of GET and
 * PUT for a warm-up period and then a measured period, and records every measured request's latency
 * in an HdrHistogram.
 *
 * <pre>
 *   ./gradlew bench -Pnodes=3 -Pclients=16 -Pseconds=30 -Pout=bench/results/load-3-nodes.json
 * </pre>
 *
 * {@code -Pmax-batch=1} turns group commit off (one fsync per input), to measure what it buys. Each
 * configuration runs {@code -Prepeat} times (3 by default), each on a fresh cluster; the run with
 * the median throughput is reported and every run is kept in the results file.
 */
public final class LoadBench {
  static final int KEYS = 1_000;
  static final int VALUE_BYTES = 32;
  static final long DEFAULT_SNAPSHOT_EVERY = 10_000;

  private LoadBench() {}

  /** Counts shared by every client thread. */
  private static final class Totals {
    final AtomicLong errors = new AtomicLong();
    final AtomicLong retries = new AtomicLong();
    final AtomicLong redirects = new AtomicLong();
    final AtomicLong timeouts = new AtomicLong();
    final AtomicLong connectionErrors = new AtomicLong();
  }

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = Options.parse(args);
    int nodes = Integer.parseInt(options.getOrDefault("nodes", "3"));
    int clients = Integer.parseInt(options.getOrDefault("clients", "16"));
    int seconds = Integer.parseInt(options.getOrDefault("seconds", "30"));
    int warmup = Integer.parseInt(options.getOrDefault("warmup", "5"));
    int port = Integer.parseInt(options.getOrDefault("port", "17100"));
    long snapshotEvery =
        Long.parseLong(
            options.getOrDefault("snapshot-every", String.valueOf(DEFAULT_SNAPSHOT_EVERY)));
    int maxBatch =
        Integer.parseInt(
            options.getOrDefault(
                "max-batch", String.valueOf(NodeRuntime.Settings.DEFAULTS.maxBatch())));
    String out = options.getOrDefault("out", Results.SCRATCH_DIR + "load-" + nodes + "-nodes.json");

    int repeat = Integer.parseInt(options.getOrDefault("repeat", "3"));

    double fsyncMillis = Results.medianFsyncMillis();
    List<ObjectNode> runs = new ArrayList<>();
    for (int run = 1; run <= repeat; run++) {
      ObjectNode measured = runOnce(nodes, clients, seconds, warmup, port, snapshotEvery, maxBatch);
      measured.put("run", run);
      runs.add(measured);
      System.out.printf(
          "run %d of %d: %d ops/s, p50 %s ms, p99 %s ms, max %s ms%n",
          run,
          repeat,
          measured.get("throughput_ops_per_sec").asLong(),
          measured.get("latency_ms").get("p50").asString(),
          measured.get("latency_ms").get("p99").asString(),
          measured.get("latency_ms").get("max").asString());
    }

    // Report the run with the median throughput, and keep every run in the file: one laptop
    // run can be hit by a pause of the whole machine (seen: swapping), and picking the best run
    // would be cherry-picking.
    List<ObjectNode> byThroughput = new ArrayList<>(runs);
    byThroughput.sort((x, y) ->
        Long.compare(
            x.get("throughput_ops_per_sec").asLong(), y.get("throughput_ops_per_sec").asLong()));
    ObjectNode median = byThroughput.get(byThroughput.size() / 2);

    ObjectNode result = Results.newResult("load");
    result.put("nodes", nodes);
    result.put("clients", clients);
    result.put("warmup_seconds", warmup);
    result.put("measured_seconds", seconds);
    result.put("repetitions", repeat);
    result.put("reported_run", median.get("run").asInt());
    result.put("reported_as", "the run with the median throughput; every run is under \"runs\"");
    for (String field :
        List.of(
            "operations",
            "throughput_ops_per_sec",
            "latency_ms",
            "errors",
            "client_retries",
            "client_retries_by_reason",
            "longest_benchmark_pause_ms")) {
      result.set(field, median.get(field));
    }
    result.set("runs", Results.JSON.valueToTree(runs));
    result.put(
        "workload",
        "50% GET / 50% PUT, "
            + KEYS
            + " keys chosen uniformly, "
            + VALUE_BYTES
            + "-byte values; every request (reads too) goes through the log");
    ObjectNode settings = result.putObject("settings");
    settings.put(
        "fsync",
        maxBatch == 1
            ? "FileChannel.force(false) after every input, before any reply (no group commit)"
            : "FileChannel.force(false) once per batch of up to "
                + maxBatch
                + " inputs, before any reply (group commit)");
    settings.put("max_batch", maxBatch);
    settings.put("median_fsync_ms_on_this_disk", fsyncMillis);
    settings.put("snapshot_every_entries", snapshotEvery);
    settings.put(
        "election_timeout_ms",
        RaftConfig.DEFAULT_ELECTION_TIMEOUT_MIN_MILLIS
            + "-"
            + RaftConfig.DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS);
    settings.put("heartbeat_ms", RaftConfig.DEFAULT_HEARTBEAT_INTERVAL_MILLIS);
    settings.put("tick_ms", NodeRuntime.TICK_MILLIS);
    settings.put("node_heap", "-Xmx256m");
    settings.put("network", "localhost TCP, all nodes and clients on one machine");
    System.out.println(Results.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    Results.write(result, out);
  }

  /** Starts a fresh cluster, runs the clients, and returns what was measured. */
  private static ObjectNode runOnce(
      int nodes, int clients, int seconds, int warmup, int port, long snapshotEvery, int maxBatch)
      throws Exception {
    try (LocalCluster cluster =
        new LocalCluster("load-" + nodes, nodes, port, snapshotEvery)
            .nodeOption("max-batch", maxBatch)) {
      cluster.startAll();
      int leader = cluster.awaitLeader(20_000);
      System.out.printf(
          "%d nodes up, leader is node %d; %d clients, %d s warm-up, %d s measured%n",
          nodes, leader, clients, warmup, seconds);

      Results.SleepWatch sleepWatch = new Results.SleepWatch();
      long start = System.nanoTime();
      long measureFrom = start + TimeUnit.SECONDS.toNanos(warmup);
      long measureUntil = measureFrom + TimeUnit.SECONDS.toNanos(seconds);
      List<Histogram> histograms = new ArrayList<>();
      Totals totals = new Totals();
      List<Thread> threads = new ArrayList<>();
      for (int i = 0; i < clients; i++) {
        Histogram histogram = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
        histograms.add(histogram);
        int clientIndex = i;
        Thread thread =
            new Thread(
                () -> runClient(cluster, clientIndex, histogram, measureFrom, measureUntil, totals),
                "bench-client-" + i);
        threads.add(thread);
        thread.start();
      }
      for (Thread thread : threads) {
        thread.join();
      }
      sleepWatch.close();
      sleepWatch.requireAwake("load run");

      Histogram total = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
      for (Histogram histogram : histograms) {
        total.add(histogram);
      }
      ObjectNode result = Results.JSON.createObjectNode();
      result.put("operations", total.getTotalCount());
      result.put("throughput_ops_per_sec", Math.round(total.getTotalCount() / (double) seconds));
      ObjectNode latency = result.putObject("latency_ms");
      latency.put("p50", Results.millis(total.getValueAtPercentile(50), 1000));
      latency.put("p90", Results.millis(total.getValueAtPercentile(90), 1000));
      latency.put("p99", Results.millis(total.getValueAtPercentile(99), 1000));
      latency.put("p99_9", Results.millis(total.getValueAtPercentile(99.9), 1000));
      latency.put("max", Results.millis(total.getMaxValue(), 1000));
      latency.put("mean", Results.millis(total.getMean(), 1000));
      result.put("errors", totals.errors.get());
      result.put("client_retries", totals.retries.get());
      ObjectNode why = result.putObject("client_retries_by_reason");
      why.put("not_leader_redirect", totals.redirects.get());
      why.put("no_reply_within_1s", totals.timeouts.get());
      why.put("connection_error", totals.connectionErrors.get());
      // The longest the benchmark process itself went without running (see Results.SleepWatch).
      result.put("longest_benchmark_pause_ms", sleepWatch.longestGapMillis());
      return result;
    }
  }

  private static void runClient(
      LocalCluster cluster,
      int index,
      Histogram histogram,
      long measureFrom,
      long measureUntil,
      Totals totals) {
    Random random = new Random(index);
    byte[] valueBytes = new byte[VALUE_BYTES];
    try (KvClient client = new KvClient(cluster.config(), "bench-" + index, 1_000, 10_000)) {
      while (true) {
        long begin = System.nanoTime();
        if (begin >= measureUntil) {
          break;
        }
        String key = "key-" + random.nextInt(KEYS);
        try {
          if (random.nextBoolean()) {
            client.execute(Op.GET, key, null);
          } else {
            for (int i = 0; i < VALUE_BYTES; i++) {
              valueBytes[i] = (byte) ('a' + random.nextInt(26));
            }
            client.execute(
                Op.PUT, key, new String(valueBytes, java.nio.charset.StandardCharsets.US_ASCII));
          }
          long micros = (System.nanoTime() - begin) / 1_000;
          if (begin >= measureFrom) {
            histogram.recordValue(micros);
          }
          if (micros > 500_000) { // to match against the nodes' "slow batch" log lines
            System.out.printf(
                "slow request: client %d took %d ms, finished at %s, served by node %d%n",
                index, micros / 1_000, LocalTime.now(), client.lastServedBy());
          }
        } catch (KvClient.Unavailable e) {
          totals.errors.incrementAndGet();
        }
      }
      totals.retries.addAndGet(client.retries());
      totals.redirects.addAndGet(client.redirects());
      totals.timeouts.addAndGet(client.timeouts());
      totals.connectionErrors.addAndGet(client.connectionErrors());
    }
  }
}
