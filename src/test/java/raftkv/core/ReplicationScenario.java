package raftkv.core;

import java.util.EnumSet;
import java.util.List;
import raftkv.check.InvariantViolation;
import raftkv.check.SafetyChecker;
import raftkv.sim.FaultInjector;
import raftkv.sim.NetworkConfig;
import raftkv.sim.RaftCluster;
import raftkv.sim.SimRandom;
import raftkv.sim.Trace;

/**
 * One randomized replication run, shared by the chaos and mutation tests: a cluster with a lossy
 * network, crashes and partitions for {@link #FAULTS_END_MILLIS}, and a stream of client commands
 * offered to whoever is leader. The safety checker runs after every step.
 *
 * <p>Swarm testing: each seed also draws its own "profile" (how often commands arrive, how often
 * servers crash or the network splits, how long they stay down) from the run's RNG. A single fixed
 * mix explores a narrow band of behaviors; for example, frequent commands make every new leader
 * commit an entry of its own term almost at once, which hides commit-rule bugs.
 */
final class ReplicationScenario {
  static final NetworkConfig LOSSY = new NetworkConfig(1, 20, 0.05, 0.02, 0.02);
  static final long FAULTS_END_MILLIS = 8_000;
  static final long PROPOSALS_END_MILLIS = 10_000;

  final RaftCluster cluster;
  final SafetyChecker checker;
  final FaultInjector faults;
  private final long maxProposalGapMillis;

  /** Which kind of faults a run gets. */
  enum Profile {
    /** Each seed draws its own mix of command rate, crashes and partitions. */
    SWARM,
    /** Phase 4: servers crash and restart very often, after short downtimes. */
    CRASH_HEAVY
  }

  ReplicationScenario(long seed, EnumSet<Mutation> mutations, Trace trace) {
    this(seed, mutations, trace, Profile.SWARM);
  }

  ReplicationScenario(long seed, EnumSet<Mutation> mutations, Trace trace, Profile profile) {
    int size = seed % 2 == 0 ? 5 : 3;
    cluster = new RaftCluster(seed, size, LOSSY, trace, mutations);
    checker = new SafetyChecker().attachTo(cluster);
    SimRandom random = cluster.sim().random();
    maxProposalGapMillis = random.pick(List.of(30L, 100L, 400L, 1_500L));
    FaultInjector.Settings settings =
        profile == Profile.CRASH_HEAVY ? crashHeavy(size) : swarmFaults(random, size);
    faults = new FaultInjector(cluster.sim(), cluster.serverIds(), settings);
    faults.start(FAULTS_END_MILLIS);
    scheduleNextProposal();
  }

  /** A crash decision every 20 to 200 ms with 60% probability; down for 10 to 300 ms. */
  private static FaultInjector.Settings crashHeavy(int size) {
    return new FaultInjector.Settings(20, 200, 0.6, 0.1, 10, 300, 50, 500, size);
  }

  private static FaultInjector.Settings swarmFaults(SimRandom random, int size) {
    return new FaultInjector.Settings(
        50,
        random.pick(List.of(200L, 500L, 1_000L)),
        random.pick(List.of(0.1, 0.3, 0.5)),
        random.pick(List.of(0.1, 0.3, 0.5)),
        10,
        random.pick(List.of(300L, 1_000L, 3_000L)),
        50,
        random.pick(List.of(500L, 2_000L)),
        size);
  }

  private void scheduleNextProposal() {
    long gap = cluster.sim().random().between(10, maxProposalGapMillis + 1);
    if (cluster.sim().now() + gap > PROPOSALS_END_MILLIS) {
      return;
    }
    cluster
        .sim()
        .schedule(
            gap,
            "propose",
            () -> {
              cluster.proposeToLeaders();
              scheduleNextProposal();
            });
  }

  /** Runs until proposals stop; returns the violation if a check failed, else null. */
  InvariantViolation runToEnd() {
    try {
      cluster.sim().runFor(PROPOSALS_END_MILLIS);
      return null;
    } catch (InvariantViolation violation) {
      return violation;
    }
  }
}
