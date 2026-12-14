# 0007: Client sessions and duplicate detection

- Status: accepted
- Date: 2026-12-14
- Phase: 5

## Context

A client sends a request, the leader appends it, and then the reply is lost, or the leader
crashes after committing the entry but before answering, or the network duplicates the
request. The client cannot tell "not done" from "done, reply lost", so it must retry. A
retry of `append k "x,"` that lands in the log a second time would append twice. Section 8 of
the Raft paper ("Client interaction") says the state machine should track the latest serial
number processed for each client, with the response, and answer a repeated serial number
without executing it again.

## Options considered

1. **No detection; make every operation idempotent.** `put` is idempotent on its own, but
   `append` is not, and even a retried `put` can overwrite a later `put` from another client
   (the retry reorders it). Rejected.
2. **Detect duplicates at the leader before proposing** (a table of in-flight requests).
   That table is not replicated, so it is lost on leader change; the new leader appends the
   retry again. Not enough on its own.
3. **Sessions in the replicated state machine** (paper §8): every command carries
   `(clientId, sequence)`; the state machine keeps, per client, the last sequence applied
   and its result. Every replica makes the same decision because it is part of the
   deterministic state.

## Decision

Option 3. `KvCommand` carries `clientId` and `sequence`. `KvStateMachine` keeps a
`Session(lastSequence, lastResult)` per client in a `TreeMap` (ordered, so state is
deterministic and can go into a snapshot in Phase 7). When an entry is applied:

- `sequence > lastSequence`: execute, remember the result.
- `sequence == lastSequence`: a duplicate; do not execute; return the remembered result (so a
  retried `get` answers what the first execution saw, which is the correct linearizable
  answer: that execution happened between the client's invoke and its return).
- `sequence < lastSequence`: a very late copy of an old request; ignore it (the client has
  already moved on, so nobody waits for the answer).

This requires each client to have **at most one request outstanding** and to retry the same
`(clientId, sequence)` until it gets an answer. `SimKvClient` (and the Phase 8 CLI client)
work this way. A request may appear in the log more than once; that is fine because the
second copy is a no-op.

The mutation `KvStateMachine(detectDuplicates = false)` turns this off for tests.

## Consequences

- Exactly-once *effects* even though delivery is at-least-once.
- The session table grows by one entry per client forever. The paper suggests expiring
  sessions (agreed through the log, by time from the leader); we do not need it for this
  project's fixed set of clients, and note it as a known limit.
- The session table is part of the state and must be in every snapshot (Phase 7); otherwise
  a server restored from a snapshot would re-apply a duplicate that arrives later.
- Check: 300 hostile seeds (10% loss, 20% duplication, crashes and partitions) applied no
  append twice; with detection off, seed 1 already shows a double append.
