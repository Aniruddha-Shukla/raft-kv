package raftkv.net;

import java.util.List;
import raftkv.core.LogEntry;
import raftkv.core.Snapshot;
import raftkv.storage.FileStorage;
import raftkv.storage.Storage;

/**
 * {@link FileStorage} with the sync moved from the end of each input to the end of each batch of
 * inputs (group commit, ADR 0011).
 *
 * <p>{@code RaftNode} calls {@link #sync()} after every input; here that call does nothing, and
 * {@link NodeRuntime}'s event loop calls {@link #commit()} once after handling every input that was
 * waiting, <b>before</b> it sends any of the messages and replies those inputs produced. So the
 * rule "persist before replying" (Figure 2) still holds: nothing leaves this server until the state
 * it depends on is on disk. A crash before {@code commit()} loses the batch's inputs, but nothing
 * was promised about them, so that is the same as those messages being lost.
 *
 * <p>Used only by {@link NodeRuntime}; the simulator syncs after every input as before.
 */
final class GroupCommitStorage implements Storage {
  private final FileStorage file;

  GroupCommitStorage(FileStorage file) {
    this.file = file;
  }

  /** Makes everything written so far durable (one fsync for the whole batch). */
  void commit() {
    file.sync();
  }

  /** Deliberately empty: see the class comment. */
  @Override
  public void sync() {}

  @Override
  public long currentTerm() {
    return file.currentTerm();
  }

  @Override
  public Integer votedFor() {
    return file.votedFor();
  }

  @Override
  public List<LogEntry> loadLog() {
    return file.loadLog();
  }

  @Override
  public Snapshot loadSnapshot() {
    return file.loadSnapshot();
  }

  @Override
  public void saveTermAndVote(long currentTerm, Integer votedFor) {
    file.saveTermAndVote(currentTerm, votedFor);
  }

  @Override
  public void appendLog(List<LogEntry> entries) {
    file.appendLog(entries);
  }

  @Override
  public void truncateLog(long fromIndex) {
    file.truncateLog(fromIndex);
  }

  @Override
  public void saveSnapshot(Snapshot snapshot) {
    file.saveSnapshot(snapshot); // durable when it returns (FileStorage rewrites the file)
  }

  void close() {
    file.close();
  }
}
