package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.sim.CounterStateMachine;
import raftkv.storage.MemoryStorage;

/**
 * Unit tests of the AppendEntries rules in {@link RaftNode} (Figure 2, receiver rules 1 to 5, and
 * Leaders rules 3 and 4), calling handlers directly.
 */
class RaftNodeReplicationTest {
  private static final List<Integer> CLUSTER = List.of(0, 1, 2);
  private static final RandomSource MIN = (min, max) -> min;

  private final MemoryStorage storage = new MemoryStorage();

  private RaftNode follower() {
    return new RaftNode(
        RaftConfig.withDefaults(1, CLUSTER), storage, MIN, new CounterStateMachine(), 0);
  }

  private static LogEntry e(long term, long index) {
    return new LogEntry(term, index, "c" + index + "t" + term);
  }

  private static AppendEntriesReply reply(Output output) {
    return (AppendEntriesReply) output.messages().get(0).message();
  }

  @Test
  void appendsEntriesAndReportsMatchIndex() {
    RaftNode f = follower();
    AppendEntriesReply r =
        reply(f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2)), 0), 10));
    assertThat(r.success()).isTrue();
    assertThat(r.matchIndex()).isEqualTo(2);
    assertThat(f.log().lastIndex()).isEqualTo(2);
    assertThat(storage.loadLog()).containsExactly(e(1, 1), e(1, 2)); // durable before the reply
  }

  @Test
  void rejectsWhenLogIsTooShortAndSaysWhereToRetry() {
    // Fig. 2 receiver rule 2, with the conflict hint of section 5.3.
    RaftNode f = follower();
    AppendEntriesReply r =
        reply(f.onMessage(0, new AppendEntries(1, 0, 5, 1, List.of(e(1, 6)), 0), 10));
    assertThat(r.success()).isFalse();
    assertThat(r.conflictTerm()).isZero();
    assertThat(r.conflictIndex()).isEqualTo(1);
  }

  @Test
  void rejectsOnTermMismatchAndPointsAtTheStartOfTheConflictingTerm() {
    RaftNode f = follower();
    f.onMessage(
        0, new AppendEntries(2, 0, 0, 0, List.of(e(1, 1), e(2, 2), e(2, 3), e(2, 4)), 0), 10);
    AppendEntriesReply r = reply(f.onMessage(0, new AppendEntries(3, 0, 4, 3, List.of(), 0), 20));
    assertThat(r.success()).isFalse();
    assertThat(r.conflictTerm()).isEqualTo(2);
    assertThat(r.conflictIndex()).isEqualTo(2);
  }

  @Test
  void conflictingEntriesAndEverythingAfterThemAreReplaced() {
    // Fig. 2 receiver rule 3.
    RaftNode f = follower();
    f.onMessage(0, new AppendEntries(2, 0, 0, 0, List.of(e(1, 1), e(2, 2), e(2, 3)), 0), 10);
    f.onMessage(0, new AppendEntries(3, 0, 1, 1, List.of(e(3, 2)), 0), 20);
    assertThat(f.log().lastIndex()).isEqualTo(2);
    assertThat(f.log().entryAt(2)).isEqualTo(e(3, 2));
    assertThat(storage.loadLog()).containsExactly(e(1, 1), e(3, 2));
  }

  @Test
  void aDelayedDuplicateDoesNotCutOffNewerEntries() {
    // Rule 3 only truncates on a real conflict; matching entries are kept.
    RaftNode f = follower();
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2), e(1, 3)), 0), 10);
    AppendEntriesReply r =
        reply(f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1)), 0), 20));
    assertThat(r.success()).isTrue();
    assertThat(r.matchIndex()).isEqualTo(1);
    assertThat(f.log().lastIndex()).isEqualTo(3);
  }

  @Test
  void commitIndexFollowsLeaderButNeverPassesTheLastVerifiedEntry() {
    // Rule 5: commitIndex = min(leaderCommit, index of last new entry).
    RaftNode f = follower();
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2), e(1, 3)), 0), 10);
    Output out = f.onMessage(0, new AppendEntries(1, 0, 1, 1, List.of(), 3), 20);
    assertThat(f.commitIndex()).isEqualTo(1); // only index 1 was verified by this message
    assertThat(out.applied()).extracting(Applied::entry).containsExactly(e(1, 1));
    f.onMessage(0, new AppendEntries(1, 0, 3, 1, List.of(), 3), 30);
    assertThat(f.commitIndex()).isEqualTo(3);
    assertThat(f.lastApplied()).isEqualTo(3);
  }

  @Test
  void leaderCommitsOnceAMajorityStoresAnEntryOfItsTerm() {
    // Fig. 2, Leaders rule 4.
    RaftNode leader =
        new RaftNode(
            RaftConfig.withDefaults(0, CLUSTER), storage, MIN, new CounterStateMachine(), 0);
    leader.onTick(150);
    leader.onMessage(1, new RequestVoteReply(1, true), 160);
    assertThat(leader.role()).isEqualTo(Role.LEADER);
    ProposeResult result = leader.propose("hello", 170);
    assertThat(result.accepted()).isTrue();
    assertThat(result.index()).isEqualTo(1);
    assertThat(leader.commitIndex()).isZero();
    Output out = leader.onMessage(2, new AppendEntriesReply(1, true, 1, 0, 0), 180);
    assertThat(leader.commitIndex()).isEqualTo(1);
    assertThat(out.applied()).hasSize(1);
    assertThat(out.applied().get(0).result()).isEqualTo("1");
  }

  @Test
  void followerRedirectsProposalsToTheLeader() {
    RaftNode f = follower();
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(), 0), 10);
    ProposeResult result = f.propose("hello", 20);
    assertThat(result.accepted()).isFalse();
    assertThat(result.leaderHint()).isEqualTo(0);
  }

  @Test
  void leaderMovesNextIndexBackToTheConflictIndexAndResends() {
    RaftNode leader =
        new RaftNode(
            RaftConfig.withDefaults(0, CLUSTER), storage, MIN, new CounterStateMachine(), 0);
    leader.onTick(150);
    leader.onMessage(1, new RequestVoteReply(1, true), 160);
    for (int i = 0; i < 5; i++) {
      leader.propose("cmd" + i, 170);
    }
    Output out = leader.onMessage(2, new AppendEntriesReply(1, false, 0, 0, 3), 180);
    AppendEntries retry = (AppendEntries) out.messages().get(0).message();
    assertThat(out.messages().get(0).to()).isEqualTo(2);
    assertThat(retry.prevLogIndex()).isEqualTo(2);
    assertThat(retry.entries()).extracting(LogEntry::index).containsExactly(3L, 4L, 5L);
  }
}
