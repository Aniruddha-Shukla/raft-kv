# 0010: Snapshot format and when to take one

- Status: accepted
- Date: 2026-12-14
- Phase: 7

## Context

Without compaction the log grows forever: in a 120-second simulated run with four clients
one server's log reached 6,284 entries, and a real node would replay its whole history on every
restart. Section 7 of the Raft paper: each server snapshots its state machine, covering only
committed (here: applied) entries, and discards the log up to that point. A follower so far
behind that the leader no longer has the entries it needs gets the snapshot itself
(InstallSnapshot, Figure 13).

Questions to settle: what goes into a snapshot, when to take one, how it is stored durably, and
how it is sent.

## Options considered

**When to take one**
1. Every K applied entries (count-based).
2. When the log's size in bytes passes a threshold (what production systems usually do).
3. On a timer. Not deterministic in the simulator without care, and unrelated to growth.

**How to store it (FileStorage)**
1. A separate snapshot file next to the log file: two files to keep consistent; a crash between
   writing one and rewriting the other needs a careful recovery order.
2. **Rewrite the log file with the snapshot at its head**: a new file holding [snapshot record,
   term and vote, remaining entries] is written beside the old one, forced, and renamed over it.
   One atomic rename switches from the old state to the new one.

**How to send it**
1. In chunks with offset and done (Figure 13), resumable.
2. In one message.

## Decision

- **Contents.** The state machine's state as a string (`StateMachine.takeSnapshot()`), plus the
  last included index and term. For the key-value store: the data **and the client session
  table**, as JSON with sorted keys (`KvCodec.KvSnapshot`).
- **Why the sessions must be inside.** The session table decides whether a command is applied
  (ADR 0007). A server restored from a snapshot without it forgets which requests it already
  applied; a client's retry of a request that is already inside the snapshot can still sit in
  the log after the snapshot (the client retried after a timeout), and the restored server
  applies it a second time. That is a state machine that behaves differently from one that
  applied the entries one by one. The mutation `snapshot-without-sessions` shows it: seed 10
  appends the same value twice (BUILD_LOG, Phase 7).
- **When.** Every K applied entries (`RaftConfig.snapshotEveryEntries`, 0 = never), checked after
  each batch of applied entries. Simple, deterministic, and gives a clear bound: a server's log
  holds at most K - 1 applied entries plus the entries it has not applied yet. Chaos seeds draw
  K from {never, 3, 10, 50}; K = 3 makes InstallSnapshot happen all the time. A byte-size
  threshold is the better production policy; noted as a later improvement.
- **Storage.** `Storage.saveSnapshot(snapshot)` stores it and drops the log entries it covers.
  `SimStorage` treats it as one more pending write (lost if the server crashes before sync).
  `FileStorage` rewrites the file (option 2): write `raft-state.log.tmp`, force it, rename it
  over `raft-state.log`, force the directory where the OS allows it. A crash before the rename
  leaves the old file (the leftover temp file is deleted on open); after it, the new one. The
  file stays at about one snapshot plus K entries.
- **Order on InstallSnapshot.** When the follower's log conflicts (Figure 13, rule 7: discard
  the entire log), `RaftNode` truncates first and saves the snapshot second. `FileStorage` then
  writes "no entries after the snapshot" in the same atomic rewrite as the snapshot, so a crash
  can never pair the new snapshot with the old, conflicting entries.
- **Sending.** One message with the whole snapshot (option 2): our states are small (kilobytes).
  The reply carries the snapshot's index as `matchIndex`, like our AppendEntries reply, so the
  leader needs no record of what it sent.
- **Receiving** (Figure 13): reject an older term; recognize the sender as leader; ignore a
  snapshot that does not go past our commit index (we already have those entries); if our log
  has the snapshot's last (index, term), keep the entries after it (rule 6), else discard the
  log (rule 7); restore the state machine (rule 8); commitIndex = lastApplied = its index.
- **AppendEntries that start inside a snapshot** are accepted from the snapshot's end: every
  entry in a snapshot is committed, and the current leader holds every committed entry, so the
  logs match there.

## Consequences

- Restart cost is one snapshot plus at most about K entries, not the whole history.
- A leader that compacts often sends whole snapshots to slow followers; with large states that
  needs chunking (Figure 13's offset and done) and a byte-based trigger.
- Snapshots are written while handling an input, so a large snapshot delays that input. The
  paper suggests copy-on-write to snapshot in the background; not needed at our sizes.
- The safety checker now treats entries inside a snapshot as present when the snapshot's last
  entry is the committed one, and checks that whenever a snapshot appears.
