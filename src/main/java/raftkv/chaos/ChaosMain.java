package raftkv.chaos;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import raftkv.check.ChaosRun;
import raftkv.sim.KvCluster;
import raftkv.sim.Trace;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs chaos seeds from the command line; started by {@code ./gradlew simulate}.
 *
 * <pre>
 *   ./gradlew simulate -Pseeds=10000                  seeds 1..10000 on every CPU
 *   ./gradlew simulate -Pseed=42 -Ptrace              one seed, trace written to traces/
 *   ./gradlew simulate -Pseeds=500 -Pmutation=local-reads    find seeds that catch a bug
 *   options: -Pfirst=K (start at seed K), -Pthreads=T, -Pout=results.json
 * </pre>
 *
 * <p>Every seed is an independent, deterministic, single-threaded simulation ({@link ChaosRun}), so
 * running seeds on several threads at once changes nothing about any one seed. This driver is the
 * only place that uses threads and the wall clock, and it lives outside the deterministic packages
 * for that reason (ADR 0009).
 */
public final class ChaosMain {

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  /** One seed's outcome and how long its two halves took. */
  private record Timed(ChaosRun.Outcome outcome, long simulateNanos, long checkNanos) {}

  private ChaosMain() {}

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = parse(args);
    String mutation = options.getOrDefault("mutation", "none");
    KvCluster.Bugs bugs = KvCluster.Bugs.named(mutation);
    int exitCode;
    if (options.containsKey("seed")) {
      exitCode = runOne(Long.parseLong(options.get("seed")), mutation, bugs, options);
    } else {
      long first = Long.parseLong(options.getOrDefault("first", "1"));
      long count = Long.parseLong(options.getOrDefault("seeds", "100"));
      int threads =
          Integer.parseInt(
              options.getOrDefault(
                  "threads", String.valueOf(Runtime.getRuntime().availableProcessors())));
      exitCode = runMany(first, count, threads, mutation, bugs, options.get("out"));
    }
    System.exit(exitCode);
  }

  /** Accepts {@code --name=value} and {@code --name} (which means "true"). */
  private static TreeMap<String, String> parse(String[] args) {
    TreeMap<String, String> options = new TreeMap<>();
    for (String arg : args) {
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("expected --name=value, got " + arg);
      }
      String body = arg.substring(2);
      int equals = body.indexOf('=');
      if (equals < 0) {
        options.put(body, "true");
      } else {
        options.put(body.substring(0, equals), body.substring(equals + 1));
      }
    }
    return options;
  }

  private static int runOne(
      long seed, String mutation, KvCluster.Bugs bugs, TreeMap<String, String> options)
      throws IOException {
    boolean writeTrace = options.containsKey("trace");
    Path tracePath = Path.of("traces", "seed-" + seed + suffix(mutation) + ".jsonl");
    ChaosRun.Outcome outcome;
    String hash;
    long lines;
    if (writeTrace) {
      Files.createDirectories(tracePath.getParent());
      try (BufferedWriter out = Files.newBufferedWriter(tracePath, StandardCharsets.UTF_8)) {
        Trace trace = Trace.writingTo(out);
        outcome = ChaosRun.run(seed, bugs, trace);
        hash = trace.hash();
        lines = trace.lineCount();
      }
    } else {
      Trace trace = Trace.hashing();
      outcome = ChaosRun.run(seed, bugs, trace);
      hash = trace.hash();
      lines = trace.lineCount();
    }
    System.out.println("seed " + seed + " (mutation: " + mutation + ")");
    System.out.println("scenario: " + outcome.scenario().describe());
    System.out.printf(
        "operations: %d invoked, %d returned; %d crashes, %d partitions, %d client retries%n",
        outcome.operations(),
        outcome.completed(),
        outcome.crashes(),
        outcome.partitions(),
        outcome.clientRetries());
    System.out.printf(
        "snapshots: %d taken, %d installed; longest log after a snapshot: %d entries%n",
        outcome.snapshotsTaken(), outcome.snapshotsInstalled(), outcome.longestLog());
    System.out.println("trace: " + lines + " lines, sha256 " + hash);
    if (writeTrace) {
      System.out.println("trace written to " + tracePath.toAbsolutePath());
    }
    if (outcome.passed()) {
      System.out.println("PASS: invariants held at every step; history is linearizable");
      return 0;
    }
    System.out.println("FAIL (" + outcome.failureKind() + "): " + outcome.failure());
    return 1;
  }

  private static int runMany(
      long first, long count, int threads, String mutation, KvCluster.Bugs bugs, String out)
      throws InterruptedException, ExecutionException, IOException {
    System.out.printf(
        "running seeds %d..%d on %d threads (mutation: %s)%n",
        first, first + count - 1, threads, mutation);
    long start = System.nanoTime();
    List<Timed> results = new ArrayList<>();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Timed>> futures = new ArrayList<>();
      for (long seed = first; seed < first + count; seed++) {
        long s = seed;
        futures.add(pool.submit(() -> runTimed(s, bugs)));
      }
      for (Future<Timed> future : futures) {
        results.add(future.get()); // in seed order
        if (results.size() % 1000 == 0) {
          System.out.printf("  %d seeds done%n", results.size());
        }
      }
    } finally {
      pool.shutdown();
    }
    double seconds = (System.nanoTime() - start) / 1e9;
    ObjectNode summary = summarize(results, first, count, threads, mutation, seconds);
    printSummary(summary, results, mutation);
    if (out != null) {
      Path path = Path.of(out);
      if (path.getParent() != null) {
        Files.createDirectories(path.getParent());
      }
      Files.writeString(path, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
      System.out.println("summary written to " + path.toAbsolutePath());
    }
    return summary.get("failures").asInt() == 0 ? 0 : 1;
  }

  private static Timed runTimed(long seed, KvCluster.Bugs bugs) {
    long t0 = System.nanoTime();
    ChaosRun.Simulation simulation = ChaosRun.simulate(seed, bugs, Trace.off());
    long t1 = System.nanoTime();
    ChaosRun.Outcome outcome = ChaosRun.check(simulation);
    long t2 = System.nanoTime();
    return new Timed(outcome, t1 - t0, t2 - t1);
  }

  private static ObjectNode summarize(
      List<Timed> results, long first, long count, int threads, String mutation, double seconds) {
    long operations = 0;
    long completed = 0;
    long crashes = 0;
    long partitions = 0;
    long retries = 0;
    long steps = 0;
    long snapshotsTaken = 0;
    long snapshotsInstalled = 0;
    long seedsWithSnapshots = 0;
    Timed longestLog = null;
    Timed largestHistory = null;
    Timed largestKeyHistory = null;
    Timed slowestCheck = null;
    ArrayNode failures = JSON.createArrayNode();
    TreeMap<String, Integer> failuresByKind = new TreeMap<>();
    for (Timed timed : results) {
      ChaosRun.Outcome o = timed.outcome();
      operations += o.operations();
      completed += o.completed();
      crashes += o.crashes();
      partitions += o.partitions();
      retries += o.clientRetries();
      steps += o.steps();
      snapshotsTaken += o.snapshotsTaken();
      snapshotsInstalled += o.snapshotsInstalled();
      if (o.scenario().snapshotEvery() > 0) {
        seedsWithSnapshots++;
        if (longestLog == null || o.longestLog() > longestLog.outcome().longestLog()) {
          longestLog = timed;
        }
      }
      if (largestHistory == null || o.operations() > largestHistory.outcome().operations()) {
        largestHistory = timed;
      }
      if (largestKeyHistory == null
          || o.largestKeyHistory() > largestKeyHistory.outcome().largestKeyHistory()) {
        largestKeyHistory = timed;
      }
      if (slowestCheck == null || timed.checkNanos() > slowestCheck.checkNanos()) {
        slowestCheck = timed;
      }
      if (!o.passed()) {
        failuresByKind.merge(o.failureKind().name(), 1, Integer::sum);
        if (failures.size() < 20) {
          ObjectNode failure = failures.addObject();
          failure.put("seed", o.seed());
          failure.put("kind", o.failureKind().name());
          failure.put("message", o.failure());
          failure.put("replay", replayCommand(o.seed(), mutation));
        }
      }
    }
    ObjectNode summary = JSON.createObjectNode();
    summary.put("first_seed", first);
    summary.put("seeds", count);
    summary.put("mutation", mutation);
    summary.put("threads", threads);
    summary.put("wall_clock_seconds", Math.round(seconds * 10) / 10.0);
    summary.put("failures", failuresByKind.values().stream().mapToInt(Integer::intValue).sum());
    ObjectNode byKind = summary.putObject("failures_by_kind");
    failuresByKind.forEach(byKind::put);
    summary.set("first_failures", failures);
    summary.put("operations_invoked", operations);
    summary.put("operations_returned", completed);
    summary.put("crashes_injected", crashes);
    summary.put("partitions_injected", partitions);
    summary.put("client_retries", retries);
    summary.put("simulator_steps", steps);
    summary.put("simulated_seconds_per_seed", ChaosRun.RUN_END_MILLIS / 1000);
    summary.put("seeds_with_snapshots", seedsWithSnapshots);
    summary.put("snapshots_taken", snapshotsTaken);
    summary.put("snapshots_installed", snapshotsInstalled);
    if (longestLog != null) {
      ObjectNode longest = summary.putObject("longest_log_with_snapshots");
      longest.put("seed", longestLog.outcome().seed());
      longest.put("entries", longestLog.outcome().longestLog());
      longest.put("snapshot_every", longestLog.outcome().scenario().snapshotEvery());
    }
    ObjectNode largest = summary.putObject("largest_history");
    largest.put("seed", largestHistory.outcome().seed());
    largest.put("operations", largestHistory.outcome().operations());
    largest.put("check_millis", millis(largestHistory.checkNanos()));
    ObjectNode largestKey = summary.putObject("largest_single_key_history");
    largestKey.put("seed", largestKeyHistory.outcome().seed());
    largestKey.put("operations", largestKeyHistory.outcome().largestKeyHistory());
    largestKey.put("check_millis", millis(largestKeyHistory.checkNanos()));
    ObjectNode slowest = summary.putObject("slowest_check");
    slowest.put("seed", slowestCheck.outcome().seed());
    slowest.put("operations", slowestCheck.outcome().operations());
    slowest.put("check_millis", millis(slowestCheck.checkNanos()));
    slowest.put("search_steps", slowestCheck.outcome().checkerSteps());
    summary.put("java", System.getProperty("java.version"));
    summary.put("cpus", Runtime.getRuntime().availableProcessors());
    return summary;
  }

  private static void printSummary(ObjectNode summary, List<Timed> results, String mutation) {
    int failures = summary.get("failures").asInt();
    System.out.printf(
        "%d seeds in %.1f s: %d failed %s%n",
        results.size(),
        summary.get("wall_clock_seconds").asDouble(),
        failures,
        summary.get("failures_by_kind"));
    System.out.printf(
        "operations: %d invoked, %d returned; %d crashes, %d partitions, %d client retries%n",
        summary.get("operations_invoked").asLong(),
        summary.get("operations_returned").asLong(),
        summary.get("crashes_injected").asLong(),
        summary.get("partitions_injected").asLong(),
        summary.get("client_retries").asLong());
    System.out.printf(
        "snapshots: %d taken, %d installed in %d seeds with snapshots; longest log: %s%n",
        summary.get("snapshots_taken").asLong(),
        summary.get("snapshots_installed").asLong(),
        summary.get("seeds_with_snapshots").asLong(),
        summary.get("longest_log_with_snapshots"));
    System.out.println("largest history: " + summary.get("largest_history"));
    System.out.println("largest single-key history: " + summary.get("largest_single_key_history"));
    System.out.println("slowest check: " + summary.get("slowest_check"));
    for (Timed timed : results) {
      ChaosRun.Outcome o = timed.outcome();
      if (!o.passed()) {
        System.out.println("FIRST FAILURE: seed " + o.seed() + " (" + o.failureKind() + ")");
        System.out.println("  " + o.failure());
        System.out.println("  replay: " + replayCommand(o.seed(), mutation));
        break;
      }
    }
  }

  private static String replayCommand(long seed, String mutation) {
    return "./gradlew simulate -Pseed="
        + seed
        + " -Ptrace"
        + (mutation.equals("none") ? "" : " -Pmutation=" + mutation);
  }

  private static String suffix(String mutation) {
    return mutation.equals("none") ? "" : "-" + mutation;
  }

  private static double millis(long nanos) {
    return Math.round(nanos / 1e4) / 100.0;
  }
}
