package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.storage.SimStorage;

/**
 * Unit tests of the election rules in {@link RaftNode}, calling its handlers directly (no
 * simulator). Each test names the rule of Figure 2 it checks.
 */
class RaftNodeElectionTest {
  private static final List<Integer> CLUSTER = List.of(0, 1, 2);

  /** Always picks the smallest timeout, so tests know exactly when elections start. */
  private static final RandomSource MIN = (min, max) -> min;

  private final SimStorage storage = new SimStorage();

  /** These tests never commit anything, so the state machine is never called. */
  static final class NoOpMachine implements StateMachine {
    @Override
    public String apply(LogEntry entry) {
      return null;
    }

    @Override
    public String takeSnapshot() {
      return "";
    }

    @Override
    public void restoreSnapshot(String data) {}
  }

  private RaftNode node(int id) {
    return new RaftNode(RaftConfig.withDefaults(id, CLUSTER), storage, MIN, new NoOpMachine(), 0);
  }

  @Test
  void followerStartsElectionWhenTimeoutElapses() {
    RaftNode n = node(0);
    assertThat(n.onTick(149).messages()).isEmpty();
    List<Send> out = n.onTick(150).messages();
    assertThat(n.role()).isEqualTo(Role.CANDIDATE);
    assertThat(n.currentTerm()).isEqualTo(1);
    assertThat(n.votedFor()).isEqualTo(0);
    assertThat(storage.currentTerm()).isEqualTo(1);
    assertThat(storage.votedFor()).isEqualTo(0);
    assertThat(out)
        .containsExactly(
            new Send(1, new RequestVote(1, 0, 0, 0)), new Send(2, new RequestVote(1, 0, 0, 0)));
  }

  @Test
  void candidateWithMajorityBecomesLeaderAndSendsHeartbeats() {
    RaftNode n = node(0);
    n.onTick(150);
    List<Send> out = n.onMessage(1, new RequestVoteReply(1, true), 160).messages();
    assertThat(n.role()).isEqualTo(Role.LEADER);
    assertThat(n.leaderId()).isEqualTo(0);
    assertThat(out).hasSize(2).allMatch(s -> s.message() instanceof AppendEntries);
  }

  @Test
  void votesAreCountedOncePerServer() {
    RaftNode n =
        new RaftNode(
            RaftConfig.withDefaults(0, List.of(0, 1, 2, 3, 4)), storage, MIN, new NoOpMachine(), 0);
    n.onTick(150);
    n.onMessage(1, new RequestVoteReply(1, true), 160);
    n.onMessage(1, new RequestVoteReply(1, true), 161); // duplicated reply
    assertThat(n.role()).isEqualTo(Role.CANDIDATE);
    n.onMessage(2, new RequestVoteReply(1, true), 162);
    assertThat(n.role()).isEqualTo(Role.LEADER);
  }

  @Test
  void grantsAtMostOneVotePerTerm() {
    // Fig. 2, RequestVote receiver rule 2.
    RaftNode n = node(0);
    assertThat(n.onMessage(1, new RequestVote(1, 1, 0, 0), 10).messages())
        .containsExactly(new Send(1, new RequestVoteReply(1, true)));
    assertThat(n.onMessage(2, new RequestVote(1, 2, 0, 0), 11).messages())
        .containsExactly(new Send(2, new RequestVoteReply(1, false)));
    // Asking again for the same candidate is fine (the first reply may have been lost).
    assertThat(n.onMessage(1, new RequestVote(1, 1, 0, 0), 12).messages())
        .containsExactly(new Send(1, new RequestVoteReply(1, true)));
  }

  @Test
  void rejectsVoteRequestFromAnOlderTerm() {
    // Fig. 2, RequestVote receiver rule 1.
    storage.saveTermAndVote(5, null);
    storage.sync();
    RaftNode n = node(0);
    assertThat(n.onMessage(1, new RequestVote(4, 1, 0, 0), 10).messages())
        .containsExactly(new Send(1, new RequestVoteReply(5, false)));
  }

  @Test
  void higherTermTurnsLeaderIntoFollower() {
    // Fig. 2, All Servers rule 2.
    RaftNode n = node(0);
    n.onTick(150);
    n.onMessage(1, new RequestVoteReply(1, true), 160);
    assertThat(n.role()).isEqualTo(Role.LEADER);
    n.onMessage(2, new AppendEntriesReply(7, false, 0, 0, 0), 170);
    assertThat(n.role()).isEqualTo(Role.FOLLOWER);
    assertThat(n.currentTerm()).isEqualTo(7);
    assertThat(n.votedFor()).isNull();
    assertThat(storage.currentTerm()).isEqualTo(7);
  }

  @Test
  void candidateStepsDownWhenLeaderOfSameTermAppears() {
    // Section 5.2 / Fig. 2, Candidates rule 3.
    RaftNode n = node(0);
    n.onTick(150);
    n.onMessage(1, new AppendEntries(1, 1, 0, 0, List.of(), 0), 160);
    assertThat(n.role()).isEqualTo(Role.FOLLOWER);
    assertThat(n.currentTerm()).isEqualTo(1);
    assertThat(n.leaderId()).isEqualTo(1);
  }

  @Test
  void heartbeatsFromLeaderPostponeElections() {
    RaftNode n = node(0);
    for (long t = 100; t <= 1_000; t += 100) {
      n.onMessage(1, new AppendEntries(1, 1, 0, 0, List.of(), 0), t);
      assertThat(n.onTick(t + 50).messages()).isEmpty();
    }
    assertThat(n.role()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void restartedServerRemembersItsVote() {
    // The vote is durable (section 5.2), so a crash cannot make a server vote twice in a term.
    RaftNode before = node(0);
    before.onMessage(1, new RequestVote(3, 1, 0, 0), 10);
    RaftNode after = node(0); // same storage, fresh object: a restart
    assertThat(after.currentTerm()).isEqualTo(3);
    assertThat(after.votedFor()).isEqualTo(1);
    assertThat(after.onMessage(2, new RequestVote(3, 2, 0, 0), 20).messages())
        .containsExactly(new Send(2, new RequestVoteReply(3, false)));
  }
}
