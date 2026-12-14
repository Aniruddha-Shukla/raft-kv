# Prompts for Claude Code, one per phase

How to use them:
- Open Claude Code in the project folder. Start each phase in a **new session**.
- Switch to **plan mode** first (Shift+Tab until it says plan mode), paste the prompt,
  read the plan, and approve it only when you understand it.
- After the phase: read the diff, run `./gradlew build` yourself, answer the three
  questions Claude asks you, then say "merge and push" when you are happy.
- If you cannot explain a class Claude wrote, say so: "Explain `X` to me line by line,
  then quiz me." That is the point of the project.

---

## Phase 0: Project setup

```
We are starting RaftKV. Read CLAUDE.md and docs/BUILD_PLAN.md first. We are in Phase 0.

Create branch phase-0. Set up the project exactly as Phase 0 in docs/BUILD_PLAN.md says:
- Check which Java and Gradle versions are installed (java -version). Use the newest Java
  LTS that is installed; if none, tell me what to install and stop.
- Gradle Kotlin DSL with the wrapper, JUnit 5, AssertJ, ArchUnit, Jackson, Spotless with
  google-java-format. Check each library's current version instead of guessing.
- The package skeleton from CLAUDE.md, each package with a package-info.java.
- DeterminismRulesTest (ArchUnit) enforcing the determinism rules in CLAUDE.md for
  core, kv, sim and check.
- A GitHub Actions workflow that runs ./gradlew build.
- docs/decisions/0000-template.md and 0001-java-and-gradle.md, docs/BUILD_LOG.md and a
  short README.md.

Then prove acceptance check 2: add a Thread.sleep in core, show the build failing, remove
it. Run ./gradlew build, append the BUILD_LOG entry, and commit in small steps.
Do not merge or push.
```

---

## Phase 1: Deterministic simulator

```
Read CLAUDE.md, Phase 1 in docs/BUILD_PLAN.md and the last entry of docs/BUILD_LOG.md.
Create branch phase-1 from main.

Build the deterministic simulator in raftkv.sim, as Phase 1 describes:
SimClock, SimRandom (one seeded RNG per run), the Node interface (onMessage, onTick,
returning outgoing messages instead of sending them), SimNetwork (delay, drop, duplicate,
reorder, partitions, heal), Simulator (event queue ordered by time then sequence number,
crash and restart of a node), and Trace (one JSON line per event).

Test it with a toy EchoNode protocol. Write the four acceptance checks as tests, including
"same seed gives a byte-identical trace" across 100 seeds by comparing hashes.

Before writing code, explain the design in plain words: how time advances, how one RNG
keeps everything reproducible, and why no class here may use threads. Write ADR 0002.
Work in small steps, run ./gradlew build after each, update the BUILD_LOG, and at the end
ask me three interview-style questions about the simulator. Do not merge or push.
```

---

## Phase 2: Leader election

```
Read CLAUDE.md, Phase 2 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-2 from main.

Implement leader election in raftkv.core, using the Raft paper (Figure 2 and section 5.2)
as the spec. Do not copy any existing Raft implementation.
- RaftNode with follower, candidate and leader roles, currentTerm and votedFor.
- RequestVote and the term rules; randomized election timeouts from the simulator's RNG;
  heartbeats as empty AppendEntries.
- Every rule gets a comment citing the paper, e.g. // Fig. 2, RequestVote receiver rule 2.
- SafetyChecker.electionSafety(), run by the simulator after every step.

Write the four acceptance checks from Phase 2 as tests (1,000 seeds with partitions,
crashes and message loss). If any seed fails, do not change timeouts to hide it: show me
the trace around the failure, explain the cause, fix it, and keep the seed as a
regression test.

Before coding each handler, tell me in two sentences which rule it implements. Write ADR
0003 for the timeout values. Update the BUILD_LOG and end by asking me three interview
questions about elections (for example: why are timeouts randomized?). Do not merge or
push.
```

---

## Phase 3: Log replication

```
Read CLAUDE.md, Phase 3 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-3 from main.

Implement log replication in raftkv.core from Figure 2 and sections 5.3 and 5.4:
log entries, AppendEntries with the prevLogIndex/prevLogTerm check, conflict truncation,
nextIndex and matchIndex, the commit rule (majority AND current term, section 5.4.2),
lastApplied and an apply output to a simple counter state machine. Add the faster
conflict rollback (conflict term and index) with ADR 0005.

Add invariant checks run after every simulator step: Log Matching, Leader Append-Only,
Leader Completeness and State Machine Safety.

Tests, as in Phase 3's acceptance checks:
1. 1,000 seeds with faults, all invariants hold at every step.
2. Every committed entry is applied by every live connected node, in the same order.
3. The Figure 8 scenario from the paper as an explicit, hand-built test.
4. A mutation test: a test-only flag that drops the "current term only" commit rule must
   make the checks fail within the seeds. Show me the failing seed and the trace lines
   that prove the bug.

Explain the Figure 8 problem to me before writing the commit rule. Write ADR 0004, update
the BUILD_LOG, and end with three interview questions. Do not merge or push.
```

---

## Phase 4: Persistence and crash recovery

```
Read CLAUDE.md, Phase 4 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-4 from main.

Add durable state as Phase 4 describes:
- A Storage interface for currentTerm, votedFor and the log.
- SimStorage that survives a simulated crash, with an option to lose writes that were not
  synced.
- FileStorage in raftkv.storage: append-only file, each record with length and CRC32,
  fsync before the node replies; a torn or corrupt tail is detected and cut on restart.
- The core persists before replying. Add tests that crash a node right before and right
  after persisting.

Acceptance tests: 1,000 seeds with frequent crash and restart keep every invariant; a
test-only flag that skips persisting votedFor must produce two leaders in one term (show
me the seed); FileStorage round-trip, truncated-record and flipped-byte tests.

Explain why votedFor must be durable before I approve the plan. Write ADR 0006 (format and
fsync policy), update the BUILD_LOG, and end with three interview questions. Do not merge
or push.
```

---

## Phase 5: Key-value service and clients

```
Read CLAUDE.md, Phase 5 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-5 from main.

Build the key-value service as Phase 5 describes:
- KvStateMachine in raftkv.kv with get, put, delete and append.
- Client sessions: every request carries clientId and sequenceNumber; the state machine
  stores the last result per client and never applies a request twice.
- Simulated clients that find the leader from redirect hints, time out and retry the same
  request.
- Reads go through the log (ADR 0008 explains why, and ReadIndex as a later option).
- A History recorder: invoke time, return time and result for every client operation,
  written into the trace.

Tests: with duplication and retries on, an append is never applied twice; clients make
progress whenever a majority is connected; histories appear in the trace.

Write ADR 0007 (sessions and duplicate detection) and 0008, update the BUILD_LOG, and end
with three interview questions (for example: what goes wrong without client sequence
numbers?). Do not merge or push.
```

---

## Phase 6: Linearizability checker and chaos testing

```
Read CLAUDE.md, Phase 6 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-6 from main.

Build the evidence that RaftKV is correct:
1. LinearizabilityChecker in raftkv.check for the key-value model: a Wing and Gong style
   search with memoization, checking each key separately, and handling operations that
   never returned. Write it from the algorithm's description, not from an existing
   library. First write unit tests with small hand-made histories (linearizable and not)
   and get them passing.
2. ChaosRunner, run with ./gradlew simulate -Pseeds=N: random workloads with partitions,
   crashes, restarts, drops, duplicates and delays; checks invariants and the history;
   on failure prints the seed and a one-line replay command
   (./gradlew simulate -Pseed=S -Ptrace).
3. Mutation tests: break client deduplication, and serve reads from the local state
   without the log. The checker must catch each one; show me the failing seeds.

Then run 10,000 seeds and report: zero violations, total run time, and the largest history
checked. Explain the checker's algorithm to me with a 4-operation example before coding
it. Write ADR 0009, update the BUILD_LOG with the numbers, and end with three interview
questions (for example: what does linearizable mean, in one sentence?). Do not merge or
push.
```

---

## Phase 7: Snapshots and log compaction

```
Read CLAUDE.md, Phase 7 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-7 from main.

Add snapshots as Phase 7 describes: a snapshot of the key-value state including the client
session table, log compaction up to the snapshot index, the InstallSnapshot RPC (one chunk
is fine), and restart from snapshot plus remaining log in both SimStorage and FileStorage.

Tests: the Phase 6 chaos runs still pass with a snapshot every K entries; a follower cut
off for a long time catches up through InstallSnapshot; log size stays under a stated
bound in a long run. Explain why the session table must be inside the snapshot.

Write ADR 0010, update the BUILD_LOG, and end with three interview questions. Do not merge
or push.
```

---

## Phase 8: Real network runtime and benchmarks

```
Read CLAUDE.md, Phase 8 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-8 from main.

Run the same RaftNode as real processes:
- raftkv.net: a TCP transport with length-prefixed frames and reconnects, and a node
  process that drives RaftNode from one event-loop thread with a real clock and
  FileStorage. Threads are allowed here and only here.
- Cluster config for 3 and 5 nodes on localhost, a script or Docker Compose file to start
  them, and a small CLI client.
- raftkv.bench: a load generator with N concurrent clients and an HdrHistogram latency
  report; a failover benchmark that kills the leader process and measures how long
  writes stall, over at least 20 kills.
- Results as JSON in bench/results/ and a script that writes the README results tables
  from them.

Acceptance: a 3-node cluster survives any one node being killed, stops writes with two
killed, and recovers without data loss when they return. Report throughput and p50/p99 for
3 and 5 nodes and failover median and p95, stating the machine and settings.

Write ADR 0011 (transport and wire format), update the BUILD_LOG with the numbers, and end
with three interview questions. Do not merge or push.
```

---

## Phase 9: Visualizer, README and demo

```
Read CLAUDE.md, Phase 9 in docs/BUILD_PLAN.md and the last BUILD_LOG entry. Create branch
phase-9 from main.

1. visualizer/: a static page in plain HTML, CSS and JavaScript (no framework) that loads a
   trace file and replays it on a timeline with a slider: nodes with role and term, their
   logs and commit index, messages in flight, partitions and crashes.
2. Record a few small traces: a normal leader election, a partition with a leader change,
   and one where a mutation is caught by the checker.
3. A GitHub Actions workflow that publishes visualizer/ to GitHub Pages. Tell me the
   settings I need to switch on in the repository; do not change them yourself.
4. The final README: what RaftKV is, the architecture picture, how correctness is tested
   (simulator, invariants, linearizability, mutation tests), results tables generated from
   the results files, how to reproduce everything, honest limitations, next steps.

Then do a newcomer check: clone the repo into a temp folder and follow only the README.
Fix anything that breaks. Update the BUILD_LOG and end with the five questions you think
an interviewer is most likely to ask about this project. Do not merge or push.
```

---

## After the project: resume bullets

```
Read docs/BUILD_LOG.md, the README results tables and the ADRs. Write three resume bullets
for RaftKV, each under 30 words, using only numbers that appear in the results files.
Then list the five toughest interview questions about it with short model answers.
```
