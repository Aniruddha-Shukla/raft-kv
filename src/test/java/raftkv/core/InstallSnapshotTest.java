package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.sim.CounterStateMachine;
import raftkv.storage.SimStorage;

/**
 * Unit tests of snapshots in {@link RaftNode}: the log's base after compaction, the receiver rules
 * of InstallSnapshot (Figure 13), AppendEntries that start inside a snapshot, and taking a snapshot
 * every K applied entries.
 */
class InstallSnapshotTest {
  private static final List<Integer> CLUSTER = List.of(0, 1, 2);
  private static final RandomSource MIN = (min, max) -> min;

  private final SimStorage storage = new SimStorage();
  private final CounterStateMachine counter = new CounterStateMachine();

  private RaftNode follower(long snapshotEvery) {
    return new RaftNode(
        RaftConfig.withDefaults(1, CLUSTER).withSnapshotEvery(snapshotEvery),
        storage,
        MIN,
        counter,
        0);
  }

  private static LogEntry e(long term, long index) {
    return new LogEntry(term, index, "c" + index + "t" + term);
  }

  private static RaftMessage reply(Output output) {
    return output.messages().get(0).message();
  }

  @Test
  void compactionKeepsTheBaseTermAndTheEntriesAfterIt() {
    RaftLog log = new RaftLog(0, 0, List.of(e(1, 1), e(1, 2), e(2, 3), e(2, 4)));
    log.compactUpTo(2, 1);
    assertThat(log.snapshotIndex()).isEqualTo(2);
    assertThat(log.termAt(2)).isEqualTo(1); // the base
    assertThat(log.entryAt(3)).isEqualTo(e(2, 3));
    assertThat(log.lastIndex()).isEqualTo(4);
    assertThat(log.firstIndexOfTermEndingAt(4)).isEqualTo(3);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> log.entryAt(2))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("compacted");

    log.compactUpTo(10, 5); // beyond the end: empty log on the new base
    assertThat(log.lastIndex()).isEqualTo(10);
    assertThat(log.lastTerm()).isEqualTo(5);
  }

  @Test
  void takesASnapshotEveryKAppliedEntriesAndDropsThemFromStorage() {
    RaftNode f = follower(3);
    List<LogEntry> five = List.of(e(1, 1), e(1, 2), e(1, 3), e(1, 4), e(1, 5));
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, five, 5), 10);
    assertThat(f.lastApplied()).isEqualTo(5);
    assertThat(f.snapshotsTaken()).isEqualTo(1);
    assertThat(f.log().snapshotIndex()).isEqualTo(5);
    assertThat(storage.loadSnapshot()).isEqualTo(new Snapshot(5, 1, "5")); // the counter at 5
    assertThat(storage.loadLog()).isEmpty();
  }

  @Test
  void aRestartedServerStartsFromItsSnapshotAndTheEntriesAfterIt() {
    RaftNode f = follower(3);
    List<LogEntry> entries = List.of(e(1, 1), e(1, 2), e(1, 3), e(1, 4));
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, entries, 3), 10); // commit 3: snapshot at 3

    CounterStateMachine fresh = new CounterStateMachine();
    RaftNode restarted =
        new RaftNode(
            RaftConfig.withDefaults(1, CLUSTER).withSnapshotEvery(3), storage, MIN, fresh, 0);
    assertThat(fresh.count()).isEqualTo(3); // restored, not replayed
    assertThat(restarted.lastApplied()).isEqualTo(3);
    assertThat(restarted.commitIndex()).isEqualTo(3);
    assertThat(restarted.log().snapshotIndex()).isEqualTo(3);
    assertThat(restarted.log().lastIndex()).isEqualTo(4);
    assertThat(restarted.log().entryAt(4)).isEqualTo(e(1, 4));
  }

  @Test
  void installingASnapshotThatConflictsDiscardsTheWholeLog() {
    RaftNode f = follower(0);
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2), e(1, 3)), 1), 10);
    // A leader of term 3 has a snapshot up to index 2 whose last entry is from term 2.
    InstallSnapshotReply r =
        (InstallSnapshotReply) reply(f.onMessage(2, new InstallSnapshot(3, 2, 2, 2, "40"), 20));
    assertThat(r.matchIndex()).isEqualTo(2);
    assertThat(f.log().snapshotIndex()).isEqualTo(2);
    assertThat(f.log().lastIndex()).isEqualTo(2); // entry 3 (after a conflicting 2) is gone
    assertThat(counter.count()).isEqualTo(40);
    assertThat(f.commitIndex()).isEqualTo(2);
    assertThat(f.lastApplied()).isEqualTo(2);
    assertThat(f.leaderId()).isEqualTo(2);
    assertThat(storage.loadSnapshot()).isEqualTo(new Snapshot(2, 2, "40"));
    assertThat(storage.loadLog()).isEmpty(); // durable before the reply
  }

  @Test
  void installingASnapshotThatMatchesKeepsTheLaterEntries() {
    RaftNode f = follower(0);
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2), e(1, 3)), 0), 10);
    f.onMessage(0, new InstallSnapshot(1, 0, 2, 1, "2"), 20);
    assertThat(f.log().snapshotIndex()).isEqualTo(2);
    assertThat(f.log().lastIndex()).isEqualTo(3);
    assertThat(f.log().entryAt(3)).isEqualTo(e(1, 3));
    assertThat(storage.loadLog()).containsExactly(e(1, 3));
  }

  @Test
  void aSnapshotOfEntriesAlreadyCommittedIsIgnored() {
    RaftNode f = follower(0);
    f.onMessage(0, new AppendEntries(1, 0, 0, 0, List.of(e(1, 1), e(1, 2), e(1, 3)), 3), 10);
    InstallSnapshotReply r =
        (InstallSnapshotReply) reply(f.onMessage(0, new InstallSnapshot(1, 0, 2, 1, "99"), 20));
    assertThat(r.matchIndex()).isEqualTo(2);
    assertThat(counter.count()).isEqualTo(3); // not reset to the older state
    assertThat(f.log().snapshotIndex()).isZero();
  }

  @Test
  void aSnapshotFromAnOldTermIsRejected() {
    RaftNode f = follower(0);
    f.onMessage(0, new AppendEntries(5, 0, 0, 0, List.of(), 0), 10);
    InstallSnapshotReply r =
        (InstallSnapshotReply) reply(f.onMessage(2, new InstallSnapshot(4, 2, 9, 4, "9"), 20));
    assertThat(r.term()).isEqualTo(5);
    assertThat(r.matchIndex()).isZero();
    assertThat(f.log().snapshotIndex()).isZero();
  }

  @Test
  void appendEntriesThatStartInsideTheSnapshotAreAcceptedFromTheBase() {
    RaftNode f = follower(0);
    f.onMessage(0, new InstallSnapshot(1, 0, 5, 1, "5"), 10);
    // A delayed message that starts before the snapshot's end and carries entries 4 to 7.
    AppendEntriesReply r =
        (AppendEntriesReply)
            reply(
                f.onMessage(
                    0,
                    new AppendEntries(1, 0, 3, 1, List.of(e(1, 4), e(1, 5), e(1, 6), e(1, 7)), 6),
                    20));
    assertThat(r.success()).isTrue();
    assertThat(r.matchIndex()).isEqualTo(7);
    assertThat(f.log().lastIndex()).isEqualTo(7);
    assertThat(f.commitIndex()).isEqualTo(6);
    assertThat(counter.count()).isEqualTo(6); // 5 from the snapshot, then entry 6 applied
  }

  @Test
  void aLeaderSendsItsSnapshotToAFollowerThatNeedsCompactedEntries() {
    // A one-server view: node 0 leads alone in a 3-node config after an election it wins with
    // node 1's vote, then compacts, and node 2 asks for entry 1.
    SimStorage leaderStorage = new SimStorage();
    CounterStateMachine machine = new CounterStateMachine();
    RaftNode leader =
        new RaftNode(
            RaftConfig.withDefaults(0, CLUSTER).withSnapshotEvery(2),
            leaderStorage,
            MIN,
            machine,
            0);
    leader.onTick(150); // candidate in term 1
    leader.onMessage(1, new RequestVoteReply(1, true), 151);
    assertThat(leader.role()).isEqualTo(Role.LEADER);
    leader.propose("a", 152);
    leader.propose("b", 153);
    leader.onMessage(1, new AppendEntriesReply(1, true, 2, 0, 0), 154); // committed and applied
    assertThat(leader.log().snapshotIndex()).isEqualTo(2);

    Output out = leader.onMessage(2, new AppendEntriesReply(1, false, 0, 0, 1), 155);
    assertThat(out.messages()).hasSize(1);
    assertThat(out.messages().get(0).message()).isEqualTo(new InstallSnapshot(1, 0, 2, 1, "2"));
  }
}
