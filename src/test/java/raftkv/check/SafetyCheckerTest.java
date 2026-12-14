package raftkv.check;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.core.RaftConfig;
import raftkv.core.RaftNode;
import raftkv.core.RandomSource;
import raftkv.core.RequestVoteReply;
import raftkv.core.Role;
import raftkv.sim.CounterStateMachine;
import raftkv.storage.MemoryStorage;

/** Proves the safety checks fire on states that break them, so a passing run means something. */
class SafetyCheckerTest {
  private static final List<Integer> CLUSTER = List.of(0, 1, 2);
  private static final RandomSource MIN = (min, max) -> min;

  /** Makes a server leader of term 1 by feeding it a (possibly forged) vote. */
  private static RaftNode leaderOfTermOne(int id, int voter) {
    RaftNode raft =
        new RaftNode(
            RaftConfig.withDefaults(id, CLUSTER),
            new MemoryStorage(),
            MIN,
            new CounterStateMachine(),
            0);
    raft.onTick(150); // times out: candidate in term 1
    raft.onMessage(voter, new RequestVoteReply(1, true), 151);
    assertThat(raft.role()).isEqualTo(Role.LEADER);
    return raft;
  }

  @Test
  void twoLeadersInTheSameTermAreReported() {
    RaftNode first = leaderOfTermOne(0, 2);
    RaftNode second = leaderOfTermOne(1, 2); // server 2 "voted twice": the bug we must catch
    SafetyChecker checker = new SafetyChecker();
    assertThatThrownBy(() -> checker.electionSafety(List.of(first, second)))
        .isInstanceOf(InvariantViolation.class)
        .hasMessageContaining("Election Safety")
        .hasMessageContaining("term 1");
  }

  @Test
  void twoLeadersAreReportedEvenIfTheFirstCrashedBeforeTheSecondWasElected() {
    SafetyChecker checker = new SafetyChecker();
    checker.electionSafety(List.of(leaderOfTermOne(0, 2))); // seen, then "crashes"
    RaftNode second = leaderOfTermOne(1, 2);
    assertThatThrownBy(() -> checker.electionSafety(List.of(second)))
        .isInstanceOf(InvariantViolation.class);
  }
}
