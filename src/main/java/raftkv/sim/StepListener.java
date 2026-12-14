package raftkv.sim;

/**
 * Called by the {@link Simulator} after every step (every event it processes). The safety checkers
 * in {@code raftkv.check} use this to check Raft's invariants after every step.
 */
@FunctionalInterface
public interface StepListener {
  void afterStep(Simulator simulator);
}
