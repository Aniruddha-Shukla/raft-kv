package raftkv.kv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import raftkv.check.InvariantViolation;
import raftkv.check.SafetyChecker;
import raftkv.core.RaftNode;
import raftkv.sim.FaultInjector;
import raftkv.sim.KvCluster;
import raftkv.sim.NetworkConfig;
import raftkv.sim.SimKvClient;
import raftkv.sim.Trace;

/** Phase 5 acceptance checks: exactly-once effects, progress with a majority, traced history. */
class KvClusterTest {

  /** A hostile network: 10% loss, 20% duplication, 5% long delays. */
  static final NetworkConfig HOSTILE = new NetworkConfig(1, 20, 0.10, 0.20, 0.05);

  static final SimKvClient.Settings APPENDS_TO_ONE_KEY =
      new SimKvClient.Settings(1_000_000, 300, 20, List.of("log"), true);

  @Test
  void anAppendIsNeverAppliedTwiceDespiteDuplicationRetriesAndCrashes() {
    long completedAppends = 0;
    long retries = 0;
    long duplicatesSkipped = 0;
    for (long seed = 1; seed <= 300; seed++) {
      KvCluster cluster =
          new KvCluster(
              seed, 3, 3, HOSTILE, Trace.off(), APPENDS_TO_ONE_KEY, KvCluster.Bugs.none());
      new SafetyChecker().attachTo(cluster);
      new FaultInjector(cluster.sim(), cluster.serverIds(), FaultInjector.Settings.aggressive(3))
          .start(8_000);
      try {
        cluster.sim().runFor(12_000);
      } catch (InvariantViolation violation) {
        fail("seed " + seed + ": " + violation.getMessage());
      }
      RaftNode leader = cluster.stableLeader();
      assertThat(leader).as("seed %d has a leader", seed).isNotNull();
      KvStateMachine state = cluster.server(leader.id()).stateMachine();
      String value = state.get("log") == null ? "" : state.get("log");

      List<String> tokens = List.of(value.split(","));
      assertThat(tokens).as("seed %d: no append applied twice", seed).doesNotHaveDuplicates();
      // Every append that returned OK is in the value exactly once.
      for (History.Operation operation : cluster.history().operations()) {
        if (operation.returned()) {
          String token = operation.input().substring(0, operation.input().length() - 1);
          assertThat(tokens).as("seed %d", seed).contains(token);
          completedAppends++;
        }
      }
      for (int client : cluster.clientIds()) {
        retries += cluster.client(client).retries();
      }
      duplicatesSkipped += state.duplicatesSkipped();
    }
    System.out.printf(
        "300 seeds: %d appends completed, %d client retries, %d duplicates skipped by the leader%n",
        completedAppends, retries, duplicatesSkipped);
    assertThat(retries).isPositive();
    assertThat(duplicatesSkipped).as("duplicate detection was really exercised").isPositive();
  }

  /** The same check catches the bug when duplicate detection is switched off. */
  @Test
  void withoutDuplicateDetectionTheSameCheckFindsADoubleAppend() {
    long firstCaught = -1;
    for (long seed = 1; seed <= 300 && firstCaught < 0; seed++) {
      KvCluster cluster =
          new KvCluster(
              seed,
              3,
              3,
              HOSTILE,
              Trace.off(),
              APPENDS_TO_ONE_KEY,
              KvCluster.Bugs.noDuplicateDetection());
      cluster.sim().runFor(5_000);
      RaftNode leader = cluster.stableLeader();
      if (leader == null) {
        continue;
      }
      String value = cluster.server(leader.id()).stateMachine().get("log");
      List<String> tokens = value == null ? List.of() : List.of(value.split(","));
      if (tokens.size() != tokens.stream().distinct().count()) {
        firstCaught = seed;
      }
    }
    System.out.println(
        "without duplicate detection, first seed with a double append: " + firstCaught);
    assertThat(firstCaught).as("the mutation is caught").isPositive();
  }

  @Test
  void clientsMakeProgressWheneverAMajorityIsConnected() {
    for (long seed = 1; seed <= 100; seed++) {
      KvCluster cluster =
          new KvCluster(
              seed,
              5,
              3,
              NetworkConfig.reliable(),
              Trace.off(),
              SimKvClient.Settings.defaults(),
              KvCluster.Bugs.none());
      new SafetyChecker().attachTo(cluster);
      cluster.sim().runFor(2_000);

      // Minority {3, 4} cut off; the clients are with the majority {0, 1, 2}.
      List<Integer> majoritySide = new ArrayList<>(List.of(0, 1, 2));
      majoritySide.addAll(cluster.clientIds());
      cluster.sim().network().partition(List.of(majoritySide, List.of(3, 4)));
      assertProgress(cluster, seed, "partition");

      // Then two servers of five crash.
      cluster.sim().network().heal();
      cluster.sim().crash(cluster.stableLeaderIdOr(0));
      cluster.sim().crash(cluster.stableLeaderIdOr(1) == 1 ? 2 : 1);
      assertProgress(cluster, seed, "two crashed");
    }
  }

  /** Every client completes operations in the next 5 simulated seconds. */
  private static void assertProgress(KvCluster cluster, long seed, String situation) {
    TreeMap<String, Long> before = completedPerClient(cluster);
    cluster.sim().runFor(5_000);
    TreeMap<String, Long> after = completedPerClient(cluster);
    for (String client : after.keySet()) {
      assertThat(after.get(client))
          .as("seed %d, %s: client %s makes progress", seed, situation, client)
          .isGreaterThan(before.getOrDefault(client, 0L));
    }
  }

  private static TreeMap<String, Long> completedPerClient(KvCluster cluster) {
    TreeMap<String, Long> counts = new TreeMap<>();
    for (int id : cluster.clientIds()) {
      counts.put(cluster.client(id).clientId(), 0L);
    }
    for (History.Operation operation : cluster.history().operations()) {
      if (operation.returned()) {
        counts.merge(operation.clientId(), 1L, Long::sum);
      }
    }
    return counts;
  }

  @Test
  void theHistoryIsWrittenToTheTrace() {
    StringBuilder out = new StringBuilder();
    KvCluster cluster =
        new KvCluster(
            7,
            3,
            2,
            NetworkConfig.reliable(),
            Trace.writingTo(out),
            SimKvClient.Settings.defaults(),
            KvCluster.Bugs.none());
    cluster.sim().runFor(3_000);
    long invokes = out.toString().lines().filter(l -> l.contains("\"e\":\"invoke\"")).count();
    long returns = out.toString().lines().filter(l -> l.contains("\"e\":\"return\"")).count();
    assertThat(invokes).isEqualTo(cluster.history().operations().size()).isGreaterThan(20);
    assertThat(returns).isEqualTo(cluster.history().completedCount());
    assertThat(out.toString()).contains("\"client\":\"c100\"", "\"op\":\"APPEND\"");
  }
}
