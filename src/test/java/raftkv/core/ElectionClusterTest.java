package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.check.InvariantViolation;
import raftkv.check.SafetyChecker;
import raftkv.sim.FaultInjector;
import raftkv.sim.NetworkConfig;
import raftkv.sim.RaftCluster;
import raftkv.sim.Trace;

/** Phase 2 acceptance checks: leader election in simulated clusters, with and without faults. */
class ElectionClusterTest {

  /** ADR 0003: in a healthy cluster a leader must appear within 10 maximum election timeouts. */
  static final long ELECTION_BOUND_MILLIS = 10 * RaftConfig.DEFAULT_ELECTION_TIMEOUT_MAX_MILLIS;

  static final NetworkConfig LOSSY = new NetworkConfig(1, 20, 0.05, 0.02, 0.02);

  @Test
  void neverTwoLeadersInOneTermAcross1000FaultySeeds() {
    long termsWithLeader = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      int size = seed % 2 == 0 ? 5 : 3;
      RaftCluster cluster = new RaftCluster(seed, size, LOSSY, Trace.off());
      SafetyChecker checker = new SafetyChecker();
      cluster.sim().addStepListener(checker);
      new FaultInjector(cluster.sim(), cluster.serverIds(), FaultInjector.Settings.aggressive(size))
          .start(8_000);
      try {
        cluster.sim().runFor(10_000);
      } catch (InvariantViolation violation) {
        fail("seed " + seed + ": " + violation.getMessage());
      }
      termsWithLeader += checker.termsWithALeader();
    }
    System.out.println("terms that had a leader, over 1,000 seeds: " + termsWithLeader);
    assertThat(termsWithLeader).isGreaterThan(5_000); // the faults really caused many elections
  }

  @Test
  void healthyFiveNodeClusterElectsALeaderWithinTheBoundInEverySeed() {
    long slowest = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      RaftCluster cluster = new RaftCluster(seed, 5, NetworkConfig.reliable(), Trace.off());
      cluster.sim().addStepListener(new SafetyChecker());
      boolean elected =
          cluster.sim().runUntil(() -> cluster.stableLeader() != null, ELECTION_BOUND_MILLIS);
      assertThat(elected).as("seed %d elects a leader in time", seed).isTrue();
      slowest = Math.max(slowest, cluster.sim().now());
    }
    System.out.println("slowest first election over 1,000 seeds: " + slowest + " ms");
  }

  @Test
  void crashedLeaderIsReplacedByALeaderWithAHigherTerm() {
    for (long seed = 1; seed <= 100; seed++) {
      RaftCluster cluster = new RaftCluster(seed, 5, NetworkConfig.reliable(), Trace.off());
      cluster.sim().addStepListener(new SafetyChecker());
      assertThat(cluster.sim().runUntil(() -> cluster.stableLeader() != null, 5_000)).isTrue();
      RaftNode oldLeader = cluster.stableLeader();
      long oldTerm = oldLeader.currentTerm();
      cluster.sim().crash(oldLeader.id());

      boolean replaced =
          cluster
              .sim()
              .runUntil(
                  () ->
                      cluster.stableLeader() != null
                          && cluster.stableLeader().currentTerm() > oldTerm,
                  ELECTION_BOUND_MILLIS);
      assertThat(replaced).as("seed %d", seed).isTrue();
      assertThat(cluster.stableLeader().id()).isNotEqualTo(oldLeader.id());
    }
  }

  @Test
  void isolatedServerNeverBecomesLeaderAndClusterSettlesAfterHeal() {
    for (long seed = 1; seed <= 100; seed++) {
      RaftCluster cluster = new RaftCluster(seed, 5, NetworkConfig.reliable(), Trace.off());
      cluster.sim().addStepListener(new SafetyChecker());
      assertThat(cluster.sim().runUntil(() -> cluster.stableLeader() != null, 5_000)).isTrue();
      int leader = cluster.stableLeader().id();
      int isolated = (leader + 1) % 5;
      long termBefore = cluster.raft(isolated).currentTerm();
      cluster.sim().network().partition(List.of(List.of(isolated)));

      for (int i = 0; i < 300; i++) { // 3 seconds, checked every 10 ms
        cluster.sim().runFor(10);
        assertThat(cluster.raft(isolated).role()).isNotEqualTo(Role.LEADER);
      }
      assertThat(cluster.raft(isolated).currentTerm())
          .as("the isolated server keeps starting elections")
          .isGreaterThanOrEqualTo(termBefore + 5);
      assertThat(cluster.raft(leader).role()).isEqualTo(Role.LEADER); // majority side unaffected

      cluster.sim().network().heal();
      boolean settled =
          cluster
              .sim()
              .runUntil(() -> cluster.stableLeader() != null && allFollowLeader(cluster), 5_000);
      assertThat(settled).as("seed %d settles on one leader after heal", seed).isTrue();
    }
  }

  private static boolean allFollowLeader(RaftCluster cluster) {
    RaftNode leader = cluster.stableLeader();
    for (int id : cluster.serverIds()) {
      RaftNode raft = cluster.raft(id);
      if (raft.currentTerm() != leader.currentTerm()
          || raft.leaderId() == null
          || raft.leaderId() != leader.id()) {
        return false;
      }
    }
    return true;
  }
}
