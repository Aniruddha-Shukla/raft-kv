# RaftKV build plan

One phase per branch (`phase-N`). A phase is done only when **every** acceptance check
passes, the "every phase" checklist is complete, and the result is recorded in
`docs/BUILD_LOG.md`. The prompt to start each phase is in `docs/PHASE_PROMPTS.md`.

**Current phase: all phases (0-9) done.** Next: make the repository public and switch on
GitHub Pages (see the Phase 9 entry in BUILD_LOG.md).

Expected effort: about 4 to 6 weeks part-time. Phases 2, 3 and 6 are the hardest; budget
extra time for them.

## Every phase: definition of done

1. `./gradlew build` is green (compile, format check, all tests, ArchUnit determinism rule).
2. CI on GitHub Actions is green on the branch.
3. New design choices have an ADR in `docs/decisions/`.
4. `docs/BUILD_LOG.md` has an entry: what changed, commands run and their results, open
   issues, and three interview-style questions about the phase.
5. The author can explain every new class without reading it.

## Architecture in one picture

```
           tests / chaos runner / benchmarks
                        |
     +------------------+------------------+
     |                                     |
 Simulator (sim/)                    Node process (net/)
 one thread, seeded RNG,             real threads, real clock,
 simulated clock + network,          TCP transport, file storage
 in-memory "durable" storage             |
     |                                     |
     +---------> RaftNode (core/) <--------+
                 pure state machine:
                 handle(message), tick(), clientRequest()
                 -> returns messages to send + entries to apply
                        |
                 KvStateMachine (kv/)
```

The Raft core never sends anything itself: it returns what to send. That one decision is
what makes the whole system testable deterministically (ADR 0002).

---

## Phase 0: Project setup

**Goal:** an empty project where good habits are enforced from the first commit.

**Deliverables**
- Gradle (Kotlin DSL) with the wrapper; the newest Java LTS installed on the machine
  (check `java -version`); JUnit 5, AssertJ, ArchUnit, Spotless with google-java-format.
- Package skeleton from `CLAUDE.md`, each with a `package-info.java` saying what goes there.
- `DeterminismRulesTest` (ArchUnit): classes in `core`, `kv`, `sim`, `check` must not use
  `Thread`, `java.util.concurrent`, `System.currentTimeMillis/nanoTime`, `java.time.Instant.now`,
  `Math.random` or `new Random()` without a seed.
- GitHub Actions workflow running `./gradlew build`.
- `docs/decisions/0000-template.md`, `0001-java-and-gradle.md`; `docs/BUILD_LOG.md`;
  a short `README.md` saying what the project will be.

**Acceptance checks**
1. `./gradlew build` passes locally and in CI.
2. A deliberately added `Thread.sleep` in `core` makes the build fail (then remove it).

---

## Phase 1: Deterministic simulator

**Goal:** run many fake nodes in one thread, with faults, reproducibly from a seed.

**Deliverables**
- `SimClock` (simulated milliseconds) and `SimRandom` (one seeded RNG for the whole run).
- `Node` interface: `onMessage(from, message)`, `onTick(now)`; returns outgoing messages.
- `SimNetwork`: per-message delay drawn from the RNG; drop, duplicate and reorder
  probabilities; partitions (sets of nodes that cannot reach each other); heal.
- `Simulator`: an event queue ordered by (time, sequence number), runs until a time limit
  or condition; can crash and restart a node.
- `Trace`: every event (send, deliver, drop, tick, crash, restart) as one JSON line.
- A toy `EchoNode` protocol to test the simulator itself.

**Acceptance checks**
1. Same seed, same trace, byte for byte, across 100 seeds (hash compared).
2. Different seeds give different traces.
3. With drop probability 1.0 nothing is delivered; with a partition {A} | {B, C}, no
   message crosses it; after heal, messages flow again.
4. 10,000 simulated seconds of the echo protocol run in under a few seconds of real time.

**ADR:** 0002 deterministic simulation instead of threads in tests.

---

## Phase 2: Leader election

**Goal:** a cluster that always agrees on at most one leader per term.

**Deliverables**
- `RaftNode` with follower / candidate / leader roles, `currentTerm`, `votedFor`.
- RequestVote RPC and the term rules from Fig. 2 ("if RPC request or response contains
  term T > currentTerm: set currentTerm = T, convert to follower").
- Randomized election timeout (from the seeded RNG); leader heartbeats (empty
  AppendEntries).
- `SafetyChecker.electionSafety()`: run after every simulator step.

**Acceptance checks**
1. Across 1,000 seeds with random partitions, crashes and message loss: never two leaders
   in the same term.
2. With a healthy network, a 5-node cluster elects a leader within a bound you state
   (for example 10 election timeouts) in every seed.
3. Crash the leader: a new leader with a higher term is elected.
4. A node partitioned alone keeps starting elections but never becomes leader, and on
   heal the cluster settles on one leader.

**ADR:** 0003 election timeout and heartbeat values, and why.

---

## Phase 3: Log replication

**Goal:** committed entries are never lost or reordered, on any node.

**Deliverables**
- Log entries (term, index, command); AppendEntries with `prevLogIndex/prevLogTerm`
  consistency check; conflict truncation; `nextIndex` / `matchIndex` per follower.
- Commit rule: a leader commits an entry only when a majority stores it **and** it is from
  the leader's current term (section 5.4.2; Fig. 8 explains why).
- `lastApplied` and an `apply` output to a pluggable state machine (a simple counter
  for now).
- Invariant checks after every step: Log Matching, Leader Append-Only, Leader Completeness,
  State Machine Safety.
- A faster conflict rollback (conflict term / conflict index), with an ADR.

**Acceptance checks**
1. 1,000 seeds with faults: all four invariants hold at every step.
2. Every committed entry is eventually applied by every live, connected node, in the same
   order.
3. The Figure 8 scenario from the paper is written as an explicit test and passes.
4. A **mutation test**: a test-only flag that removes the "current term only" commit
   rule makes the invariant checks fail within the 1,000 seeds. This proves the checker
   can catch a real Raft bug.

**ADR:** 0004 commit rule and the Figure 8 test; 0005 conflict rollback.

---

## Phase 4: Persistence and crash recovery

**Goal:** a node that crashes and restarts never breaks safety.

**Deliverables**
- `Storage` interface for `currentTerm`, `votedFor` and the log.
- `SimStorage`: survives a simulated crash; optionally loses writes that were not synced.
- `FileStorage`: append-only log file, each record with length and CRC32, `fsync` before
  replying; a torn or corrupt tail is detected and cut on restart.
- The core persists before replying (enforced by tests that crash right after persisting
  and right before).

**Acceptance checks**
1. 1,000 seeds with frequent crash/restart: all invariants still hold.
2. A test that skips persisting `votedFor` (test-only flag) produces two leaders in one
   term within the seeds: the mutation is caught.
3. `FileStorage` tests: restart reads back exactly what was written; a truncated last
   record and a flipped byte are detected and handled.

**ADR:** 0006 storage format and fsync policy.

---

## Phase 5: Key-value service and clients

**Goal:** a usable store whose clients get exactly-once effects despite retries.

**Deliverables**
- `KvStateMachine`: `get`, `put`, `delete`, `append` (append makes duplicates visible).
- Client sessions: each request carries (clientId, sequenceNumber); the state machine
  remembers the last result per client and never applies a request twice.
- Simulated clients: find the leader (redirect hints), time out, retry the same request.
- Reads go through the log (simple and linearizable; ADR on why, and on ReadIndex as a
  later optimization).
- `History`: every client operation recorded with invoke time, return time and result.

**Acceptance checks**
1. With message duplication and client retries on, an `append` is never applied twice.
2. Clients make progress whenever a majority is connected.
3. Histories are written to the trace for the checker in Phase 6.

**ADR:** 0007 client sessions and duplicate detection; 0008 reads through the log.

---

## Phase 6: Linearizability checker and chaos testing

**Goal:** evidence that the store is linearizable under faults, and a tool that finds
bugs.

**Deliverables**
- `LinearizabilityChecker` for the key-value model: Wing and Gong style search with
  memoization, checking each key separately (linearizability is compositional per key).
  Handles operations that never returned (they may or may not have happened).
- Unit tests with small hand-made histories, both linearizable and not.
- `ChaosRunner` (`./gradlew simulate -Pseeds=N`): random workloads with partitions,
  crashes, restarts, drops, duplicates and delays; checks invariants and the history;
  prints the failing seed and a one-line replay command.
- Mutation tests again: break client dedup, or serve reads from a stale leader without
  the log; the checker must catch each.

**Acceptance checks**
1. 10,000 seeds: zero invariant violations, zero linearizability violations.
2. Each mutation is caught, and its failing seed replays to the same failure.
3. Checker runtime per history stays bounded (state the history size you test).

**ADR:** 0009 checker algorithm and its limits.

---

## Phase 7: Snapshots and log compaction

**Goal:** logs stay bounded and slow followers still catch up.

**Deliverables**
- Snapshot of the state machine **including** the client session table.
- Log compaction up to the snapshot index; InstallSnapshot RPC (single chunk is fine).
- Restart from snapshot plus remaining log, in `SimStorage` and `FileStorage`.

**Acceptance checks**
1. Chaos runs from Phase 6 still pass with snapshots every K entries.
2. A follower partitioned away for a long time catches up via InstallSnapshot.
3. Log size stays under a bound you state during a long run.

**ADR:** 0010 snapshot format and when to take one.

---

## Phase 8: Real network runtime and benchmarks

**Goal:** the same Raft code running as real processes, with measured performance.

**Deliverables**
- TCP transport: length-prefixed frames, JSON messages (or a simple binary format, with an
  ADR), reconnects; a node process that drives `RaftNode` from one event-loop thread with
  a real clock.
- Config for a 3- or 5-node cluster on localhost; a script or Docker Compose file to start
  it; a small CLI client.
- Load generator: N concurrent clients, mixed get/put; latency histogram (HdrHistogram).
- Failover benchmark: kill the leader process, measure how long writes stall.
- Results written to `bench/results/*.json` and a script that builds the README tables.

**Acceptance checks**
1. A real 3-node cluster serves reads and writes; killing any one node keeps it working;
   killing two stops writes; restarting them recovers without data loss.
2. Throughput and p50 / p99 latency for 3 and 5 nodes, with the machine and settings stated.
3. Leader failover time measured over at least 20 kills (median and p95).

**ADR:** 0011 transport and wire format.

---

## Phase 9: Visualizer, README and demo

**Goal:** someone can understand and trust the project in two minutes.

**Deliverables**
- A static page in `visualizer/` (plain HTML and JavaScript) that replays a trace: nodes,
  roles, terms, logs, messages in flight, partitions, crashes, on a timeline with a slider.
- A few recorded traces, including one where the checker catches a mutation.
- Published on GitHub Pages: this is the **live demo link** for the resume.
- Final README: what it is, the architecture picture, how correctness is tested, results
  tables, how to reproduce, honest limitations (no membership changes, single-chunk
  snapshots, localhost benchmarks), next steps.

**Acceptance checks**
1. The visualizer replays a 5-node trace with a partition and a leader change.
2. A newcomer can clone, build, run chaos tests and the cluster from the README alone.
3. Every number in the README comes from a results file in the repo.

---

## Out of scope (say so in the README)

Cluster membership changes, multi-Raft sharding, Byzantine faults, a production wire
protocol, and anything beyond localhost benchmarks.
