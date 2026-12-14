package raftkv.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import raftkv.check.ChaosRun;
import raftkv.check.SafetyChecker;
import raftkv.kv.KvStateMachine;
import raftkv.sim.FaultInjector;
import raftkv.sim.KvCluster;
import raftkv.sim.NetworkConfig;
import raftkv.sim.SimKvClient;
import raftkv.sim.Trace;
import raftkv.storage.FileStorage;

/**
 * Phase 7 acceptance checks 2 and 3 (check 1 is the chaos run with snapshots): a follower cut off
 * for a long time catches up through InstallSnapshot, and logs stay under a stated bound.
 */
class SnapshotClusterTest {

  @Test
  void aFollowerCutOffForALongTimeCatchesUpThroughInstallSnapshot() {
    long installed = 0;
    for (long seed = 1; seed <= 20; seed++) {
      KvCluster cluster =
          new KvCluster(
              seed,
              3,
              3,
              NetworkConfig.reliable(),
              Trace.off(),
              SimKvClient.Settings.defaults(),
              KvCluster.Bugs.none(),
              10);
      new SafetyChecker().attachTo(cluster);
      ChaosRun.SnapshotWatcher watcher = new ChaosRun.SnapshotWatcher();
      cluster.sim().addStepListener(watcher);
      cluster.sim().runFor(2_000);
      int leader = cluster.stableLeaderIdOr(-1);
      assertThat(leader).as("seed %d", seed).isNotNegative();
      int lagging = leader == 0 ? 1 : 0;

      // Cut it off for 5 s while the clients keep writing: its log falls far behind, and the
      // others compact the entries it is missing into snapshots.
      List<Integer> others = new ArrayList<>(cluster.clientIds());
      for (int id : cluster.serverIds()) {
        if (id != lagging) {
          others.add(id);
        }
      }
      cluster.sim().network().partition(List.of(others, List.of(lagging)));
      cluster.sim().runFor(5_000);
      // The cut-off server keeps starting elections, so its term is the highest; the leader is
      // found among the connected servers.
      RaftNode current = leaderAmong(cluster, lagging);
      assertThat(current).as("seed %d: the majority has a leader", seed).isNotNull();
      assertThat(current.log().snapshotIndex())
          .as("seed %d: the leader compacted past the lagging follower", seed)
          .isGreaterThan(cluster.raft(lagging).log().lastIndex());

      cluster.sim().network().heal();
      cluster.sim().runFor(2_000);
      RaftNode caughtUp = cluster.raft(lagging);
      assertThat(caughtUp.snapshotsInstalled()).as("seed %d", seed).isPositive();
      installed += caughtUp.snapshotsInstalled();

      // Stop the clients' effect by comparing at the same applied index: run until equal.
      cluster.sim().runUntil(() -> sameState(cluster, lagging), 5_000);
      assertThat(sameState(cluster, lagging))
          .as("seed %d: same state as the leader", seed)
          .isTrue();
    }
    System.out.println("lagging followers installed " + installed + " snapshots over 20 seeds");
  }

  private static RaftNode leaderAmong(KvCluster cluster, int excluded) {
    RaftNode leader = null;
    for (int id : cluster.serverIds()) {
      RaftNode raft = cluster.raft(id);
      if (id != excluded
          && raft.role() == Role.LEADER
          && (leader == null || raft.currentTerm() > leader.currentTerm())) {
        leader = raft;
      }
    }
    return leader;
  }

  /** True when the lagging server has applied as far as the leader and holds the same data. */
  private static boolean sameState(KvCluster cluster, int lagging) {
    RaftNode leader = cluster.stableLeader();
    if (leader == null) {
      return false;
    }
    RaftNode follower = cluster.raft(lagging);
    KvStateMachine a = cluster.server(leader.id()).stateMachine();
    KvStateMachine b = cluster.server(lagging).stateMachine();
    return follower.lastApplied() == leader.lastApplied() && a.data().equals(b.data());
  }

  /**
   * The bound (ADR 0010): a server takes a snapshot as soon as K applied entries are outside one,
   * so its log holds at most K - 1 applied entries plus the entries not yet applied. Those are
   * entries a leader accepted but has not committed yet; with one outstanding request per client
   * they stay few unless a leader is cut off from the majority for a long time. Over a long run
   * with crashes and partitions we require at most 2K entries at every step, in memory and in
   * storage, and compare with the same run without snapshots.
   */
  @Test
  void logsStayUnderTwiceKInALongRunWithFaults() {
    long k = 100;
    long longestWithSnapshots = longestLog(k);
    long longestWithout = longestLog(0);
    System.out.printf(
        "longest log over 120 simulated s: %d entries with a snapshot every %d, %d without%n",
        longestWithSnapshots, k, longestWithout);
    assertThat(longestWithSnapshots).isLessThanOrEqualTo(2 * k);
    assertThat(longestWithout).isGreaterThan(20 * k);
  }

  /** The most log entries (after the snapshot) any server held, in memory or storage. */
  private static long longestLog(long snapshotEvery) {
    KvCluster cluster =
        new KvCluster(
            7,
            3,
            4,
            new NetworkConfig(1, 20, 0.02, 0.02, 0.02),
            Trace.off(),
            new SimKvClient.Settings(1_000_000, 300, 10, List.of("k0", "k1", "k2"), false),
            KvCluster.Bugs.none(),
            snapshotEvery);
    new SafetyChecker().attachTo(cluster);
    ChaosRun.SnapshotWatcher watcher = new ChaosRun.SnapshotWatcher();
    cluster.sim().addStepListener(watcher);
    long[] longestStored = {0};
    cluster
        .sim()
        .addStepListener(sim -> {
          for (int id : cluster.serverIds()) {
            longestStored[0] = Math.max(longestStored[0], cluster.storage(id).storedEntries());
          }
        });
    FaultInjector.Settings faults =
        new FaultInjector.Settings(200, 2_000, 0.3, 0.3, 10, 1_000, 100, 1_000, 3);
    new FaultInjector(cluster.sim(), cluster.serverIds(), faults).start(115_000);
    cluster.sim().runFor(120_000);
    return Math.max(watcher.longestLog(), longestStored[0]);
  }

  /** Restart from snapshot plus remaining log, with FileStorage: a one-server cluster. */
  @Test
  void aServerOnFileStorageRestartsFromItsSnapshotAndRemainingLog(@TempDir Path dir) {
    RandomSource min = (lo, hi) -> lo;
    RaftConfig config = RaftConfig.withDefaults(0, List.of(0)).withSnapshotEvery(100);
    long fileSizeMax = 0;
    try (FileStorage storage = FileStorage.open(dir)) {
      KvStateMachine machine = new KvStateMachine();
      RaftNode node = new RaftNode(config, storage, min, machine, 0);
      node.onTick(150); // a single server elects itself
      assertThat(node.role()).isEqualTo(Role.LEADER);
      for (int i = 1; i <= 434; i++) {
        String command =
            raftkv.kv.KvCodec.encode(
                new raftkv.kv.KvCommand("c", i, raftkv.kv.Op.APPEND, "k" + (i % 7), i + ","));
        assertThat(node.propose(command, 200 + i).accepted()).isTrue();
        fileSizeMax = Math.max(fileSizeMax, storage.fileSize());
      }
      assertThat(node.lastApplied()).isEqualTo(434);
      assertThat(node.log().snapshotIndex()).isEqualTo(400);
    }
    try (FileStorage reopened = FileStorage.open(dir)) {
      KvStateMachine machine = new KvStateMachine();
      RaftNode node = new RaftNode(config, reopened, min, machine, 0);
      assertThat(node.lastApplied()).isEqualTo(400); // restored from the snapshot
      assertThat(node.log().lastIndex()).isEqualTo(434); // plus the remaining 34 entries
      node.onTick(150);
      node.propose(
          raftkv.kv.KvCodec.encode(new raftkv.kv.KvCommand("c", 435, raftkv.kv.Op.GET, "k0", null)),
          400); // a new entry of the new term commits the remaining ones (section 5.4.2)
      assertThat(node.lastApplied()).isEqualTo(435);
      StringBuilder expected = new StringBuilder();
      for (int i = 7; i <= 434; i += 7) {
        expected.append(i).append(',');
      }
      assertThat(machine.get("k0")).isEqualTo(expected.toString());
    }
    System.out.println("FileStorage file never exceeded " + fileSizeMax + " bytes in 434 writes");
  }
}
