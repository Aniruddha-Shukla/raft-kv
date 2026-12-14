package raftkv.core;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.TreeMap;
import raftkv.check.SafetyChecker;
import raftkv.sim.CounterStateMachine;
import raftkv.storage.MemoryStorage;

/**
 * A cluster driven entirely by hand, for scenario tests like Figure 8: the test decides which
 * server times out, which messages are delivered and who crashes. No simulator and no randomness:
 * every timeout is the minimum, and nothing happens unless the test asks for it.
 *
 * <p>The safety checker runs after every delivery, exactly as it does in the simulator.
 */
final class ManualCluster {
  private static final RandomSource MIN = (min, max) -> min;

  private final List<Integer> ids;
  private final EnumSet<Mutation> mutations;
  private final TreeMap<Integer, MemoryStorage> storages = new TreeMap<>();
  private final TreeMap<Integer, RaftNode> running = new TreeMap<>();
  private final SafetyChecker checker = new SafetyChecker();
  private long now = 0;

  ManualCluster(List<Integer> ids, EnumSet<Mutation> mutations) {
    this.ids = List.copyOf(ids);
    this.mutations = mutations;
    for (int id : ids) {
      storages.put(id, new MemoryStorage());
      restart(id);
    }
  }

  RaftNode node(int id) {
    return running.get(id);
  }

  void crash(int id) {
    running.remove(id);
    check();
  }

  void restart(int id) {
    RaftConfig config = RaftConfig.withDefaults(id, ids).withMutations(mutations);
    running.put(id, new RaftNode(config, storages.get(id), MIN, new CounterStateMachine(), now));
    check();
  }

  /**
   * Makes {@code candidate} time out and start an election, delivers its RequestVote only to {@code
   * voters}, and delivers their answers back. Returns true if it became leader.
   */
  boolean electWithVotesFrom(int candidate, int... voters) {
    now += 1_000; // well past any election timeout, but only the candidate is ticked
    List<Send> requests = handle(candidate, node(candidate).onTick(now));
    for (Send request : requests) {
      if (contains(voters, request.to())) {
        for (Send reply : deliver(candidate, request)) {
          deliver(request.to(), reply);
        }
      }
    }
    return node(candidate).role() == Role.LEADER;
  }

  /** Has the leader accept a client command (not replicated anywhere yet). */
  long propose(int leader, String command) {
    ProposeResult result = node(leader).propose(command, now);
    check();
    if (!result.accepted()) {
      throw new IllegalStateException(leader + " is not leader");
    }
    return result.index();
  }

  /**
   * Sends the leader's next heartbeat to {@code follower} and then delivers every message the two
   * send each other (rejections, retries from an earlier nextIndex, ...) until they go quiet.
   * Afterwards the follower's log ends with the leader's last entry.
   */
  void replicate(int leader, int follower) {
    now += RaftConfig.DEFAULT_HEARTBEAT_INTERVAL_MILLIS;
    List<Send> toFollower = only(follower, handle(leader, node(leader).onTick(now)));
    for (int round = 0; round < 50 && !toFollower.isEmpty(); round++) {
      List<Send> toLeader = new ArrayList<>();
      for (Send request : toFollower) {
        toLeader.addAll(only(leader, deliver(leader, request)));
      }
      toFollower = new ArrayList<>();
      for (Send reply : toLeader) {
        toFollower.addAll(only(follower, deliver(follower, reply)));
      }
    }
    RaftLog leaderLog = node(leader).log();
    RaftLog followerLog = node(follower).log();
    if (followerLog.lastIndex() != leaderLog.lastIndex()
        || followerLog.lastTerm() != leaderLog.lastTerm()) {
      throw new IllegalStateException("replication to " + follower + " did not converge");
    }
  }

  private static List<Send> only(int to, List<Send> sends) {
    List<Send> result = new ArrayList<>();
    for (Send send : sends) {
      if (send.to() == to) {
        result.add(send);
      }
    }
    return result;
  }

  /** Delivers one message to its destination and returns what the destination sends back. */
  private List<Send> deliver(int from, Send send) {
    RaftNode to = node(send.to());
    if (to == null) {
      return List.of();
    }
    return handle(send.to(), to.onMessage(from, send.message(), now));
  }

  private List<Send> handle(int nodeId, Output output) {
    for (Applied applied : output.applied()) {
      checker.onApply(nodeId, applied);
    }
    check();
    return new ArrayList<>(output.messages());
  }

  private void check() {
    checker.check(new ArrayList<>(running.values()), now);
  }

  private static boolean contains(int[] values, int value) {
    for (int v : values) {
      if (v == value) {
        return true;
      }
    }
    return false;
  }
}
