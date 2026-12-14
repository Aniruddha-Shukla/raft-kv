package raftkv.storage;

/**
 * Storage kept in memory. The simulator keeps the object alive across a node's crash and restart,
 * so it behaves like a disk that never loses a write.
 */
public final class MemoryStorage implements Storage {
  private long currentTerm = 0;
  private Integer votedFor = null;

  @Override
  public long currentTerm() {
    return currentTerm;
  }

  @Override
  public Integer votedFor() {
    return votedFor;
  }

  @Override
  public void saveTermAndVote(long currentTerm, Integer votedFor) {
    this.currentTerm = currentTerm;
    this.votedFor = votedFor;
  }
}
