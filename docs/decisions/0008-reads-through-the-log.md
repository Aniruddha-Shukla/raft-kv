# 0008: Reads go through the log

- Status: accepted
- Date: 2026-12-14
- Phase: 5

## Context

A read must be linearizable: it must see every write that completed before the read was
invoked. A server that answers a read from its own state can be stale: a follower can lag,
and a leader can be deposed without knowing it (it is in a minority partition while a new
leader in the majority commits new writes). Section 8 of the Raft paper lists this problem
and two ways out.

## Options considered

1. **Read locally on any server.** Fast, but not linearizable (stale followers; deposed
   leaders). Rejected. It will be a mutation in Phase 6 to show the checker catches it.
2. **Read through the log.** The leader appends the `get` like any write; the answer is the
   value at the moment the entry is applied. A deposed leader cannot commit, so it cannot
   answer. Costs one replication round and one log entry (and an fsync) per read.
3. **ReadIndex** (paper §8, "read-only operations"): the leader records its commit index,
   confirms it is still leader with a round of heartbeats acknowledged by a majority, waits
   until it has applied up to that index, then answers locally. No log entry, no disk write.
   Needs care: a new leader must first commit an entry of its own term (we do not commit a
   no-op on election, ADR 0004), so it would have to add one.
4. **Leader leases**: answer locally while a lease is valid. Depends on bounded clock drift,
   which this project does not want to assume.

## Decision

Option 2, for simplicity and because it is obviously correct: the read is ordered in the log
with every write, so the linearizability argument is the same as for writes. Every
operation has one code path.

ReadIndex is the planned optimization if read throughput matters. It would need: a no-op
entry at the start of each term, a "read confirmations" round, and a queue of reads waiting
for `lastApplied >= readIndex`.

## Consequences

- Reads cost as much as writes (one round trip to a majority plus an fsync on each server).
  The Phase 8 benchmark reports a mixed workload, so this cost is visible in the numbers.
- Reads add entries to the log, so the log grows faster (compaction in Phase 7 handles it).
- A read during a leader change times out and is retried, just like a write.
