# 0002: Deterministic simulation instead of threads in tests

- Status: accepted
- Date: 2026-12-14
- Phase: 1

## Context

Raft bugs hide in rare interleavings: a vote that arrives just after a crash, a reply
reordered behind a newer request, a partition that heals mid-election. Tests that start
real threads and sockets hit such interleavings by luck, and when they do fail, the failure
cannot be reproduced: the next run schedules threads differently. We need to explore many
fault scenarios quickly **and** replay any failing one exactly.

## Options considered

1. **Real threads and sockets in tests, with injected sleeps and kills**: closest to
   production, but slow (real timeouts), flaky, and a failure cannot be replayed.
2. **Jepsen-style testing of real processes**: excellent for finding bugs in the real
   system, but heavy (VMs, SSH, a Clojure toolchain) and still not replayable.
3. **Deterministic simulation (the FoundationDB approach)**: one thread runs every node; a
   simulated clock and one seeded RNG decide message delays, losses, duplicates, partitions,
   crashes and timeouts. The code under test never sees a thread or a real clock.

## Decision

Option 3. `raftkv.sim` provides:
- `SimClock`: time moves only when the simulator takes the next event; it jumps straight to
  that event's time, so 10,000 simulated seconds take under a second.
- `SimRandom`: **one** `java.util.Random(seed)` per run. Every random choice (delays,
  drops, election timeouts, faults, workloads) is drawn from it in a fixed order, so the
  seed determines everything. `java.util.Random`'s algorithm is fixed by the Java
  specification, so a seed means the same on every JVM.
- `Simulator`: a priority queue of events ordered by **(time, sequence number)**. The
  sequence number breaks ties in creation order, so two events at the same millisecond
  always run in the same order. Event kinds: message delivery, node tick, scheduled action
  (faults, client operations).
- `Node`: `onMessage(from, message, now)` and `onTick(now)` **return** the messages to send.
  Nodes never send, sleep or read a clock, which is what lets one thread run them all.
- `SimNetwork`: per-message delay, drop, duplicate and reorder probabilities, and
  partitions as groups of nodes. Partitions are checked when a message is sent **and** when
  it would be delivered, so a partition also cuts messages already in flight.
- Crash discards the node object (its pending ticks are ignored through an incarnation
  number); restart builds a new object through a `NodeFactory`, which hands over only what
  is durable.
- `Trace`: one JSON line per event. Its SHA-256 proves byte-identical replay; the last 400
  lines are kept in memory for failure reports.

The ArchUnit rule from Phase 0 keeps threads, real clocks, unseeded randomness and
hash-ordered collections out of `core`, `kv`, `sim` and `check`.

## Consequences

- A failing seed is a complete bug report: replay it with tracing on and get the same run.
- Raft must be written as a pure state machine (ADR 0003 onward): inputs in, messages out.
  This also makes unit tests of single handlers easy.
- The simulator models a network, not a machine: it does not model slow disks, clock drift
  or CPU contention. The real TCP runtime (Phase 8) covers what simulation cannot.
- Turning tracing off must never change the run: the trace only records, it never draws
  from the RNG.
