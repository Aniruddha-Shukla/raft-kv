package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.check.InvariantViolation;

/**
 * The scenario of Figure 8 in the Raft paper, built by hand with servers S1..S5. It shows why a
 * leader may not commit an entry from an earlier term just because a majority stores it (section
 * 5.4.2), and that our checker catches the bug when that rule is removed.
 */
class Figure8Test {
  private static final List<Integer> SERVERS = List.of(1, 2, 3, 4, 5);

  /**
   * Builds states (a) to (c) of Figure 8 and returns the cluster at (c): S1 is leader of term 4 and
   * has just copied the term-2 entry at index 2 onto S3, so S1, S2 and S3 (a majority) store it.
   */
  private static ManualCluster buildUpToStateC(EnumSet<Mutation> mutations) {
    ManualCluster c = new ManualCluster(SERVERS, mutations);
    // Index 1 (term 1) on every server, committed.
    assertThat(c.electWithVotesFrom(1, 2, 3)).isTrue();
    c.propose(1, "x");
    for (int follower = 2; follower <= 5; follower++) {
      c.replicate(1, follower);
    }
    assertThat(c.node(1).commitIndex()).isEqualTo(1);

    // (a) S1 is leader in term 2 (after a quick restart, so that it times out again) and
    // copies index 2 only to S2.
    c.crash(1);
    c.restart(1);
    assertThat(c.electWithVotesFrom(1, 2, 3)).isTrue();
    assertThat(c.node(1).currentTerm()).isEqualTo(2);
    c.propose(1, "from-term-2");
    c.replicate(1, 2);

    // (b) S1 crashes; S5 is elected in term 3 by S3, S4 and itself and accepts a different
    // entry at index 2. (S5's first timeout gives term 2, which nobody hears; then term 3.)
    c.crash(1);
    assertThat(c.electWithVotesFrom(5)).isFalse();
    assertThat(c.electWithVotesFrom(5, 3, 4)).isTrue();
    assertThat(c.node(5).currentTerm()).isEqualTo(3);
    c.propose(5, "from-term-3");

    // (c) S5 crashes; S1 restarts and is elected in term 4 (term 3 fails: S3 and S4 already
    // voted for S5 in term 3), then copies its index 2 (term 2) onto S3.
    c.crash(5);
    c.restart(1);
    assertThat(c.electWithVotesFrom(1, 2, 3)).isFalse();
    assertThat(c.electWithVotesFrom(1, 2, 3)).isTrue();
    assertThat(c.node(1).currentTerm()).isEqualTo(4);
    c.replicate(1, 3);
    c.replicate(1, 2); // S1 learns that S2 has it too: 3 of 5 servers store index 2
    assertThat(c.node(3).log().entryAt(2).term()).isEqualTo(2);
    return c;
  }

  @Test
  void entryFromEarlierTermOnAMajorityIsNotCommitted() {
    ManualCluster c = buildUpToStateC(EnumSet.noneOf(Mutation.class));
    // Section 5.4.2: index 2 is on a majority but from term 2, so S1 must not commit it. (S1
    // restarted, so its volatile commitIndex is 0; it cannot even re-commit index 1 until an
    // entry of term 4 commits.)
    assertThat(c.node(1).commitIndex()).isZero();

    // (d) S1 crashes; S5 restarts and wins term 5 with votes from S2, S3 and S4 (its last log
    // term 3 beats their 2), then overwrites index 2 everywhere. That is legal because index 2
    // was never committed, and the safety checker (running after every delivery) agrees.
    c.crash(1);
    c.restart(5);
    assertThat(c.electWithVotesFrom(5, 2, 3, 4)).isFalse(); // term 4: S2, S3 voted for S1
    assertThat(c.electWithVotesFrom(5, 2, 3, 4)).isTrue();
    for (int follower = 2; follower <= 4; follower++) {
      c.replicate(5, follower);
    }
    c.propose(5, "from-term-5");
    for (int follower = 2; follower <= 4; follower++) {
      c.replicate(5, follower);
    }
    for (int server = 2; server <= 5; server++) {
      assertThat(c.node(server).log().entryAt(2).command()).isEqualTo("from-term-3");
    }
  }

  @Test
  void committingAnEntryOfTheCurrentTermCommitsEverythingBeforeIt() {
    // (e) Instead of crashing, S1 replicates an entry of its own term 4 to a majority. That
    // commits index 3, and index 2 with it; now S5 can never be elected.
    ManualCluster c = buildUpToStateC(EnumSet.noneOf(Mutation.class));
    c.propose(1, "from-term-4");
    c.replicate(1, 2);
    c.replicate(1, 3);
    assertThat(c.node(1).commitIndex()).isEqualTo(3);

    c.crash(1);
    c.restart(5);
    assertThat(c.electWithVotesFrom(5, 2, 3, 4)).isFalse();
    assertThat(c.electWithVotesFrom(5, 2, 3, 4)).isFalse(); // S2 and S3 have a newer last term
  }

  @Test
  void withoutTheCurrentTermRuleTheCheckerCatchesTheLostCommittedEntry() {
    // The mutation lets S1 commit index 2 in state (c) ...
    ManualCluster c = buildUpToStateC(EnumSet.of(Mutation.COMMIT_ENTRIES_FROM_PREVIOUS_TERMS));
    assertThat(c.node(1).commitIndex()).isEqualTo(2);
    // ... and in (d) S5 still gets elected without that committed entry.
    c.crash(1);
    c.restart(5);
    assertThat(c.electWithVotesFrom(5, 2, 3, 4)).isFalse();
    assertThatThrownBy(() -> c.electWithVotesFrom(5, 2, 3, 4))
        .isInstanceOf(InvariantViolation.class)
        .hasMessageContaining("Leader Completeness")
        .hasMessageContaining("from-term-2");
  }
}
