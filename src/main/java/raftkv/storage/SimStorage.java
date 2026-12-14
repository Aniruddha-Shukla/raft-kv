package raftkv.storage;

import java.util.ArrayList;
import java.util.List;
import raftkv.core.LogEntry;
import raftkv.core.Snapshot;

/**
 * Storage for simulated servers. It lives outside the server object, so it survives the server's
 * simulated crashes, and it behaves like a disk with a write cache: writes are pending until {@link
 * #sync()}, and a crash throws pending writes away.
 *
 * <p>Created by {@code raftkv.sim.RaftCluster}, one per server id. Because a correct {@code
 * RaftNode} syncs before returning anything, a crash should never find pending writes; a node that
 * forgot to sync would lose them, and the safety checks would notice.
 *
 * <p>For tests that crash a server in the middle of persisting, {@link #crashDuringNextSync()}
 * makes the next sync fail as if power were lost before the data reached the disk.
 */
public final class SimStorage implements Storage {

  /** Thrown by {@link #sync()} after {@link #crashDuringNextSync()}: the "power went out". */
  public static final class CrashDuringSync extends RuntimeException {
    CrashDuringSync() {
      super("simulated crash while persisting");
    }
  }

  private sealed interface Write permits TermAndVote, Append, Truncate, SaveSnapshot {}

  private record TermAndVote(long term, Integer votedFor) implements Write {}

  private record Append(List<LogEntry> entries) implements Write {}

  private record Truncate(long fromIndex) implements Write {}

  private record SaveSnapshot(Snapshot snapshot) implements Write {}

  // What is on "disk".
  private long currentTerm = 0;
  private Integer votedFor = null;
  private Snapshot snapshot = null;
  private final ArrayList<LogEntry> log = new ArrayList<>(); // the entries after the snapshot

  // Written but not yet synced.
  private final List<Write> pending = new ArrayList<>();
  private boolean crashDuringNextSync = false;
  private long syncCount = 0;

  @Override
  public long currentTerm() {
    return currentTerm;
  }

  @Override
  public Integer votedFor() {
    return votedFor;
  }

  @Override
  public List<LogEntry> loadLog() {
    return new ArrayList<>(log);
  }

  @Override
  public Snapshot loadSnapshot() {
    return snapshot;
  }

  @Override
  public void saveSnapshot(Snapshot snapshot) {
    pending.add(new SaveSnapshot(snapshot));
  }

  @Override
  public void saveTermAndVote(long term, Integer votedFor) {
    pending.add(new TermAndVote(term, votedFor));
  }

  @Override
  public void appendLog(List<LogEntry> entries) {
    pending.add(new Append(List.copyOf(entries)));
  }

  @Override
  public void truncateLog(long fromIndex) {
    pending.add(new Truncate(fromIndex));
  }

  @Override
  public void sync() {
    if (crashDuringNextSync) {
      crashDuringNextSync = false;
      pending.clear();
      throw new CrashDuringSync();
    }
    for (Write write : pending) {
      applyToDisk(write);
    }
    if (!pending.isEmpty()) {
      syncCount++;
    }
    pending.clear();
  }

  /** The server crashed: whatever was written but not synced is lost. */
  public void crash() {
    pending.clear();
  }

  /** Makes the next {@link #sync()} lose its pending writes and throw {@link CrashDuringSync}. */
  public void crashDuringNextSync() {
    crashDuringNextSync = true;
  }

  /** Number of syncs that wrote something (for tests). */
  public long syncCount() {
    return syncCount;
  }

  /** How many log entries are stored after the snapshot (for the log-size tests). */
  public int storedEntries() {
    return log.size();
  }

  /** True if there are writes that a crash would lose (for tests). */
  public boolean hasUnsyncedWrites() {
    return !pending.isEmpty();
  }

  private void applyToDisk(Write write) {
    switch (write) {
      case TermAndVote termAndVote -> {
        currentTerm = termAndVote.term();
        votedFor = termAndVote.votedFor();
      }
      case Append append -> {
        for (LogEntry entry : append.entries()) {
          if (entry.index() != lastIndex() + 1) {
            throw new IllegalArgumentException(
                "entry " + entry.index() + " is not next in the log");
          }
          log.add(entry);
        }
      }
      case Truncate truncate -> {
        while (!log.isEmpty() && log.getLast().index() >= truncate.fromIndex()) {
          log.removeLast();
        }
      }
      case SaveSnapshot save -> {
        snapshot = save.snapshot();
        log.removeIf(entry -> entry.index() <= save.snapshot().lastIncludedIndex());
      }
    }
  }

  private long lastIndex() {
    long base = snapshot == null ? 0 : snapshot.lastIncludedIndex();
    return base + log.size();
  }
}
