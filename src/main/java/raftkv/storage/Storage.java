package raftkv.storage;

import java.util.List;
import raftkv.core.LogEntry;
import raftkv.core.Snapshot;

/**
 * The durable state of one Raft server (Figure 2, "Persistent state on all servers": currentTerm,
 * votedFor and the log), plus the latest snapshot (section 7), which replaces the log entries it
 * covers.
 *
 * <p>Writes are not durable until {@link #sync()} returns, like writes to a file before {@code
 * fsync}. {@code raftkv.core.RaftNode} calls {@code sync()} at the end of handling every input,
 * before it hands back any message, so nothing is ever promised to another server that a crash
 * could take back (ADR 0006).
 *
 * <p>Implemented by {@link SimStorage} (in memory, survives simulated crashes) and {@link
 * FileStorage} (an append-only file for real nodes).
 */
public interface Storage {

  /** The latest term this server has seen (0 on first boot). */
  long currentTerm();

  /** The candidate this server voted for in {@link #currentTerm()}, or null if none. */
  Integer votedFor();

  /** The log entries after the snapshot (all of them if there is none), in index order. */
  List<LogEntry> loadLog();

  /** The latest snapshot saved, or null if there is none. */
  Snapshot loadSnapshot();

  /** Records currentTerm and votedFor together. */
  void saveTermAndVote(long currentTerm, Integer votedFor);

  /** Appends entries; the first one's index is one more than the current last index. */
  void appendLog(List<LogEntry> entries);

  /** Deletes the entry at {@code fromIndex} and every entry after it. */
  void truncateLog(long fromIndex);

  /**
   * Saves a snapshot, replacing the previous one, and deletes the log entries it covers (up to and
   * including its last included index). Later entries stay.
   */
  void saveSnapshot(Snapshot snapshot);

  /** Makes every earlier write durable. Returns only when they would survive a crash. */
  void sync();
}
