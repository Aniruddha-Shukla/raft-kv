package raftkv.check;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import raftkv.core.Applied;
import raftkv.core.LogEntry;
import raftkv.core.RaftLog;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.sim.ApplyListener;
import raftkv.sim.KvCluster;
import raftkv.sim.RaftCluster;
import raftkv.sim.RaftHost;
import raftkv.sim.Simulator;
import raftkv.sim.StepListener;

/**
 * Checks Raft's five safety properties (Figure 3 of the paper) after every simulator step and
 * throws {@link InvariantViolation} the moment one breaks.
 *
 * <p>Attach it to a cluster with {@link #attachTo(RaftCluster)}; the Raft tests and the chaos
 * runner do. It only reads the servers' state, never changes the run. To stay fast it checks only
 * what changed in each step: each log reports the lowest index that changed, and the checker
 * remembers what it saw last time for every server.
 *
 * <p>Snapshots (section 7): entries up to a server's snapshot index are no longer in its log. The
 * checker treats them as present when that snapshot's last entry (index, term) is the committed
 * one, which it checks every time a server's snapshot changes ({@link #snapshotIsCommitted}). Every
 * earlier entry in the snapshot then matches the committed log by Log Matching.
 */
public final class SafetyChecker implements StepListener, ApplyListener {

  /** What the checker remembers about a server between steps. */
  private record LastSeen(RaftNode raft, Role role, long term, long lastIndex, long commitIndex) {}

  /** What every log that holds entry (index, term) must agree on (see {@link #logMatching}). */
  private record EntryFacts(String command, long previousTerm) {}

  /** An entry some server committed, and the term of the leader that committed it. */
  private record Committed(LogEntry entry, long committedInTerm) {}

  private final TreeMap<Long, Integer> leaderOfTerm = new TreeMap<>();
  private final TreeMap<Long, TreeMap<Long, EntryFacts>> entryFacts = new TreeMap<>();
  private final TreeMap<Long, Committed> committed = new TreeMap<>();
  private final TreeMap<Long, LogEntry> appliedAt = new TreeMap<>();
  private final TreeMap<Integer, LastSeen> lastSeen = new TreeMap<>();
  private long now;

  /** Registers this checker on the cluster's simulator and for its applied entries. */
  public SafetyChecker attachTo(RaftCluster cluster) {
    cluster.sim().addStepListener(this);
    cluster.addApplyListener(this);
    return this;
  }

  /** Registers this checker on a key-value cluster's simulator and for its applied entries. */
  public SafetyChecker attachTo(KvCluster cluster) {
    cluster.sim().addStepListener(this);
    cluster.addApplyListener(this);
    return this;
  }

  @Override
  public void afterStep(Simulator sim) {
    List<RaftNode> running = new ArrayList<>();
    for (int id : sim.nodeIds()) {
      if (sim.node(id) instanceof RaftHost host) {
        running.add(host.raft());
      }
    }
    check(running, sim.now());
  }

  /** Runs every check on these running servers (also called directly by hand-built tests). */
  public void check(List<RaftNode> running, long now) {
    this.now = now;
    forgetServersNotRunning(running);
    electionSafety(running);
    for (RaftNode raft : running) {
      LastSeen before = lastSeen.get(raft.id());
      if (before != null && before.raft() != raft) {
        before = null; // the server restarted: a new object with no volatile state
      }
      long changedFrom = raft.log().takeLowestChangedIndex();
      snapshotIsCommitted(raft);
      leaderAppendOnly(raft, before, changedFrom);
      logMatching(raft, changedFrom);
      recordCommitted(raft, before);
      leaderCompleteness(raft, before);
      lastSeen.put(
          raft.id(),
          new LastSeen(
              raft, raft.role(), raft.currentTerm(), raft.log().lastIndex(), raft.commitIndex()));
    }
  }

  /**
   * Election Safety: at most one leader can be elected in a given term. Remembers every leader ever
   * seen, so two leaders of the same term are caught even if the first one crashed before the
   * second was elected.
   */
  public void electionSafety(List<RaftNode> running) {
    for (RaftNode raft : running) {
      if (raft.role() != Role.LEADER) {
        continue;
      }
      Integer earlier = leaderOfTerm.putIfAbsent(raft.currentTerm(), raft.id());
      if (earlier != null && earlier != raft.id()) {
        fail(
            "Election Safety",
            "servers "
                + earlier
                + " and "
                + raft.id()
                + " were both leader in term "
                + raft.currentTerm());
      }
    }
  }

  /**
   * Leader Append-Only: a leader never overwrites or deletes entries in its log; it only appends.
   * If a server was leader in the same term before and after this step, nothing at or below its old
   * last index may have changed.
   */
  private void leaderAppendOnly(RaftNode raft, LastSeen before, long changedFrom) {
    boolean leaderThroughout =
        before != null
            && before.role() == Role.LEADER
            && raft.role() == Role.LEADER
            && before.term() == raft.currentTerm();
    if (leaderThroughout && changedFrom <= before.lastIndex()) {
      fail(
          "Leader Append-Only",
          "leader "
              + raft.id()
              + " of term "
              + raft.currentTerm()
              + " changed its log at index "
              + changedFrom
              + " (its last index was "
              + before.lastIndex()
              + ")");
    }
  }

  /**
   * Log Matching: if two logs contain an entry with the same index and term, the logs are identical
   * in all entries up through that index.
   *
   * <p>Checked by induction instead of comparing whole logs: a leader creates at most one entry per
   * (index, term), so every log holding (index, term) must agree on its command and on the term of
   * the entry just before it. If they agree on the previous (index - 1, term), the same argument
   * applies there, all the way down to index 1. So it is enough to record, for every (index, term)
   * ever seen, its command and previous term, and compare each changed entry.
   */
  private void logMatching(RaftNode raft, long changedFrom) {
    if (changedFrom == RaftLog.NOTHING_CHANGED) {
      return;
    }
    RaftLog log = raft.log();
    long from = Math.max(changedFrom, log.snapshotIndex() + 1);
    for (long index = from; index <= log.lastIndex(); index++) {
      LogEntry entry = log.entryAt(index);
      EntryFacts facts = new EntryFacts(entry.command(), log.termAt(index - 1));
      EntryFacts seen =
          entryFacts.computeIfAbsent(index, i -> new TreeMap<>()).putIfAbsent(entry.term(), facts);
      if (seen != null && !seen.equals(facts)) {
        fail(
            "Log Matching",
            "server "
                + raft.id()
                + " has entry (index "
                + index
                + ", term "
                + entry.term()
                + ") = "
                + facts
                + " but another log had "
                + seen);
      }
    }
  }

  /**
   * Records newly committed entries. Two servers committing different entries at one index is a
   * State Machine Safety violation in the making, so it is reported at once.
   */
  private void recordCommitted(RaftNode raft, LastSeen before) {
    long previousCommit = before == null ? 0 : before.commitIndex();
    // Entries inside the snapshot are checked through the snapshot (snapshotIsCommitted).
    long from = Math.max(previousCommit, raft.log().snapshotIndex()) + 1;
    for (long index = from; index <= raft.commitIndex(); index++) {
      LogEntry entry = raft.log().entryAt(index);
      Committed earlier = committed.get(index);
      if (earlier == null) {
        committed.put(index, new Committed(entry, raft.currentTerm()));
        checkLeadersHoldNewlyCommitted(index, entry, raft.currentTerm());
      } else if (!earlier.entry().equals(entry)) {
        fail(
            "State Machine Safety",
            "index "
                + index
                + " was committed as "
                + earlier.entry()
                + " but server "
                + raft.id()
                + " committed "
                + entry);
      }
    }
  }

  /**
   * Leader Completeness: if a log entry is committed in a given term, it is present in the logs of
   * the leaders of all higher terms. Checked when a server becomes leader (against everything
   * committed in earlier terms) ...
   */
  private void leaderCompleteness(RaftNode raft, LastSeen before) {
    boolean newLeader =
        raft.role() == Role.LEADER
            && (before == null
                || before.role() != Role.LEADER
                || before.term() != raft.currentTerm());
    if (!newLeader) {
      return;
    }
    for (Map.Entry<Long, Committed> entry : committed.entrySet()) {
      if (entry.getValue().committedInTerm() < raft.currentTerm()) {
        requireInLog(raft, entry.getKey(), entry.getValue().entry());
      }
    }
  }

  /** ... and when an entry is committed (against every leader of a higher term). */
  private void checkLeadersHoldNewlyCommitted(long index, LogEntry entry, long committedInTerm) {
    for (Map.Entry<Integer, LastSeen> seen : lastSeen.entrySet()) {
      LastSeen leader = seen.getValue();
      if (leader.role() == Role.LEADER && leader.raft().currentTerm() > committedInTerm) {
        requireInLog(leader.raft(), index, entry);
      }
    }
  }

  private void requireInLog(RaftNode leader, long index, LogEntry entry) {
    RaftLog log = leader.log();
    if (index <= log.snapshotIndex()) {
      return; // in the leader's snapshot, which snapshotIsCommitted has checked
    }
    if (index > log.lastIndex() || !log.entryAt(index).equals(entry)) {
      fail(
          "Leader Completeness",
          "leader "
              + leader.id()
              + " of term "
              + leader.currentTerm()
              + " lacks committed entry "
              + entry);
    }
  }

  /**
   * A snapshot may only cover committed entries: its last entry (index, term) must be the entry
   * committed at that index, and the server must have committed that far. Checked whenever the
   * server's snapshot index is new to the checker.
   */
  private void snapshotIsCommitted(RaftNode raft) {
    RaftLog log = raft.log();
    long index = log.snapshotIndex();
    if (index == 0) {
      return;
    }
    if (index > raft.commitIndex()) {
      fail(
          "State Machine Safety",
          "server "
              + raft.id()
              + " has a snapshot up to "
              + index
              + " beyond its commit index "
              + raft.commitIndex());
    }
    Committed known = committed.get(index);
    if (known != null && known.entry().term() != log.snapshotTerm()) {
      fail(
          "State Machine Safety",
          "server "
              + raft.id()
              + " has a snapshot ending at (index "
              + index
              + ", term "
              + log.snapshotTerm()
              + ") but "
              + known.entry()
              + " was committed there");
    }
  }

  /**
   * State Machine Safety: if a server has applied a log entry at a given index, no other server
   * ever applies a different entry for that index.
   */
  @Override
  public void onApply(int nodeId, Applied applied) {
    LogEntry entry = applied.entry();
    LogEntry earlier = appliedAt.putIfAbsent(entry.index(), entry);
    if (earlier != null && !earlier.equals(entry)) {
      fail(
          "State Machine Safety",
          "server "
              + nodeId
              + " applied "
              + entry
              + " at index "
              + entry.index()
              + " but "
              + earlier
              + " was applied there before");
    }
  }

  private void forgetServersNotRunning(List<RaftNode> running) {
    List<Integer> gone = new ArrayList<>();
    for (Map.Entry<Integer, LastSeen> seen : lastSeen.entrySet()) {
      if (!running.contains(seen.getValue().raft())) {
        gone.add(seen.getKey());
      }
    }
    for (int id : gone) {
      lastSeen.remove(id);
    }
  }

  /** How many distinct terms had a leader; tests use it to show the checks were not vacuous. */
  public int termsWithALeader() {
    return leaderOfTerm.size();
  }

  /** Highest index known to be committed (0 if none). */
  public long highestCommittedIndex() {
    return committed.isEmpty() ? 0 : committed.lastKey();
  }

  private void fail(String invariant, String details) {
    throw new InvariantViolation(invariant, details + " (t=" + now + ")");
  }
}
