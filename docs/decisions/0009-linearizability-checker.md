# 0009: The linearizability checker, and where the chaos driver lives

- Status: accepted
- Date: 2026-12-14
- Phase: 6

## Context

The safety invariants (Phases 2 to 4) check Raft's internal state. They cannot see bugs that sit
between Raft and the client: answering a read from the wrong place, applying a retried request
twice, replying before an entry is committed. The property the user cares about is
**linearizability**: every operation appears to take effect at one instant between its call and
its return, and the results are those of one correct map executing them in that order.

We need a checker that decides this for the histories `SimKvClient` records (Phase 5), and a
driver that runs it over thousands of random seeds.

## How the checker works (a four-operation example)

Four operations on key `x`; numbers are the order in which calls and returns happened:

```
A: put(x, "1")    call 1 ................ return 4
B: put(x, "2")       call 2 ................ return 5
C: get(x) -> "2"        call 3 ................ return 6
D: get(x) -> "1"                                       call 7 .. return 8
```

The checker puts the eight events in one list, `[A.call, B.call, C.call, A.ret, B.ret, C.ret,
D.call, D.ret]`, keeps a current value (initially absent) and walks from the front:

1. `A.call`: linearize A now? A put is always allowed. Value "1". A's call and return leave
   the list; remember the choice; go back to the front.
2. `B.call`: linearize B. Value "2". Front.
3. `C.call`: C must return the current value, "2": it does. Linearize C. Front.
4. `D.call`: D must return "1", but the value is "2": not now; move on. Next is `D.ret`.
5. Reaching a return means D should already be placed, and it cannot go any later. So the
   **last choice was wrong**: undo C (put its events back) and continue after `C.call`. The
   next event is `C.ret`, also a return: undo B too (value back to "1") and continue after
   `B.call`.
6. `C.call` wants "2", value is "1": move on. `B.ret` is a return: undo A (value absent) and
   continue after `A.call`.
7. `B.call`: linearize B first this time. Value "2". Front: `A.call`: value "1". Front:
   `C.call` wants "2": no; `C.ret` is a return: undo A, continue after `A.call`.
8. `C.call` sees "2": linearize C. Front: `A.call`: value "1". Front: `D.call` sees "1":
   linearize D. The list is empty.
9. Found the order **B, C, A, D**: linearizable. 14 steps.

If C had been called only after A and B both returned (call 6), the search would run out of
choices to undo (C demands B last; D demands A last): **not linearizable**. Both cases are unit
tests (`LinearizabilityCheckerTest.theAdrExample...`).

**Memoization.** The pair (set of operations already linearized, current value) fully
describes the rest of the search. The checker remembers every pair it has explored; reaching
one again means its whole subtree already failed, so it backtracks at once. This is what keeps
real histories fast: with at most five clients, at most five operations overlap at any moment,
and the number of distinct pairs stays close to linear in the history length.

**Per key.** Linearizability is compositional (Herlihy and Wing, 1990): a history is
linearizable if and only if the sub-history of each object is. Every operation touches one
key, so each key is checked on its own, which shrinks the search a lot.

**Operations that never returned.** A client may stop waiting (here: the run ends while a
request is outstanding). Such an operation may or may not have taken effect. Its return is
placed after every other event, so the search may linearize it anywhere after its call,
including at the very end, where it changes nothing anybody saw (= "it never happened"). A GET
that never returned observed nothing and is dropped.

## Options considered

1. **Use an existing checker (Knossos, Porcupine).** They are not Java, and the brief asks for
   our own implementation from the algorithm's description.
2. **Brute force over all orders.** Exponential; useless past ~10 concurrent operations.
3. **Wing and Gong search with Lowe's memoization, per key** (chosen).
4. **Check only simpler properties** (e.g. "every acknowledged write appears once"). Misses
   stale reads, which is exactly the local-reads bug.

## Decision

Option 3, in `raftkv.check.LinearizabilityChecker`:

- Model: one register per key holding a string or nothing; `get` must return the value; `put`
  sets it; `delete` clears it; `append` concatenates (an absent value counts as "").
- A search budget per key (default 20,000,000 steps). Running out returns `GAVE_UP`, which the
  chaos runner reports as a failure, never as a pass.
- The memo is a `LinkedHashSet` of (BitSet, value) records: hashing is deterministic and the
  set is never iterated, so the determinism rule (CLAUDE.md) holds.

**The chaos driver.** `raftkv.check.ChaosRun` runs one seed: it draws a scenario from the
seed (3 or 5 servers, 2 to 5 clients, one hot key or three keys, loss, duplication and
reordering up to 10%, 10% and 5%, crash and partition rates, retry timeouts of 100 to 1000 ms),
injects faults for 8 s, then heals and restarts everything, stops at 12 s, and checks the
invariants (after every step) and the history (at the end). It is deterministic.

`raftkv.chaos.ChaosMain` (`./gradlew simulate`) runs many seeds on a thread pool and measures
wall-clock time. Threads and clocks are forbidden in the deterministic packages, so the driver
gets its own package outside them. Running seeds in parallel cannot change any seed's result:
each seed builds its own simulator, RNG, cluster and storage, and no code under test has
static mutable state.

## Consequences and limits

- The checker is exponential in the worst case (many overlapping operations with outputs
  that rule out most orders). Our histories have at most five overlapping operations; the
  largest numbers measured are in BUILD_LOG (Phase 6). A workload with hundreds of clients
  would need a different approach (e.g. partitioning the history by quiet points).
- Only the key-value model is checked. Raft-level properties are the safety checker's job.
- A `GAVE_UP` result proves nothing; a raised budget or smaller histories are the fix, never
  counting it as a pass.
- Failure messages name the deepest point the search reached. That is a hint, not a
  minimal explanation; the trace of the replayed seed is the real explanation.
