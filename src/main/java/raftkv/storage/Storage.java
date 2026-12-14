package raftkv.storage;

import java.util.List;
import raftkv.core.LogEntry;

/**
 * The durable state of one Raft server (Figure 2, "Persistent state on all servers": currentTerm,
 * votedFor and the log).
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

  /** Every log entry, in index order (index 1 first). */
  List<LogEntry> loadLog();

  /** Records currentTerm and votedFor together. */
  void saveTermAndVote(long currentTerm, Integer votedFor);

  /** Appends entries; the first one's index is one more than the current last index. */
  void appendLog(List<LogEntry> entries);

  /** Deletes the entry at {@code fromIndex} and every entry after it. */
  void truncateLog(long fromIndex);

  /** Makes every earlier write durable. Returns only when they would survive a crash. */
  void sync();
}
