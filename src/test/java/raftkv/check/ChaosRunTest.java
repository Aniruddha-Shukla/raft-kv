package raftkv.check;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import raftkv.sim.KvCluster;
import raftkv.sim.Trace;

/**
 * Phase 6 checks that run inside the normal build: a slice of the chaos seeds passes, both
 * key-value mutations are caught by the linearizability checker, and a failing seed replays to the
 * same failure with the same trace. The full 10,000-seed run is {@code ./gradlew simulate}.
 */
class ChaosRunTest {

  @Test
  void aSliceOfChaosSeedsPasses() {
    long operations = 0;
    for (long seed = 1; seed <= 100; seed++) {
      ChaosRun.Outcome outcome = ChaosRun.run(seed, KvCluster.Bugs.none(), Trace.off());
      assertThat(outcome.failure()).as("seed %d", seed).isNull();
      operations += outcome.completed();
    }
    assertThat(operations).isGreaterThan(10_000);
  }

  @Test
  void serveReadsLocallyIsCaughtAsAStaleRead() {
    assertCaughtAndReplays("local-reads");
  }

  @Test
  void switchingOffDuplicateDetectionIsCaught() {
    assertCaughtAndReplays("no-dedup");
  }

  @Test
  void leavingTheSessionsOutOfSnapshotsIsCaught() {
    assertCaughtAndReplays("snapshot-without-sessions");
  }

  private static void assertCaughtAndReplays(String mutation) {
    KvCluster.Bugs bugs = KvCluster.Bugs.named(mutation);
    long caught = -1;
    for (long seed = 1; seed <= 300 && caught < 0; seed++) {
      if (!ChaosRun.run(seed, bugs, Trace.off()).passed()) {
        caught = seed;
      }
    }
    assertThat(caught).as("%s is caught within 300 seeds", mutation).isPositive();

    Trace first = Trace.hashing();
    ChaosRun.Outcome once = ChaosRun.run(caught, bugs, first);
    Trace second = Trace.hashing();
    ChaosRun.Outcome again = ChaosRun.run(caught, bugs, second);
    assertThat(once.failureKind()).isEqualTo(ChaosRun.FailureKind.NOT_LINEARIZABLE);
    assertThat(again.failure()).isEqualTo(once.failure());
    assertThat(second.hash()).isEqualTo(first.hash());
    System.out.printf("%s: first failing seed %d: %s%n", mutation, caught, once.failure());
  }

  @Test
  void theSameSeedGivesTheSameTrace() {
    Trace first = Trace.hashing();
    ChaosRun.run(5, KvCluster.Bugs.none(), first);
    Trace second = Trace.hashing();
    ChaosRun.run(5, KvCluster.Bugs.none(), second);
    assertThat(second.hash()).isEqualTo(first.hash());
    assertThat(first.lineCount()).isGreaterThan(1000);
  }
}
