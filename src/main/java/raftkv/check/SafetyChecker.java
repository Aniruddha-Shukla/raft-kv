package raftkv.check;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.sim.RaftSimNode;
import raftkv.sim.Simulator;
import raftkv.sim.StepListener;

/**
 * Checks Raft's safety properties (Figure 3 of the paper) after every simulator step and throws
 * {@link InvariantViolation} the moment one breaks.
 *
 * <p>Registered on a {@link Simulator} with {@code addStepListener} by the Raft tests and the chaos
 * runner. It only reads the nodes' state; it never changes the run.
 */
public final class SafetyChecker implements StepListener {

  /** For every term in which some server was ever leader: which server it was. */
  private final TreeMap<Long, Integer> leaderOfTerm = new TreeMap<>();

  @Override
  public void afterStep(Simulator sim) {
    electionSafety(sim);
  }

  /**
   * Election Safety: at most one leader can be elected in a given term (Figure 3). Remembers every
   * leader ever seen, so two leaders of the same term are caught even if the first one crashed
   * before the second was elected.
   */
  public void electionSafety(Simulator sim) {
    List<RaftNode> running = new ArrayList<>();
    for (int id : sim.nodeIds()) {
      if (sim.node(id) instanceof RaftSimNode node) {
        running.add(node.raft());
      }
    }
    electionSafety(running, sim.now());
  }

  /** Election Safety for an explicit set of running servers (used directly by unit tests). */
  public void electionSafety(List<RaftNode> running, long now) {
    for (RaftNode raft : running) {
      if (raft.role() != Role.LEADER) {
        continue;
      }
      Integer earlier = leaderOfTerm.putIfAbsent(raft.currentTerm(), raft.id());
      if (earlier != null && earlier != raft.id()) {
        throw new InvariantViolation(
            "Election Safety",
            "servers "
                + earlier
                + " and "
                + raft.id()
                + " were both leader in term "
                + raft.currentTerm()
                + " (t="
                + now
                + ")");
      }
    }
  }

  /** How many distinct terms had a leader; tests use it to show the checks were not vacuous. */
  public int termsWithALeader() {
    return leaderOfTerm.size();
  }
}
