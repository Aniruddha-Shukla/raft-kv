package raftkv.check;

/**
 * Thrown when a safety invariant or the linearizability check fails. The message names the
 * invariant and gives the evidence; the chaos runner adds the seed and a replay command.
 */
public final class InvariantViolation extends RuntimeException {
  private final String invariant;

  public InvariantViolation(String invariant, String details) {
    super(invariant + " violated: " + details);
    this.invariant = invariant;
  }

  /** Which invariant failed, for example "Election Safety". */
  public String invariant() {
    return invariant;
  }
}
