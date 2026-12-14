package raftkv.core;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import raftkv.storage.Storage;

/**
 * One Raft server, written from Figure 2 of the Raft paper (Ongaro and Ousterhout, extended
 * version): leader election (section 5.2), log replication with the commit rule (sections 5.3 and
 * 5.4), and snapshots with log compaction (section 7, Figure 13).
 *
 * <p>A RaftNode is a pure state machine. It has no threads, never reads a clock and never sends
 * anything: the caller passes in each message, tick or client command together with the current
 * time, and gets back an {@link Output} with the messages to send and the entries applied to the
 * {@link StateMachine}. The simulator ({@code raftkv.sim.RaftSimNode}) drives it in tests; the TCP
 * node process drives it in production. Durable state is written to {@link Storage} before a method
 * returns, so it is always saved before any reply leaves the server.
 */
public final class RaftNode {
  private final RaftConfig config;
  private final Storage storage;
  private final RandomSource random;
  private final StateMachine stateMachine;

  // Persistent state on all servers (Figure 2). Always equal to what is in storage.
  private long currentTerm;
  private Integer votedFor;
  private final RaftLog log;

  // Volatile state on all servers (Figure 2).
  private long commitIndex = 0;
  private long lastApplied = 0;

  // Volatile state on leaders (Figure 2), reinitialized after each election.
  private final TreeMap<Integer, Long> nextIndex = new TreeMap<>();
  private final TreeMap<Integer, Long> matchIndex = new TreeMap<>();

  // Bookkeeping that is not in Figure 2.
  private Role role = Role.FOLLOWER;
  private Integer leaderId = null; // the leader of currentTerm, if known (for redirecting clients)
  private long electionDeadline;
  private long nextHeartbeatAt = 0;
  private final TreeSet<Integer> votesReceived = new TreeSet<>();

  // Section 7: the latest snapshot (null if none). The log's base is always its last entry.
  private Snapshot snapshot;
  private long snapshotsTaken = 0;
  private long snapshotsInstalled = 0;

  /** Collects what one input produces; returned as an {@link Output}. */
  private static final class Outbox {
    final List<Send> messages = new ArrayList<>();
    final List<Applied> applied = new ArrayList<>();

    Output toOutput() {
      return new Output(messages, applied);
    }
  }

  /**
   * Starts (or restarts) a server from whatever its storage holds, as a follower. The state machine
   * starts from the stored snapshot, if any (everything in it was committed and applied), else
   * empty; the committed entries after it are applied again once the commit index is learned.
   */
  public RaftNode(
      RaftConfig config,
      Storage storage,
      RandomSource random,
      StateMachine stateMachine,
      long now) {
    this.config = config;
    this.storage = storage;
    this.random = random;
    this.stateMachine = stateMachine;
    this.currentTerm = storage.currentTerm();
    this.votedFor = storage.votedFor();
    this.snapshot = storage.loadSnapshot();
    if (snapshot == null) {
      this.log = new RaftLog(0, 0, storage.loadLog());
    } else {
      this.log =
          new RaftLog(snapshot.lastIncludedIndex(), snapshot.lastIncludedTerm(), storage.loadLog());
      stateMachine.restoreSnapshot(snapshot.data());
      commitIndex = snapshot.lastIncludedIndex();
      lastApplied = snapshot.lastIncludedIndex();
    }
    resetElectionTimer(now);
  }

  // ---- Inputs ---------------------------------------------------------------------------------

  /** Called regularly; starts an election or sends heartbeats when their time has come. */
  public Output onTick(long now) {
    Outbox out = new Outbox();
    if (role == Role.LEADER) {
      if (now >= nextHeartbeatAt) {
        sendAppendEntriesToAll(now, out);
      }
    } else if (now >= electionDeadline) {
      // Fig. 2, Followers rule 2 and Candidates rule 4: if the election timeout elapses without
      // hearing from a leader or granting a vote, start a (new) election.
      startElection(now, out);
    }
    return finish(out);
  }

  /** Handles one message from server {@code from}. */
  public Output onMessage(int from, RaftMessage message, long now) {
    Outbox out = new Outbox();
    // Fig. 2, All Servers rule 2: if a message contains term T > currentTerm, set currentTerm = T
    // and convert to follower. This is how stale leaders and candidates find out they are stale.
    if (message.term() > currentTerm) {
      stepDown(message.term(), now);
    }
    switch (message) {
      case RequestVote request -> handleRequestVote(from, request, now, out);
      case RequestVoteReply reply -> handleRequestVoteReply(from, reply, now, out);
      case AppendEntries request -> handleAppendEntries(from, request, now, out);
      case AppendEntriesReply reply -> handleAppendEntriesReply(from, reply, out);
      case InstallSnapshot request -> handleInstallSnapshot(from, request, now, out);
      case InstallSnapshotReply reply -> handleInstallSnapshotReply(from, reply, out);
    }
    return finish(out);
  }

  /**
   * A client command. Only the leader accepts it (Fig. 2, Leaders rule 2: "If command received from
   * client: append entry to local log"); it is replicated at once and applied once committed.
   */
  public ProposeResult propose(String command, long now) {
    Outbox out = new Outbox();
    if (role != Role.LEADER) {
      return ProposeResult.notLeader(leaderId, finish(out));
    }
    LogEntry entry = new LogEntry(currentTerm, log.lastIndex() + 1, command);
    log.append(entry);
    storage.appendLog(List.of(entry));
    advanceCommitIndex(out); // a one-server cluster commits at once
    sendAppendEntriesToAll(now, out);
    return new ProposeResult(true, entry.index(), entry.term(), leaderId, finish(out));
  }

  /**
   * Makes everything written while handling this input durable, then hands back the output. This is
   * the single place that enforces "persist before replying" (Figure 2: "Updated on stable storage
   * before responding to RPCs"): no message leaves before {@code sync()} returns.
   */
  private Output finish(Outbox out) {
    storage.sync();
    return out.toOutput();
  }

  // ---- Elections (section 5.2) ----------------------------------------------------------------

  private void startElection(long now, Outbox out) {
    // Fig. 2, Candidates: increment currentTerm, vote for self, reset the election timer,
    // send RequestVote to all other servers.
    currentTerm++;
    role = Role.CANDIDATE;
    votedFor = config.nodeId();
    leaderId = null;
    persistTermAndVote();
    votesReceived.clear();
    votesReceived.add(config.nodeId());
    resetElectionTimer(now);
    if (votesReceived.size() >= config.majority()) {
      becomeLeader(now, out); // a one-server cluster elects itself
      return;
    }
    for (int peer : config.peers()) {
      out.messages.add(
          new Send(
              peer,
              new RequestVote(currentTerm, config.nodeId(), log.lastIndex(), log.lastTerm())));
    }
  }

  private void handleRequestVote(int from, RequestVote request, long now, Outbox out) {
    // Fig. 2, RequestVote receiver rule 1: reply false if term < currentTerm. (A higher term was
    // already adopted above, so here the request is either stale or for our current term.)
    boolean termOk = request.term() == currentTerm;
    // Rule 2: grant only if we have not voted for someone else in this term ...
    boolean notVotedForOther = votedFor == null || votedFor == request.candidateId();
    // ... and the candidate's log is at least as up-to-date as ours (section 5.4.1). This is
    // what guarantees that a new leader holds every committed entry (Leader Completeness).
    boolean logOk = isAtLeastAsUpToDate(request.lastLogTerm(), request.lastLogIndex());
    boolean grant = termOk && notVotedForOther && logOk;
    if (grant) {
      votedFor = request.candidateId();
      persistTermAndVote(); // the vote must be durable before the reply leaves (section 5.2)
      resetElectionTimer(now); // Fig. 2, Followers rule 2: granting a vote resets the timer
    }
    out.messages.add(new Send(from, new RequestVoteReply(currentTerm, grant)));
  }

  private void handleRequestVoteReply(int from, RequestVoteReply reply, long now, Outbox out) {
    if (role != Role.CANDIDATE || reply.term() != currentTerm) {
      return; // a late answer from an earlier election
    }
    if (reply.voteGranted()) {
      votesReceived.add(from);
      // Fig. 2, Candidates rule 2: votes from a majority of servers -> become leader.
      if (votesReceived.size() >= config.majority()) {
        becomeLeader(now, out);
      }
    }
  }

  private void becomeLeader(long now, Outbox out) {
    role = Role.LEADER;
    leaderId = config.nodeId();
    // Fig. 2, "Volatile state on leaders": nextIndex starts just after the leader's last entry,
    // matchIndex at 0, for every follower.
    for (int peer : config.peers()) {
      nextIndex.put(peer, log.lastIndex() + 1);
      matchIndex.put(peer, 0L);
    }
    // Fig. 2, Leaders rule 1: upon election, send initial AppendEntries (heartbeats) to each
    // server, and repeat during idle periods to prevent election timeouts.
    sendAppendEntriesToAll(now, out);
  }

  // ---- Log replication, leader side (sections 5.3 and 5.4) -----------------------------------

  private void sendAppendEntriesToAll(long now, Outbox out) {
    for (int peer : config.peers()) {
      sendAppendEntries(peer, out);
    }
    nextHeartbeatAt = now + config.heartbeatIntervalMillis();
  }

  /**
   * Fig. 2, Leaders rule 3: send the follower the entries starting at its nextIndex (none if it is
   * up to date: then this is a heartbeat). nextIndex then moves past what was sent, so the next
   * message carries only newer entries (pipelining, ADR 0005). If a message is lost, the follower
   * rejects the next one and nextIndex moves back.
   *
   * <p>Section 7: if the entries the follower needs were already compacted into the snapshot, send
   * the snapshot instead.
   */
  private void sendAppendEntries(int peer, Outbox out) {
    long next = nextIndex.get(peer);
    if (next <= log.snapshotIndex()) {
      sendSnapshot(peer, out);
      return;
    }
    long prevLogIndex = next - 1;
    List<LogEntry> entries = log.entriesFrom(next, config.maxEntriesPerAppend());
    out.messages.add(
        new Send(
            peer,
            new AppendEntries(
                currentTerm,
                config.nodeId(),
                prevLogIndex,
                log.termAt(prevLogIndex),
                entries,
                commitIndex)));
    nextIndex.put(peer, next + entries.size());
  }

  /** Figure 13: the whole snapshot in one message; nextIndex moves past it, as for entries. */
  private void sendSnapshot(int peer, Outbox out) {
    out.messages.add(
        new Send(
            peer,
            new InstallSnapshot(
                currentTerm,
                config.nodeId(),
                snapshot.lastIncludedIndex(),
                snapshot.lastIncludedTerm(),
                snapshot.data())));
    nextIndex.put(peer, snapshot.lastIncludedIndex() + 1);
  }

  private void handleAppendEntriesReply(int from, AppendEntriesReply reply, Outbox out) {
    if (role != Role.LEADER || reply.term() != currentTerm) {
      return; // a late answer to a leader of an earlier term
    }
    if (reply.success()) {
      recordFollowerProgress(from, reply.matchIndex(), out);
    } else {
      // Fig. 2, Leaders rule 3.2: the follower's log does not match at prevLogIndex; move
      // nextIndex back and retry. Section 5.3: jump straight to the start of the conflicting
      // term (or the end of a short log) instead of one entry per round trip (ADR 0005).
      long retryFrom = reply.conflictIndex();
      retryFrom = Math.max(retryFrom, matchIndex.get(from) + 1); // never behind a known match
      retryFrom = Math.min(retryFrom, log.lastIndex() + 1);
      nextIndex.put(from, retryFrom);
      sendAppendEntries(from, out); // sends the snapshot if retryFrom is inside it
    }
  }

  private void handleInstallSnapshotReply(int from, InstallSnapshotReply reply, Outbox out) {
    if (role != Role.LEADER || reply.term() != currentTerm) {
      return;
    }
    recordFollowerProgress(from, reply.matchIndex(), out);
  }

  /**
   * Fig. 2, Leaders rule 3.1: the follower holds everything up to {@code followerMatch}; update
   * nextIndex and matchIndex. Replies can arrive out of order, so matchIndex only ever grows.
   */
  private void recordFollowerProgress(int from, long followerMatch, Outbox out) {
    if (followerMatch > matchIndex.get(from)) {
      matchIndex.put(from, followerMatch);
    }
    nextIndex.put(from, Math.max(nextIndex.get(from), matchIndex.get(from) + 1));
    advanceCommitIndex(out);
    if (nextIndex.get(from) <= log.lastIndex()) {
      sendAppendEntries(from, out); // more than one message's worth was missing
    }
  }

  /**
   * Fig. 2, Leaders rule 4: if there is an N > commitIndex such that a majority of matchIndex[i] >=
   * N and log[N].term == currentTerm, set commitIndex = N.
   *
   * <p>The "current term" condition is section 5.4.2: an entry from an earlier term may be stored
   * on a majority and still be overwritten by a later leader (Figure 8). Entries from earlier terms
   * are committed only indirectly, when an entry of the current term after them commits.
   */
  private void advanceCommitIndex(Outbox out) {
    boolean currentTermOnly = !config.has(Mutation.COMMIT_ENTRIES_FROM_PREVIOUS_TERMS);
    for (long n = log.lastIndex(); n > commitIndex; n--) {
      if (log.termAt(n) != currentTerm) {
        if (currentTermOnly) {
          break; // every earlier entry is from an earlier term too
        }
      }
      if (replicaCount(n) >= config.majority()) {
        commitIndex = n;
        break;
      }
    }
    applyCommitted(out);
  }

  /** How many servers (including this leader) are known to store the entry at {@code index}. */
  private int replicaCount(long index) {
    int count = 1;
    for (long match : matchIndex.values()) {
      if (match >= index) {
        count++;
      }
    }
    return count;
  }

  // ---- Log replication, follower side ---------------------------------------------------------

  private void handleAppendEntries(int from, AppendEntries request, long now, Outbox out) {
    // Fig. 2, AppendEntries receiver rule 1: reply false if term < currentTerm.
    if (request.term() < currentTerm) {
      out.messages.add(new Send(from, new AppendEntriesReply(currentTerm, false, 0, 0, 0)));
      return;
    }
    if (role == Role.LEADER) {
      // Two leaders in one term would break Election Safety; the safety checker reports it.
      out.messages.add(new Send(from, new AppendEntriesReply(currentTerm, false, 0, 0, 0)));
      return;
    }
    // Section 5.2: a candidate that hears from the leader of its term becomes a follower.
    role = Role.FOLLOWER;
    leaderId = request.leaderId();
    resetElectionTimer(now); // Fig. 2, Followers rule 2: we heard from the current leader

    // Rule 2: reply false if the log has no entry at prevLogIndex whose term is prevLogTerm.
    // If prevLogIndex is inside our snapshot there is nothing to compare: everything in a snapshot
    // is committed, and every leader holds the committed entries (Leader Completeness), so the
    // logs match there. The entries of the message that fall inside the snapshot are skipped.
    if (request.prevLogIndex() >= log.snapshotIndex()) {
      if (request.prevLogIndex() > log.lastIndex()) {
        out.messages.add(
            new Send(from, new AppendEntriesReply(currentTerm, false, 0, 0, log.lastIndex() + 1)));
        return;
      }
      long termThere = log.termAt(request.prevLogIndex());
      if (termThere != request.prevLogTerm()) {
        long firstOfTerm = log.firstIndexOfTermEndingAt(request.prevLogIndex());
        out.messages.add(
            new Send(from, new AppendEntriesReply(currentTerm, false, 0, termThere, firstOfTerm)));
        return;
      }
    }

    // Rules 3 and 4: delete an existing entry that conflicts with a new one (same index,
    // different term) and everything after it; append the new entries not already present.
    // Entries that already match are kept: a delayed, duplicated AppendEntries must never cut
    // off entries that a newer message added.
    List<LogEntry> appended = new ArrayList<>();
    for (LogEntry entry : request.entries()) {
      if (entry.index() <= log.snapshotIndex()) {
        continue; // already in the snapshot
      }
      if (entry.index() <= log.lastIndex()) {
        if (log.termAt(entry.index()) == entry.term()) {
          continue;
        }
        log.truncateFrom(entry.index());
        storage.truncateLog(entry.index());
      }
      log.append(entry);
      appended.add(entry);
    }
    if (!appended.isEmpty()) {
      storage.appendLog(appended);
    }

    // Rule 5: if leaderCommit > commitIndex, set commitIndex = min(leaderCommit, index of last
    // new entry). Only entries verified to match the leader's log may be committed here.
    long lastVerifiedIndex = request.prevLogIndex() + request.entries().size();
    long newCommit = Math.min(request.leaderCommit(), lastVerifiedIndex);
    if (newCommit > commitIndex) {
      commitIndex = newCommit;
      applyCommitted(out);
    }
    // Everything up to the snapshot matches too (see rule 2 above).
    long matched = Math.max(lastVerifiedIndex, log.snapshotIndex());
    out.messages.add(new Send(from, new AppendEntriesReply(currentTerm, true, matched, 0, 0)));
  }

  // ---- Snapshots, follower side (section 7, Figure 13) ----------------------------------------

  private void handleInstallSnapshot(int from, InstallSnapshot request, long now, Outbox out) {
    // Fig. 13, receiver rule 1: reply immediately if term < currentTerm.
    if (request.term() < currentTerm || role == Role.LEADER) {
      out.messages.add(new Send(from, new InstallSnapshotReply(currentTerm, 0)));
      return;
    }
    // As for AppendEntries: this is the leader of our term.
    role = Role.FOLLOWER;
    leaderId = request.leaderId();
    resetElectionTimer(now);

    // Rules 2 to 5 (chunks) do not apply: the snapshot arrives whole. If we have already
    // committed everything it covers, we have those entries (or a newer snapshot): ignore it.
    if (request.lastIncludedIndex() > commitIndex) {
      installSnapshot(
          new Snapshot(request.lastIncludedIndex(), request.lastIncludedTerm(), request.data()));
    }
    out.messages.add(
        new Send(from, new InstallSnapshotReply(currentTerm, request.lastIncludedIndex())));
  }

  private void installSnapshot(Snapshot received) {
    long index = received.lastIncludedIndex();
    // Rule 6: if an existing entry has the same index and term as the snapshot's last included
    // entry, keep the entries that follow it. Rule 7: otherwise discard the entire log.
    boolean keepLaterEntries =
        index <= log.lastIndex() && log.termAt(index) == received.lastIncludedTerm();
    if (!keepLaterEntries && log.lastIndex() > index) {
      // Truncate before saving the snapshot, so FileStorage writes both in one step (ADR 0010).
      log.truncateFrom(index + 1);
      storage.truncateLog(index + 1);
    }
    log.compactUpTo(index, received.lastIncludedTerm());
    storage.saveSnapshot(received);
    // Rule 8: reset the state machine using the snapshot's contents.
    stateMachine.restoreSnapshot(received.data());
    snapshot = received;
    commitIndex = index;
    lastApplied = index;
    snapshotsInstalled++;
  }

  // ---- Applying committed entries -------------------------------------------------------------

  /** Fig. 2, All Servers rule 1: if commitIndex > lastApplied, apply entries in order. */
  private void applyCommitted(Outbox out) {
    while (lastApplied < commitIndex) {
      lastApplied++;
      LogEntry entry = log.entryAt(lastApplied);
      String result = stateMachine.apply(entry);
      out.applied.add(new Applied(entry, result));
    }
    maybeTakeSnapshot();
  }

  /**
   * Section 7: "Each server takes snapshots independently, covering just the committed entries in
   * its log." Here: every {@code snapshotEveryEntries} applied entries (ADR 0010). The entries it
   * covers leave the log, in memory and on disk.
   */
  private void maybeTakeSnapshot() {
    long every = config.snapshotEveryEntries();
    if (every == 0 || lastApplied - log.snapshotIndex() < every) {
      return;
    }
    Snapshot taken =
        new Snapshot(lastApplied, log.termAt(lastApplied), stateMachine.takeSnapshot());
    log.compactUpTo(taken.lastIncludedIndex(), taken.lastIncludedTerm());
    storage.saveSnapshot(taken);
    snapshot = taken;
    snapshotsTaken++;
  }

  // ---- Helpers --------------------------------------------------------------------------------

  /** Adopts a newer term and becomes a follower with no vote in that term. */
  private void stepDown(long newTerm, long now) {
    boolean wasLeaderOrCandidate = role != Role.FOLLOWER;
    currentTerm = newTerm;
    votedFor = null;
    role = Role.FOLLOWER;
    leaderId = null;
    persistTermAndVote();
    if (wasLeaderOrCandidate) {
      // A former leader has no running election timer; give it a fresh one rather than letting
      // it start an election on the very next tick (ADR 0003).
      resetElectionTimer(now);
    }
  }

  private void resetElectionTimer(long now) {
    // Section 5.2: randomized timeouts make split votes rare and resolve them quickly.
    electionDeadline =
        now + random.between(config.electionTimeoutMinMillis(), config.electionTimeoutMaxMillis());
  }

  private void persistTermAndVote() {
    // The mutation saves "no vote", so a restarted server forgets whom it voted for.
    Integer durableVote = config.has(Mutation.SKIP_PERSISTING_VOTED_FOR) ? null : votedFor;
    storage.saveTermAndVote(currentTerm, durableVote);
  }

  /** Section 5.4.1: compare last terms first; with equal last terms, the longer log wins. */
  private boolean isAtLeastAsUpToDate(long otherLastTerm, long otherLastIndex) {
    if (otherLastTerm != log.lastTerm()) {
      return otherLastTerm > log.lastTerm();
    }
    return otherLastIndex >= log.lastIndex();
  }

  // ---- Read-only view for the simulator, checkers and tests ------------------------------------

  public int id() {
    return config.nodeId();
  }

  public Role role() {
    return role;
  }

  public long currentTerm() {
    return currentTerm;
  }

  public Integer votedFor() {
    return votedFor;
  }

  /** The leader of the current term if this server knows it, else null. */
  public Integer leaderId() {
    return leaderId;
  }

  public long commitIndex() {
    return commitIndex;
  }

  public long lastApplied() {
    return lastApplied;
  }

  /** The latest snapshot (taken or installed), or null if there is none. */
  public Snapshot snapshot() {
    return snapshot;
  }

  /** How many snapshots this server object took itself (for tests). */
  public long snapshotsTaken() {
    return snapshotsTaken;
  }

  /** How many snapshots this server object installed from a leader (for tests). */
  public long snapshotsInstalled() {
    return snapshotsInstalled;
  }

  /** The log, for reading. Only this class changes it. */
  public RaftLog log() {
    return log;
  }
}
