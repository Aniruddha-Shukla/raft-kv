# 0005: Faster conflict rollback and optimistic nextIndex

- Status: accepted
- Date: 2026-12-14
- Phase: 3

## Context

When a follower's log does not match at `prevLogIndex`, Figure 2 says the leader decrements
`nextIndex` by one and retries. A follower that missed many entries, or holds a long run of
entries from a stale term, then needs one round trip per entry. Section 5.3 (last
paragraphs) describes a faster variant: the rejection carries the conflicting term and the
first index the follower stores for that term, and the leader skips the whole term at once.

A second question is what the leader does with `nextIndex` after **sending** entries: Figure
2 only updates it on replies, so every heartbeat until the reply arrives resends the same
entries.

## Options considered

1. **Decrement by one** (Figure 2): simplest, slow for long divergences.
2. **Section 5.3 hint**: reply `conflictTerm` (term at `prevLogIndex`, or 0 if the log is
   too short) and `conflictIndex` (first index of that term, or `lastIndex + 1`); the leader
   sets `nextIndex = conflictIndex`. One round trip per conflicting term.
3. **Option 2 plus searching the leader's log for its last entry of `conflictTerm`**: can
   save one more round trip in some cases, but adds a search and more cases to reason about.
4. **nextIndex only moves on replies**: resends in-flight entries on every heartbeat.
5. **Optimistic nextIndex (pipelining)**: after sending entries up to index k, set
   `nextIndex = k + 1`; a lost message is noticed when the follower rejects the next one
   (its log is too short), and the hint moves `nextIndex` back.

## Decision

Option 2 and option 5. The leader clamps the retry point to
`[matchIndex + 1, lastIndex + 1]`, so a late or duplicated rejection can never move
`nextIndex` behind an entry the follower is known to hold. On a successful reply,
`matchIndex` only grows (replies can be reordered) and `nextIndex` becomes at least
`matchIndex + 1`. Each AppendEntries carries at most 64 entries.

## Consequences

- Safety does not depend on any of this: a wrong `nextIndex` only costs extra round trips,
  because the consistency check (`prevLogIndex`/`prevLogTerm`) and the conflict rule decide
  what a follower stores. `RaftNodeReplicationTest` covers the hints and the retry.
- With a lossy network the leader learns about a lost message one heartbeat later (50 ms)
  than with resend-on-every-heartbeat. That is acceptable for this project.
