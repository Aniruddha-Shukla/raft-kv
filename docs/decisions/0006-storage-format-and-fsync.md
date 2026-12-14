# 0006: Storage format and fsync policy

- Status: accepted
- Date: 2026-12-14
- Phase: 4

## Context

Figure 2 says `currentTerm`, `votedFor` and the log are "updated on stable storage before
responding to RPCs". If a server forgets a vote after a crash, it can vote twice in one term
and two leaders can be elected (our mutation test shows exactly that). If it forgets entries
it acknowledged, a leader may count it toward a majority for an entry that is then lost.

We need (1) a storage interface the core can call, (2) a simulated version whose crash
behavior is realistic, and (3) a file version for real nodes that survives power loss and
detects torn writes.

## Options considered

1. **Rewrite a whole state file on every change** (write to temp file, fsync, rename): simple
   to read back, but rewriting the whole log on every append is O(log size) per write.
2. **Append-only record file**: every change (term and vote, appended entry, truncation) is
   a record; replay on startup. Appends are O(1); the file grows until compaction (Phase 7).
3. **An embedded database (RocksDB, SQLite)**: robust, but hides exactly what this project
   is meant to show, and adds a large dependency.
4. **fsync policy: after every write** vs **once per handled input (group commit)** vs
   **periodically** (fast but unsafe: an acknowledged write can be lost).

## Decision

- `Storage` interface: `saveTermAndVote`, `appendLog`, `truncateLog`, and `sync()`. Writes
  are not durable until `sync()` returns. `RaftNode` calls `sync()` in exactly one place,
  `finish()`, at the end of every input (`onTick`, `onMessage`, `propose`), before the
  `Output` (with its messages) is returned. So one handled message costs at most one fsync,
  however many records it wrote (group commit, option 4b).
- `SimStorage`: in-memory "disk" plus a list of pending writes. `sync()` moves pending writes
  to disk; `crash()` (called when the simulator restarts a crashed server) throws pending
  writes away. A correct core never has pending writes when it crashes, so any missing
  `sync()` would lose data in the chaos tests. `crashDuringNextSync()` simulates power loss
  in the middle of persisting.
- `FileStorage`: one append-only file `raft-state.log` (option 2). Record =
  `[payload length: int][CRC32 of payload: int][payload]`, payload = type byte + fields
  (strings as length + UTF-8). `sync()` writes the buffered records and calls
  `FileChannel.force(false)` (fdatasync on Linux: data and file length).
- Recovery: replay records in order. If the last record is incomplete (short header, length
  beyond the end of file) or fails its CRC, it was torn by a crash during a write: cut the
  file there and continue. If a record **before** the last one fails its CRC, the disk lost
  data the server may already have promised to others: refuse to start
  (`StorageCorruptedException`) instead of silently forgetting a vote or an entry.

## Consequences

- Durability matches the paper: nothing leaves a server before it is synced.
- On macOS `force()` maps to `fsync`, which does not flush the drive's own cache
  (`F_FULLFSYNC` would); our benchmarks run on macOS and Docker, so fsync cost there is
  lower than on a Linux server with a real disk flush. Stated with the Phase 8 numbers.
- Known limit: a flipped bit in the **length** field of a middle record can make the record
  look like it runs past the end of the file, so it is treated as a torn tail and the
  records after it are cut. A real system would add a file header and per-block checksums.
- The file grows forever until Phase 7 adds snapshots and rewrites it.
