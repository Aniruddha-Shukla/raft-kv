package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.check.InvariantViolation;
import raftkv.sim.RaftCluster;
import raftkv.sim.Trace;

/**
 * Phase 3 acceptance checks 1, 2 and 4, over 1,000 randomized seeds each: the invariants hold at
 * every step; afterwards every server applies the same committed entries in the same order; and the
 * checker catches the "commit entries from earlier terms" mutation.
 */
class ReplicationChaosTest {

  @Test
  void invariantsHoldAndEveryServerAppliesTheSameEntriesAcross1000Seeds() {
    long totalCommitted = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      ReplicationScenario scenario =
          new ReplicationScenario(seed, EnumSet.noneOf(Mutation.class), Trace.off());
      InvariantViolation violation = scenario.runToEnd();
      if (violation != null) {
        fail("seed " + seed + ": " + violation.getMessage());
      }
      RaftCluster cluster = scenario.cluster;
      assertThat(convergesAfterFaults(cluster)).as("seed %d converges", seed).isTrue();
      totalCommitted += cluster.stableLeader().commitIndex();
    }
    System.out.println("entries committed over 1,000 seeds: " + totalCommitted);
    assertThat(totalCommitted).isGreaterThan(100_000);
  }

  /**
   * Seed 606 (found in Phase 3): the final command went to the leader of term 4, which then lost
   * its leadership on the still-lossy network before replicating it. The new leader of term 5 held
   * committed-elsewhere entries of term 4 that it may not commit until an entry of its own term
   * exists (section 5.4.2), and no more commands came. Raft is fine here; the test was wrong to
   * send a single command. Like a real client, it now retries until it succeeds.
   */
  @Test
  void seed606RegressionNewLeaderNeedsACommandOfItsOwnTermToCommit() {
    ReplicationScenario scenario =
        new ReplicationScenario(606, EnumSet.noneOf(Mutation.class), Trace.off());
    assertThat(scenario.runToEnd()).isNull();
    assertThat(convergesAfterFaults(scenario.cluster)).isTrue();
  }

  /**
   * After faults and proposals have ended: offer a command to the leader every 500 ms (up to 20
   * times) until every server has applied the whole committed log. One command of the final
   * leader's term commits everything before it.
   */
  static boolean convergesAfterFaults(RaftCluster cluster) {
    for (int attempt = 0; attempt < 20; attempt++) {
      if (!cluster.sim().runUntil(() -> cluster.stableLeader() != null, 5_000)) {
        return false;
      }
      cluster.proposeToLeaders();
      if (cluster.sim().runUntil(() -> allApplied(cluster), 500)) {
        return true;
      }
    }
    return false;
  }

  /**
   * True when every server has applied the leader's whole log, and every server's applied history
   * (since its last restart, as its state machine restarts empty) is exactly that log.
   */
  private static boolean allApplied(RaftCluster cluster) {
    RaftNode leader = cluster.stableLeader();
    if (leader == null || leader.commitIndex() != leader.log().lastIndex()) {
      return false;
    }
    List<LogEntry> expected = leader.log().entriesFrom(1, Integer.MAX_VALUE);
    for (int id : cluster.serverIds()) {
      if (!cluster.appliedSinceRestart(id).equals(expected)) {
        return false;
      }
    }
    return true;
  }

  @Test
  void checkerCatchesCommittingEntriesFromEarlierTerms() {
    EnumSet<Mutation> bug = EnumSet.of(Mutation.COMMIT_ENTRIES_FROM_PREVIOUS_TERMS);
    long firstFailingSeed = -1;
    int failingSeeds = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      InvariantViolation violation = new ReplicationScenario(seed, bug, Trace.off()).runToEnd();
      if (violation != null) {
        failingSeeds++;
        if (firstFailingSeed < 0) {
          firstFailingSeed = seed;
          System.out.println("first failing seed " + seed + ": " + violation.getMessage());
        }
      }
    }
    System.out.println("seeds caught out of 1,000: " + failingSeeds);
    assertThat(failingSeeds).as("the mutation must be caught within 1,000 seeds").isPositive();

    // The failing seed replays to exactly the same failure, with the trace switched on.
    String first =
        new ReplicationScenario(firstFailingSeed, bug, Trace.off()).runToEnd().getMessage();
    ReplicationScenario replay = new ReplicationScenario(firstFailingSeed, bug, Trace.hashing());
    assertThat(replay.runToEnd().getMessage()).isEqualTo(first);
    List<String> lastLines = replay.cluster.sim().trace().recentLines();
    System.out.println("last trace lines of seed " + firstFailingSeed + ":");
    lastLines
        .subList(Math.max(0, lastLines.size() - 40), lastLines.size())
        .forEach(System.out::println);
  }
}
