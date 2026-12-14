package raftkv.sim;

import java.util.ArrayList;
import java.util.List;
import raftkv.core.Applied;
import raftkv.core.Output;
import raftkv.core.ProposeResult;
import raftkv.core.RaftMessage;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.core.Send;

/**
 * Plugs a {@link RaftNode} into the {@link Simulator}: passes messages and ticks in, turns the
 * node's {@link Send}s into {@link Outgoing} messages for the simulated network, and reports
 * applied entries to an {@link ApplyListener}.
 *
 * <p>Created by {@link RaftCluster}. The safety checkers reach the Raft state through {@link
 * #raft()}.
 */
public final class RaftSimNode implements Node, RaftHost {

  /** What the trace and the visualizer show about a server. */
  public record State(
      Role role,
      long term,
      Integer votedFor,
      Integer leader,
      long lastIndex,
      long commitIndex,
      long lastApplied,
      long snapshotIndex) {}

  private final RaftNode raft;
  private final ApplyListener applyListener;

  public RaftSimNode(RaftNode raft, ApplyListener applyListener) {
    this.raft = raft;
    this.applyListener = applyListener;
  }

  @Override
  public RaftNode raft() {
    return raft;
  }

  @Override
  public List<Outgoing> onMessage(int from, Object message, long now) {
    if (message instanceof RaftMessage raftMessage) {
      return handle(raft.onMessage(from, raftMessage, now));
    }
    throw new IllegalArgumentException("not a Raft message: " + message);
  }

  @Override
  public List<Outgoing> onTick(long now) {
    return handle(raft.onTick(now));
  }

  /**
   * Offers a command to this server, as a client would. The messages it produces are returned for
   * the caller to send through the simulator.
   */
  public ProposeResult propose(String command, long now) {
    return raft.propose(command, now);
  }

  /** Reports applied entries and converts the messages of an {@link Output}. */
  public List<Outgoing> handle(Output output) {
    for (Applied applied : output.applied()) {
      applyListener.onApply(raft.id(), applied);
    }
    List<Outgoing> out = new ArrayList<>(output.messages().size());
    for (Send send : output.messages()) {
      out.add(new Outgoing(send.to(), send.message()));
    }
    return out;
  }

  @Override
  public Object traceState() {
    return stateOf(raft);
  }

  /** The trace summary of a Raft server (also used by {@link KvSimNode}). */
  static State stateOf(RaftNode raft) {
    return new State(
        raft.role(),
        raft.currentTerm(),
        raft.votedFor(),
        raft.leaderId(),
        raft.log().lastIndex(),
        raft.commitIndex(),
        raft.lastApplied(),
        raft.log().snapshotIndex());
  }
}
