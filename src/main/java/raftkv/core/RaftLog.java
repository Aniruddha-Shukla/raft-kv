package raftkv.core;

import java.util.ArrayList;
import java.util.List;

/**
 * The in-memory copy of a server's log (Figure 2, "log[]"). Indexes start at 1.
 *
 * <p>After a snapshot (section 7) the entries up to the snapshot's last included index are gone;
 * only their last index and term are kept, as the "base" of the log. Before any snapshot the base
 * is index 0 with term 0, an imaginary entry, so that "the entry before the first one" always
 * exists. Every method below works for both cases.
 *
 * <p>Owned by {@link RaftNode}, which writes every change through to storage. The safety checker
 * reads it, and uses {@link #takeLowestChangedIndex()} to check only what changed in each step.
 */
public final class RaftLog {
  /** Returned by {@link #takeLowestChangedIndex()} when nothing changed. */
  public static final long NOTHING_CHANGED = Long.MAX_VALUE;

  private long snapshotIndex; // the base: index of the last entry in the snapshot (0 if none)
  private long snapshotTerm; // and its term
  private final ArrayList<LogEntry> entries = new ArrayList<>(); // the entries after the base
  private long lowestChangedIndex;

  /** A log on top of a snapshot base (0, 0 if none), holding the entries that follow it. */
  RaftLog(long snapshotIndex, long snapshotTerm, List<LogEntry> entriesAfter) {
    this.snapshotIndex = snapshotIndex;
    this.snapshotTerm = snapshotTerm;
    for (LogEntry entry : entriesAfter) {
      append(entry);
    }
    lowestChangedIndex = entriesAfter.isEmpty() ? NOTHING_CHANGED : snapshotIndex + 1;
  }

  /** Index of the last entry (the base's index if there are no entries after it). */
  public long lastIndex() {
    return snapshotIndex + entries.size();
  }

  /** Term of the last entry. */
  public long lastTerm() {
    return termAt(lastIndex());
  }

  /** The last index covered by a snapshot (0 if none): entries up to it are no longer here. */
  public long snapshotIndex() {
    return snapshotIndex;
  }

  /** The term of the entry at {@link #snapshotIndex()} (0 if none). */
  public long snapshotTerm() {
    return snapshotTerm;
  }

  /** Term of the entry at {@code index}, for the base or any entry after it. */
  public long termAt(long index) {
    if (index == snapshotIndex) {
      return snapshotTerm;
    }
    return entryAt(index).term();
  }

  /** The entry at {@code index} ({@link #snapshotIndex()} + 1 to {@link #lastIndex()}). */
  public LogEntry entryAt(long index) {
    if (index <= snapshotIndex) {
      throw new IndexOutOfBoundsException(
          "entry " + index + " is compacted into the snapshot up to " + snapshotIndex);
    }
    if (index > lastIndex()) {
      throw new IndexOutOfBoundsException("no entry " + index + "; last is " + lastIndex());
    }
    return entries.get((int) (index - snapshotIndex - 1));
  }

  /** Up to {@code max} entries starting at {@code fromIndex} (which must be after the base). */
  public List<LogEntry> entriesFrom(long fromIndex, int max) {
    List<LogEntry> result = new ArrayList<>();
    for (long index = fromIndex; index <= lastIndex() && result.size() < max; index++) {
      result.add(entryAt(index));
    }
    return result;
  }

  /**
   * The first index of the run of entries with {@code term} that ends at {@code index}. Used to
   * tell a leader where a conflicting term starts (ADR 0005). Never goes below the base.
   */
  long firstIndexOfTermEndingAt(long index) {
    long term = termAt(index);
    long first = index;
    while (first > snapshotIndex + 1 && termAt(first - 1) == term) {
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
    if (index <= snapshotIndex) {
      throw new IllegalArgumentException("cannot truncate into the snapshot at " + snapshotIndex);
    }
    while (lastIndex() >= index) {
      entries.remove(entries.size() - 1);
    }
    noteChange(index);
  }

  /**
   * Makes (index, term) the new base: drops every entry up to {@code index} and keeps the ones
   * after it. If the log does not reach {@code index}, it ends up empty on the new base. This is
   * not a change to any entry (the dropped ones live on in the snapshot), so it is not reported to
   * the safety checker as one.
   */
  void compactUpTo(long index, long term) {
    if (index <= snapshotIndex) {
      throw new IllegalArgumentException(
          "snapshot " + index + " is not newer than the base " + snapshotIndex);
    }
    long keepFrom = index + 1;
    ArrayList<LogEntry> kept = new ArrayList<>();
    for (LogEntry entry : entries) {
      if (entry.index() >= keepFrom) {
        kept.add(entry);
      }
    }
    entries.clear();
    entries.addAll(kept);
    snapshotIndex = index;
    snapshotTerm = term;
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
