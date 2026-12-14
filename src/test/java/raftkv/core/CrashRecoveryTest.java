package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.check.InvariantViolation;
import raftkv.core.ReplicationScenario.Profile;
import raftkv.sim.CounterStateMachine;
import raftkv.sim.Trace;
import raftkv.storage.SimStorage;

/**
 * Phase 4 acceptance checks 1 and 2, and the "persist before replying" tests: crashing a server
 * right before and right after it persists.
 */
class CrashRecoveryTest {
  private static final List<Integer> CLUSTER = List.of(0, 1, 2);
  private static final RandomSource MIN = (min, max) -> min;

  @Test
  void invariantsHoldWithFrequentCrashesAndRestartsAcross1000Seeds() {
    long crashes = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      ReplicationScenario scenario =
          new ReplicationScenario(
              seed, EnumSet.noneOf(Mutation.class), Trace.off(), Profile.CRASH_HEAVY);
      InvariantViolation violation = scenario.runToEnd();
      if (violation != null) {
        fail("seed " + seed + ": " + violation.getMessage());
      }
      assertThat(ReplicationChaosTest.convergesAfterFaults(scenario.cluster))
          .as("seed %d converges", seed)
          .isTrue();
      for (int id : scenario.cluster.serverIds()) {
        assertThat(scenario.cluster.storage(id).hasUnsyncedWrites()).isFalse();
      }
      crashes += scenario.faults.crashes();
    }
    System.out.println("crashes injected over 1,000 seeds: " + crashes);
    assertThat(crashes).isGreaterThan(10_000);
  }

  @Test
  void forgettingVotedForProducesTwoLeadersInOneTerm() {
    EnumSet<Mutation> bug = EnumSet.of(Mutation.SKIP_PERSISTING_VOTED_FOR);
    long firstFailingSeed = -1;
    int failingSeeds = 0;
    for (long seed = 1; seed <= 1_000; seed++) {
      InvariantViolation violation =
          new ReplicationScenario(seed, bug, Trace.off(), Profile.CRASH_HEAVY).runToEnd();
      if (violation != null) {
        failingSeeds++;
        if (firstFailingSeed < 0) {
          firstFailingSeed = seed;
          System.out.println("first failing seed " + seed + ": " + violation.getMessage());
        }
      }
    }
    System.out.println("seeds caught out of 1,000: " + failingSeeds);
    assertThat(failingSeeds).isPositive();
    ReplicationScenario replay =
        new ReplicationScenario(firstFailingSeed, bug, Trace.hashing(), Profile.CRASH_HEAVY);
    InvariantViolation again = replay.runToEnd();
    assertThat(again.invariant()).isEqualTo("Election Safety");
    List<String> lines = replay.cluster.sim().trace().recentLines();
    System.out.println("last trace lines of seed " + firstFailingSeed + ":");
    lines.subList(Math.max(0, lines.size() - 60), lines.size()).forEach(System.out::println);
  }

  // ---- Crash right before / right after persisting -------------------------------------------

  private static RaftNode start(int id, SimStorage storage) {
    return new RaftNode(
        RaftConfig.withDefaults(id, CLUSTER), storage, MIN, new CounterStateMachine(), 0);
  }

  @Test
  void crashWhilePersistingAVoteSendsNoReplyAndLeavesNoVote() {
    SimStorage storage = new SimStorage();
    RaftNode voter = start(0, storage);
    storage.crashDuringNextSync();
    assertThatThrownBy(() -> voter.onMessage(1, new RequestVote(1, 1, 0, 0), 10))
        .isInstanceOf(SimStorage.CrashDuringSync.class); // no Output, so no reply was sent
    storage.crash();
    RaftNode restarted = start(0, storage);
    assertThat(restarted.currentTerm()).isZero();
    assertThat(restarted.votedFor()).isNull();
    // It promised nothing, so voting for another candidate in term 1 is safe.
    assertThat(restarted.onMessage(2, new RequestVote(1, 2, 0, 0), 20).messages())
        .containsExactly(new Send(2, new RequestVoteReply(1, true)));
  }

  @Test
  void crashRightAfterPersistingAVoteKeepsThePromise() {
    SimStorage storage = new SimStorage();
    RaftNode voter = start(0, storage);
    Output out = voter.onMessage(1, new RequestVote(1, 1, 0, 0), 10);
    assertThat(out.messages()).containsExactly(new Send(1, new RequestVoteReply(1, true)));
    assertThat(storage.hasUnsyncedWrites()).isFalse(); // durable before the reply was returned
    storage.crash(); // the reply may or may not have left; either way the vote must hold
    RaftNode restarted = start(0, storage);
    assertThat(restarted.votedFor()).isEqualTo(1);
    assertThat(restarted.onMessage(2, new RequestVote(1, 2, 0, 0), 20).messages())
        .containsExactly(new Send(2, new RequestVoteReply(1, false)));
  }

  @Test
  void crashWhilePersistingEntriesSendsNoAcknowledgement() {
    SimStorage storage = new SimStorage();
    RaftNode follower = start(1, storage);
    LogEntry entry = new LogEntry(1, 1, "x");
    storage.crashDuringNextSync();
    assertThatThrownBy(
            () -> follower.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(entry), 0), 10))
        .isInstanceOf(SimStorage.CrashDuringSync.class);
    storage.crash();
    assertThat(start(1, storage).log().lastIndex()).isZero(); // never acknowledged, never stored
  }

  @Test
  void crashRightAfterAcknowledgingEntriesKeepsThem() {
    SimStorage storage = new SimStorage();
    RaftNode follower = start(1, storage);
    LogEntry entry = new LogEntry(1, 1, "x");
    Output out = follower.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(entry), 0), 10);
    assertThat(((AppendEntriesReply) out.messages().get(0).message()).success()).isTrue();
    storage.crash();
    RaftNode restarted = start(1, storage);
    assertThat(restarted.log().entryAt(1)).isEqualTo(entry);
    assertThat(restarted.currentTerm()).isEqualTo(1);
  }

  @Test
  void everyInputIsSyncedBeforeItsOutputIsReturned() {
    SimStorage storage = new SimStorage();
    RaftNode node = start(0, storage);
    node.onTick(150); // becomes candidate: term and vote written
    assertThat(storage.hasUnsyncedWrites()).isFalse();
    node.onMessage(1, new RequestVoteReply(1, true), 160); // leader
    node.propose("cmd", 170); // log append
    assertThat(storage.hasUnsyncedWrites()).isFalse();
    assertThat(storage.loadLog()).hasSize(1);
  }
}
