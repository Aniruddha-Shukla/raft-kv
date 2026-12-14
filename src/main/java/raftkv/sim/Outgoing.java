package raftkv.sim;

/**
 * A message a {@link Node} wants sent to node {@code to}. Nodes return these instead of sending
 * anything themselves; the {@link Simulator} hands them to the {@link SimNetwork}.
 */
public record Outgoing(int to, Object message) {}
