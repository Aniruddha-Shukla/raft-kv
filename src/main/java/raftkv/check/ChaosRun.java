package raftkv.check;

import java.util.List;
import java.util.TreeMap;
import raftkv.core.RaftNode;
import raftkv.kv.History;
import raftkv.sim.FaultInjector;
import raftkv.sim.KvCluster;
import raftkv.sim.NetworkConfig;
import raftkv.sim.RaftHost;
import raftkv.sim.SimKvClient;
import raftkv.sim.SimRandom;
import raftkv.sim.Simulator;
import raftkv.sim.StepListener;
import raftkv.sim.Trace;
import tools.jackson.databind.node.ObjectNode;

/**
 * One chaos run of the key-value store for one seed: a randomly shaped cluster and workload, a
 * hostile network, crashes, restarts and partitions; Raft's safety invariants are checked after
 * every simulator step, and the client history is checked for linearizability at the end.
 *
 * <p>Deterministic: the same seed (and mutations) gives the same run and the same trace. Called by
 * the {@code ./gradlew simulate} driver ({@code raftkv.chaos.ChaosMain}) and by the chaos and
 * mutation tests.
 *
 * <p>Swarm testing (as in Phase 3): every seed draws its own scenario, from cluster size and client
 * count to loss, duplication and how often servers crash, so that 10,000 seeds cover very different
 * kinds of runs rather than 10,000 variations of one.
 */
public final class ChaosRun {

  /** Faults are injected until this time; then the network heals and every server restarts. */
  public static final long FAULTS_END_MILLIS = 8_000;

  /** The run stops here. Operations still waiting for an answer stay "never returned". */
  public static final long RUN_END_MILLIS = 12_000;

  /** The shape of one run, drawn from the seed. */
  public record Scenario(
      int servers,
      int clients,
      NetworkConfig network,
      FaultInjector.Settings faults,
      SimKvClient.Settings clientSettings,
      long snapshotEvery) {

    /** A one-line description for reports. */
    public String describe() {
      return servers
          + " servers, "
          + clients
          + " clients, keys "
          + clientSettings.keys()
          + ", retry after "
          + clientSettings.retryTimeoutMillis()
          + " ms, delay "
          + network.minDelayMillis()
          + "-"
          + network.maxDelayMillis()
          + " ms, drop "
          + network.dropProbability()
          + ", duplicate "
          + network.duplicateProbability()
          + ", reorder "
          + network.reorderProbability()
          + ", crash p "
          + faults.crashProbability()
          + ", partition p "
          + faults.partitionProbability()
          + ", downtime up to "
          + faults.maxDowntimeMillis()
          + " ms, snapshot every "
          + (snapshotEvery == 0 ? "never" : snapshotEvery + " entries");
    }
  }

  /**
   * What a simulation produced, before the history is checked. {@code endMillis} is the simulated
   * time the run stopped: the planned end, or earlier when an invariant was violated.
   */
  public record Simulation(
      long seed,
      Scenario scenario,
      History history,
      InvariantViolation invariantViolation,
      RuntimeException crash,
      int crashes,
      int partitions,
      long clientRetries,
      long steps,
      SnapshotWatcher snapshots,
      long endMillis) {}

  /**
   * The verdict on one seed.
   *
   * @param failure null when the run passed; otherwise what went wrong, in one paragraph
   */
  public record Outcome(
      long seed,
      Scenario scenario,
      FailureKind failureKind,
      String failure,
      int operations,
      long completed,
      int largestKeyHistory,
      long checkerSteps,
      int crashes,
      int partitions,
      long clientRetries,
      long steps,
      long snapshotsTaken,
      long snapshotsInstalled,
      long longestLog) {

    public boolean passed() {
      return failureKind == FailureKind.NONE;
    }
  }

  /** Why a seed failed. */
  public enum FailureKind {
    NONE,
    INVARIANT,
    NOT_LINEARIZABLE,
    CHECKER_GAVE_UP,
    /** An exception escaped the code under test: always a bug. */
    EXCEPTION
  }

  private ChaosRun() {}

  /** Simulates and checks one seed. */
  public static Outcome run(long seed, KvCluster.Bugs bugs, Trace trace) {
    Simulation simulation = simulate(seed, bugs, trace);
    Outcome outcome = check(simulation);
    recordVerdict(
        trace,
        simulation.endMillis(),
        outcome.failureKind(),
        outcome.failure() != null
            ? outcome.failure()
            : "every invariant held and the history of "
                + outcome.operations()
                + " operations is linearizable");
    return outcome;
  }

  /**
   * Writes the checkers' verdict as the trace's last line ({@code "e":"check"}), so a replayed
   * trace says how the run ended: {@code OK}, or the kind of failure and what it was. Also used by
   * {@code raftkv.chaos.DemoTraces} for the visualizer's scripted traces.
   */
  public static void recordVerdict(Trace trace, long atMillis, FailureKind kind, String detail) {
    if (!trace.isEnabled()) {
      return;
    }
    ObjectNode event = trace.newEvent(atMillis, "check");
    event.put("verdict", kind == FailureKind.NONE ? "OK" : kind.name());
    event.put("detail", detail);
    trace.write(event);
  }

  /** Draws the scenario for a seed. Uses its own RNG so the scenario does not shift the run. */
  public static Scenario scenarioFor(long seed) {
    SimRandom random = new SimRandom(seed ^ 0x5DEECE66DL);
    int servers = random.pick(List.of(3, 5));
    int clients = (int) random.between(2, 6); // 2 to 5
    NetworkConfig network =
        new NetworkConfig(
            1,
            random.pick(List.of(5L, 20L, 50L)),
            random.pick(List.of(0.0, 0.02, 0.1)),
            random.pick(List.of(0.0, 0.02, 0.1)),
            random.pick(List.of(0.0, 0.02, 0.05)));
    FaultInjector.Settings faults =
        new FaultInjector.Settings(
            50,
            random.pick(List.of(200L, 500L, 1_000L)),
            random.pick(List.of(0.1, 0.3, 0.5)),
            random.pick(List.of(0.1, 0.3, 0.5)),
            10,
            random.pick(List.of(300L, 1_000L, 3_000L)),
            50,
            random.pick(List.of(500L, 2_000L)),
            servers);
    List<String> keys = random.pick(List.of(List.of("k0"), List.of("k0", "k1", "k0", "k2")));
    SimKvClient.Settings clientSettings =
        new SimKvClient.Settings(
            1_000_000,
            random.pick(List.of(100L, 300L, 1_000L)),
            random.pick(List.of(0L, 20L, 200L)),
            keys,
            false);
    // Drawn last, so the draws above are the same as in Phase 6 for every seed.
    long snapshotEvery = random.pick(List.of(0L, 3L, 10L, 50L));
    return new Scenario(servers, clients, network, faults, clientSettings, snapshotEvery);
  }

  /** Runs the cluster for one seed; stops at the first invariant violation or exception. */
  public static Simulation simulate(long seed, KvCluster.Bugs bugs, Trace trace) {
    Scenario scenario = scenarioFor(seed);
    KvCluster cluster =
        new KvCluster(
            seed,
            scenario.servers(),
            scenario.clients(),
            scenario.network(),
            trace,
            scenario.clientSettings(),
            bugs,
            scenario.snapshotEvery());
    new SafetyChecker().attachTo(cluster);
    SnapshotWatcher snapshots = new SnapshotWatcher();
    cluster.sim().addStepListener(snapshots);
    FaultInjector faults = new FaultInjector(cluster.sim(), cluster.serverIds(), scenario.faults());
    faults.start(FAULTS_END_MILLIS);

    InvariantViolation violation = null;
    RuntimeException crash = null;
    try {
      cluster.sim().runFor(RUN_END_MILLIS);
    } catch (InvariantViolation e) {
      violation = e;
    } catch (RuntimeException e) {
      crash = e;
    }
    long retries = 0;
    for (int id : cluster.clientIds()) {
      retries += cluster.client(id).retries();
    }
    return new Simulation(
        seed,
        scenario,
        cluster.history(),
        violation,
        crash,
        faults.crashes(),
        faults.partitions(),
        retries,
        cluster.sim().steps(),
        snapshots,
        cluster.sim().now());
  }

  /**
   * Counts snapshots taken and installed over the whole run (a server's own counters restart with
   * it) and the longest log any server held, in entries after its snapshot.
   */
  public static final class SnapshotWatcher implements StepListener {
    private record Seen(RaftNode raft, long taken, long installed) {}

    private final TreeMap<Integer, Seen> seen = new TreeMap<>();
    private long taken = 0;
    private long installed = 0;
    private long longestLog = 0;

    @Override
    public void afterStep(Simulator sim) {
      for (int id : sim.nodeIds()) {
        if (!(sim.node(id) instanceof RaftHost host)) {
          continue;
        }
        RaftNode raft = host.raft();
        Seen before = seen.get(id);
        boolean sameServer = before != null && before.raft() == raft;
        taken += raft.snapshotsTaken() - (sameServer ? before.taken() : 0);
        installed += raft.snapshotsInstalled() - (sameServer ? before.installed() : 0);
        seen.put(id, new Seen(raft, raft.snapshotsTaken(), raft.snapshotsInstalled()));
        longestLog = Math.max(longestLog, raft.log().lastIndex() - raft.log().snapshotIndex());
      }
    }

    public long taken() {
      return taken;
    }

    public long installed() {
      return installed;
    }

    public long longestLog() {
      return longestLog;
    }
  }

  /** Checks a finished simulation: invariants first, then the history. */
  public static Outcome check(Simulation run) {
    List<History.Operation> operations = run.history().operations();
    if (run.invariantViolation() != null) {
      return outcome(run, FailureKind.INVARIANT, run.invariantViolation().getMessage(), null);
    }
    if (run.crash() != null) {
      return outcome(run, FailureKind.EXCEPTION, run.crash().toString(), null);
    }
    LinearizabilityChecker.Result result = LinearizabilityChecker.check(operations);
    return switch (result.verdict()) {
      case LINEARIZABLE -> outcome(run, FailureKind.NONE, null, result);
      case NOT_LINEARIZABLE ->
          outcome(
              run,
              FailureKind.NOT_LINEARIZABLE,
              "history of key " + result.key() + " is not linearizable: " + result.explanation(),
              result);
      case GAVE_UP ->
          outcome(
              run,
              FailureKind.CHECKER_GAVE_UP,
              "checker gave up on key " + result.key() + ": " + result.explanation(),
              result);
    };
  }

  private static Outcome outcome(
      Simulation run, FailureKind kind, String failure, LinearizabilityChecker.Result result) {
    return new Outcome(
        run.seed(),
        run.scenario(),
        kind,
        failure,
        run.history().operations().size(),
        run.history().completedCount(),
        result == null ? 0 : result.largestKeyHistory(),
        result == null ? 0 : result.steps(),
        run.crashes(),
        run.partitions(),
        run.clientRetries(),
        run.steps(),
        run.snapshots().taken(),
        run.snapshots().installed(),
        run.snapshots().longestLog());
  }
}
