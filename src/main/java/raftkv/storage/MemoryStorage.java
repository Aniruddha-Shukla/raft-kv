package raftkv.storage;

import java.util.ArrayList;
import java.util.List;
import raftkv.core.LogEntry;

/**
 * Storage kept in memory. The simulator keeps the object alive across a node's crash and restart,
 * so it behaves like a disk that never loses a write.
 */
public final class MemoryStorage implements Storage {
  private long currentTerm = 0;
  private Integer votedFor = null;
  private final ArrayList<LogEntry> log = new ArrayList<>();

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

  @Override
  public List<LogEntry> loadLog() {
    return new ArrayList<>(log);
  }

  @Override
  public void appendLog(List<LogEntry> entries) {
    for (LogEntry entry : entries) {
      if (entry.index() != log.size() + 1) {
        throw new IllegalArgumentException("entry " + entry.index() + " is not next in the log");
      }
      log.add(entry);
    }
  }

  @Override
  public void truncateLog(long fromIndex) {
    while (log.size() >= fromIndex) {
      log.remove(log.size() - 1);
    }
  }
}
