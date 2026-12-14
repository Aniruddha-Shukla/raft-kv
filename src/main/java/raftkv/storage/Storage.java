package raftkv.storage;

import java.util.List;
import raftkv.core.LogEntry;

/**
 * The durable state of one Raft server (Figure 2, "Persistent state on all servers": currentTerm,
 * votedFor and the log). It must survive a crash, and it must be saved before the server answers
 * any message.
 *
 * <p>Used by {@code raftkv.core.RaftNode}. The simulator keeps one storage object per node id
 * across crashes, so a restarted node finds what it saved.
 */
public interface Storage {

  /** The latest term this server has seen (0 on first boot). */
  long currentTerm();

  /** The candidate this server voted for in {@link #currentTerm()}, or null if none. */
  Integer votedFor();

  /** Saves currentTerm and votedFor together, durably. */
  void saveTermAndVote(long currentTerm, Integer votedFor);

  /** Every log entry, in index order (index 1 first). */
  List<LogEntry> loadLog();

  /** Appends entries; the first one's index is one more than the current last index. */
  void appendLog(List<LogEntry> entries);

  /** Deletes the entry at {@code fromIndex} and every entry after it. */
  void truncateLog(long fromIndex);
}
