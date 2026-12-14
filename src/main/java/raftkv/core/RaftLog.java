package raftkv.core;

import java.util.ArrayList;
import java.util.List;

/**
 * The in-memory copy of a server's log (Figure 2, "log[]"). Indexes start at 1; index 0 is an
 * imaginary entry with term 0, so that "the entry before the first one" always exists.
 *
 * <p>Owned by {@link RaftNode}, which writes every change through to storage. The safety checker
 * reads it, and uses {@link #takeLowestChangedIndex()} to check only what changed in each step.
 */
public final class RaftLog {
  /** Returned by {@link #takeLowestChangedIndex()} when nothing changed. */
  public static final long NOTHING_CHANGED = Long.MAX_VALUE;

  private final ArrayList<LogEntry> entries = new ArrayList<>(); // entries.get(i).index() == i + 1
  private long lowestChangedIndex;

  /** A log holding the given entries (as loaded from storage after a restart). */
  RaftLog(List<LogEntry> initialEntries) {
    for (LogEntry entry : initialEntries) {
      append(entry);
    }
    lowestChangedIndex = initialEntries.isEmpty() ? NOTHING_CHANGED : 1;
  }

  /** Index of the last entry, or 0 if the log is empty. */
  public long lastIndex() {
    return entries.size();
  }

  /** Term of the last entry, or 0 if the log is empty. */
  public long lastTerm() {
    return termAt(lastIndex());
  }

  /** Term of the entry at {@code index}; 0 for index 0. */
  public long termAt(long index) {
    if (index == 0) {
      return 0;
    }
    return entryAt(index).term();
  }

  /** The entry at {@code index} (1 to {@link #lastIndex()}). */
  public LogEntry entryAt(long index) {
    if (index < 1 || index > lastIndex()) {
      throw new IndexOutOfBoundsException("no entry " + index + "; last is " + lastIndex());
    }
    return entries.get((int) (index - 1));
  }

  /** Up to {@code max} entries starting at {@code fromIndex}. */
  public List<LogEntry> entriesFrom(long fromIndex, int max) {
    List<LogEntry> result = new ArrayList<>();
    for (long index = fromIndex; index <= lastIndex() && result.size() < max; index++) {
      result.add(entryAt(index));
    }
    return result;
  }

  /**
   * The first index of the run of entries with {@code term} that ends at {@code index}. Used to
   * tell a leader where a conflicting term starts (ADR 0005).
   */
  long firstIndexOfTermEndingAt(long index) {
    long term = termAt(index);
    long first = index;
    while (first > 1 && termAt(first - 1) == term) {
      first--;
    }
    return first;
  }

  void append(LogEntry entry) {
    if (entry.index() != lastIndex() + 1) {
      throw new IllegalArgumentException(
          "entry " + entry.index() + " does not follow last index " + lastIndex());
    }
    entries.add(entry);
    noteChange(entry.index());
  }

  /** Deletes the entry at {@code index} and every entry after it. */
  void truncateFrom(long index) {
    while (lastIndex() >= index) {
      entries.remove(entries.size() - 1);
    }
    noteChange(index);
  }

  /**
   * For the safety checker: the lowest index added, replaced or removed since the last call (or
   * {@link #NOTHING_CHANGED}), and starts counting again.
   */
  public long takeLowestChangedIndex() {
    long result = lowestChangedIndex;
    lowestChangedIndex = NOTHING_CHANGED;
    return result;
  }

  private void noteChange(long index) {
    lowestChangedIndex = Math.min(lowestChangedIndex, index);
  }
}
