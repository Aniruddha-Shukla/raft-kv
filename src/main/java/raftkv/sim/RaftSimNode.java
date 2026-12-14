package raftkv.sim;

import java.util.ArrayList;
import java.util.List;
import raftkv.core.RaftMessage;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.core.Send;

/**
 * Plugs a {@link RaftNode} into the {@link Simulator}: passes messages and ticks in, and turns the
 * node's {@link Send}s into {@link Outgoing} messages for the simulated network.
 *
 * <p>Created by {@link RaftCluster}. The safety checkers reach the Raft state through {@link
 * #raft()}.
 */
public final class RaftSimNode implements Node {

  /** What the trace and the visualizer show about a server. */
  public record State(Role role, long term, Integer votedFor, Integer leader) {}

  private final RaftNode raft;

  public RaftSimNode(RaftNode raft) {
    this.raft = raft;
  }

  public RaftNode raft() {
    return raft;
  }

  @Override
  public List<Outgoing> onMessage(int from, Object message, long now) {
    if (message instanceof RaftMessage raftMessage) {
      return toOutgoing(raft.onMessage(from, raftMessage, now));
    }
    throw new IllegalArgumentException("not a Raft message: " + message);
  }

  @Override
  public List<Outgoing> onTick(long now) {
    return toOutgoing(raft.onTick(now));
  }

  @Override
  public Object traceState() {
    return new State(raft.role(), raft.currentTerm(), raft.votedFor(), raft.leaderId());
  }

  private static List<Outgoing> toOutgoing(List<Send> sends) {
    List<Outgoing> out = new ArrayList<>(sends.size());
    for (Send send : sends) {
      out.add(new Outgoing(send.to(), send.message()));
    }
    return out;
  }
}
