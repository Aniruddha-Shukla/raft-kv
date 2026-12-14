package raftkv.core;

import java.util.List;

/**
 * Sent by the leader to replicate log entries, and with no entries as a heartbeat (Figure 2,
 * "AppendEntries RPC: Arguments").
 *
 * @param term the leader's term
 * @param leaderId so followers can redirect clients
 * @param prevLogIndex index of the log entry just before the new ones
 * @param prevLogTerm term of the entry at prevLogIndex
 * @param entries entries to store (empty for a heartbeat)
 * @param leaderCommit the leader's commitIndex
 */
public record AppendEntries(
    long term,
    int leaderId,
    long prevLogIndex,
    long prevLogTerm,
    List<LogEntry> entries,
    long leaderCommit)
    implements RaftMessage {

  public AppendEntries {
    entries = List.copyOf(entries);
  }
}
