package raftkv.sim;

/**
 * Builds a fresh {@link Node} for an id: at the start of a run and again on every restart after a
 * crash. A restarted node gets a brand-new object, so it keeps only what the factory gives it (for
 * Raft: its durable storage), exactly like a real process that crashed.
 */
@FunctionalInterface
public interface NodeFactory {
  Node create(int nodeId);
}
