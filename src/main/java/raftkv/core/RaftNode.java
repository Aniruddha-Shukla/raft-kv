package raftkv.core;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import raftkv.storage.Storage;

/**
 * One Raft server, written from Figure 2 of the Raft paper (Ongaro and Ousterhout, extended
 * version). This phase implements leader election (section 5.2).
 *
 * <p>A RaftNode is a pure state machine. It has no threads, never reads a clock and never sends
 * anything: the caller passes in each message or tick together with the current time, and gets back
 * the messages to send. The simulator ({@code raftkv.sim.RaftSimNode}) drives it in tests; the TCP
 * node process drives it in production. Durable state is written to {@link Storage} before a method
 * returns, so it is always saved before any reply leaves the server.
 */
public final class RaftNode {
  private final RaftConfig config;
  private final Storage storage;
  private final RandomSource random;

  // Persistent state on all servers (Figure 2). Always equal to what is in storage.
  private long currentTerm;
  private Integer votedFor;

  // Volatile state.
  private Role role = Role.FOLLOWER;
  private Integer leaderId = null; // the leader of currentTerm, if known (for redirecting clients)
  private long electionDeadline;
  private long nextHeartbeatAt = 0;
  private final TreeSet<Integer> votesReceived = new TreeSet<>();

  /** Starts (or restarts) a server from whatever its storage holds, as a follower. */
  public RaftNode(RaftConfig config, Storage storage, RandomSource random, long now) {
    this.config = config;
    this.storage = storage;
    this.random = random;
    this.currentTerm = storage.currentTerm();
    this.votedFor = storage.votedFor();
    resetElectionTimer(now);
  }

  // ---- Inputs ---------------------------------------------------------------------------------

  /** Called regularly; starts an election or sends heartbeats when their time has come. */
  public List<Send> onTick(long now) {
    List<Send> out = new ArrayList<>();
    if (role == Role.LEADER) {
      if (now >= nextHeartbeatAt) {
        sendHeartbeats(now, out);
      }
    } else if (now >= electionDeadline) {
      // Fig. 2, Followers rule 2 and Candidates rule 4: if the election timeout elapses without
      // hearing from a leader or granting a vote, start a (new) election.
      startElection(now, out);
    }
    return out;
  }

  /** Handles one message from server {@code from}. */
  public List<Send> onMessage(int from, RaftMessage message, long now) {
    List<Send> out = new ArrayList<>();
    // Fig. 2, All Servers rule 2: if a message contains term T > currentTerm, set currentTerm = T
    // and convert to follower. This is how stale leaders and candidates find out they are stale.
    if (message.term() > currentTerm) {
      stepDown(message.term(), now);
    }
    switch (message) {
      case RequestVote request -> handleRequestVote(from, request, now, out);
      case RequestVoteReply reply -> handleRequestVoteReply(from, reply, now, out);
      case AppendEntries request -> handleAppendEntries(from, request, now, out);
      case AppendEntriesReply reply -> handleAppendEntriesReply(from, reply);
    }
    return out;
  }

  // ---- Elections (section 5.2) ----------------------------------------------------------------

  private void startElection(long now, List<Send> out) {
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
      out.add(
          new Send(
              peer, new RequestVote(currentTerm, config.nodeId(), lastLogIndex(), lastLogTerm())));
    }
  }

  private void handleRequestVote(int from, RequestVote request, long now, List<Send> out) {
    // Fig. 2, RequestVote receiver rule 1: reply false if term < currentTerm. (A higher term was
    // already adopted above, so here the request is either stale or for our current term.)
    boolean termOk = request.term() == currentTerm;
    // Rule 2: grant only if we have not voted for someone else in this term ...
    boolean notVotedForOther = votedFor == null || votedFor == request.candidateId();
    // ... and the candidate's log is at least as up-to-date as ours (section 5.4.1).
    boolean logOk = isAtLeastAsUpToDate(request.lastLogTerm(), request.lastLogIndex());
    boolean grant = termOk && notVotedForOther && logOk;
    if (grant) {
      votedFor = request.candidateId();
      persistTermAndVote(); // the vote must be durable before the reply leaves (section 5.2)
      resetElectionTimer(now); // Fig. 2, Followers rule 2: granting a vote resets the timer
    }
    out.add(new Send(from, new RequestVoteReply(currentTerm, grant)));
  }

  private void handleRequestVoteReply(int from, RequestVoteReply reply, long now, List<Send> out) {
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

  private void becomeLeader(long now, List<Send> out) {
    role = Role.LEADER;
    leaderId = config.nodeId();
    // Fig. 2, Leaders rule 1: upon election, send initial empty AppendEntries (heartbeats) to
    // each server, and repeat during idle periods to prevent election timeouts.
    sendHeartbeats(now, out);
  }

  private void sendHeartbeats(long now, List<Send> out) {
    for (int peer : config.peers()) {
      out.add(
          new Send(
              peer,
              new AppendEntries(
                  currentTerm, config.nodeId(), lastLogIndex(), lastLogTerm(), List.of(), 0)));
    }
    nextHeartbeatAt = now + config.heartbeatIntervalMillis();
  }

  // ---- AppendEntries (heartbeats only in this phase) ------------------------------------------

  private void handleAppendEntries(int from, AppendEntries request, long now, List<Send> out) {
    // Fig. 2, AppendEntries receiver rule 1: reply false if term < currentTerm.
    if (request.term() < currentTerm) {
      out.add(new Send(from, new AppendEntriesReply(currentTerm, false)));
      return;
    }
    if (role == Role.LEADER) {
      // Two leaders in one term would break Election Safety; the safety checker reports it.
      out.add(new Send(from, new AppendEntriesReply(currentTerm, false)));
      return;
    }
    // Section 5.2: a candidate that hears from the leader of its term becomes a follower.
    role = Role.FOLLOWER;
    leaderId = request.leaderId();
    resetElectionTimer(now); // Fig. 2, Followers rule 2: we heard from the current leader
    out.add(new Send(from, new AppendEntriesReply(currentTerm, true)));
  }

  private void handleAppendEntriesReply(int from, AppendEntriesReply reply) {
    // Nothing to do with a heartbeat answer yet: a higher term was already handled in
    // onMessage. Log replication (Phase 3) uses these replies.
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
      // it start an election on the very next tick.
      resetElectionTimer(now);
    }
  }

  private void resetElectionTimer(long now) {
    // Section 5.2: randomized timeouts make split votes rare and resolve them quickly.
    electionDeadline =
        now + random.between(config.electionTimeoutMinMillis(), config.electionTimeoutMaxMillis());
  }

  private void persistTermAndVote() {
    storage.saveTermAndVote(currentTerm, votedFor);
  }

  /** Section 5.4.1: compare last terms first, then log lengths. */
  private boolean isAtLeastAsUpToDate(long otherLastTerm, long otherLastIndex) {
    if (otherLastTerm != lastLogTerm()) {
      return otherLastTerm > lastLogTerm();
    }
    return otherLastIndex >= lastLogIndex();
  }

  private long lastLogIndex() {
    return 0; // the log arrives in Phase 3
  }

  private long lastLogTerm() {
    return 0;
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
}
