package raftkv.sim;

import java.util.List;

/**
 * Something the {@link Simulator} can run: a Raft server, a client, or the toy {@link EchoNode}.
 *
 * <p>A node never sends messages, sleeps or reads a clock. The simulator calls it with a message or
 * a tick and the current simulated time, and the node returns the messages it wants sent. This is
 * what lets a whole cluster run in one thread, repeatably.
 */
public interface Node {

  /** Handles a message from node {@code from} at simulated time {@code now}. */
  List<Outgoing> onMessage(int from, Object message, long now);

  /** Called at a fixed interval of simulated time so the node can act on timeouts. */
  List<Outgoing> onTick(long now);

  /**
   * A small summary of the node's state for the trace (for example role and term), or null. The
   * simulator writes a "state" trace event whenever this value changes.
   */
  default Object traceState() {
    return null;
  }
}
