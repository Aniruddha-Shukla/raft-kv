# 0004: Commit rule (current term only), the Figure 8 test, and no no-op entry

- Status: accepted
- Date: 2026-12-14
- Phase: 3

## Context

A leader must decide when an entry is committed (safe to apply). The obvious rule, "stored
on a majority", is wrong: Figure 8 of the paper shows an entry from an earlier term that
sits on a majority and is still overwritten by a later leader. Section 5.4.2 fixes this: a
leader only counts replicas for entries of its **current** term; earlier entries become
committed indirectly when a later entry of the current term commits (Log Matching makes
everything before it identical on that majority).

Section 8 also suggests that a new leader append a blank **no-op** entry at the start of
its term, so that it can commit (and learn) everything from earlier terms right away.

## Options considered

1. **Majority only**: simple and wrong (Figure 8).
2. **Majority and current term (section 5.4.2)**: what Figure 2 says (Leaders rule 4).
3. **Option 2 plus a no-op on election**: commits earlier-term entries immediately after
   an election, without waiting for a client command.

## Decision

Option 2, in `RaftNode.advanceCommitIndex`, scanning N from the last index down to
`commitIndex + 1` and stopping at the first entry from an earlier term (all earlier
entries are from earlier terms too).

No no-op entry (option 3 rejected for now): reads go through the log (Phase 5), so the
section 8 read-only reason for a no-op does not apply, and clients always keep sending
commands, which commits earlier entries anyway. A second reason is testability: with a
no-op, every new leader commits its predecessors' entries together with an entry of its
own term in the same message, so the mutation test below could never see the window
Figure 8 is about.

Tests:
- `Figure8Test` builds states (a) to (e) of Figure 8 by hand with servers S1 to S5
  (`ManualCluster`: the test chooses who times out, which messages arrive and who crashes).
  It checks that S1 does not commit the term-2 entry in state (c), that S5 may then legally
  overwrite it in (d), and that committing an entry of term 4 in (e) commits index 2 and
  makes S5 unelectable.
- The `COMMIT_ENTRIES_FROM_PREVIOUS_TERMS` mutation (a test-only flag in `RaftConfig`)
  removes the current-term condition. In the hand-built scenario the checker then reports
  Leader Completeness the moment S5 wins term 5; in the randomized runs it must be caught
  within 1,000 seeds.

## Consequences

- After an election, entries from earlier terms are committed only when the first client
  command of the new term commits. Seed 606 showed this in a test: the last command of a run
  was lost in a leader change, so the new leader could not commit the earlier entries; the
  test now retries commands like a real client (regression test kept).
- The randomized mutation test needed **swarm testing** (each seed draws its own command
  rate and fault rates) to find the Figure 8 window: with one fixed, busy workload it was
  never caught in 1,000 seeds; with swarm profiles it is caught (seed 298).
