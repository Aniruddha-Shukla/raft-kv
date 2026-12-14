# RaftKV build log

One entry per session or phase: date, what changed, how it was verified (commands and
results), open issues, and three interview-style questions about the phase.

---

## 2026-12-14: Phase 0, project setup

**What changed**
- Gradle 9.9.4 wrapper (Kotlin DSL), Java 25 toolchain (ADR 0001). Gradle itself was not
  installed; with the author's approval the official `gradle-9.9.4-bin.zip` was downloaded
  into a temporary folder (SHA-256 checked against services.gradle.org) and used once to
  generate the wrapper. Nothing was installed system-wide. The wrapper pins the
  distribution's SHA-256.
- Dependencies, versions checked on Maven Central the same day: JUnit 6.1.3 (BOM),
  AssertJ 3.27.7, ArchUnit 1.5.1, Jackson 3.3.1 (`tools.jackson`), Spotless 8.12.0 with
  google-java-format 2.0.0.
- Package skeleton `core`, `kv`, `sim`, `check`, `storage`, `net`, `bench`, each with a
  `package-info.java` saying what goes there.
- `DeterminismRulesTest` (ArchUnit): `core`, `kv`, `sim` and `check` may not use `Thread`,
  `java.util.concurrent`, `System.currentTimeMillis/nanoTime`, any `java.time.*.now`,
  `java.time.Clock`, `Math.random`, `UUID.randomUUID`, `SecureRandom`, the no-argument
  `new Random()`, `HashMap`/`HashSet`, `Set.of`/`Map.of` (their iteration order is
  randomized per JVM run), or the hash-based `Collectors`.
- `DeterminismRulesSelfTest`: runs every rule against deliberately bad example classes in
  the test tree and asserts each rule fires. A rule that can never fail proves nothing.
- GitHub Actions workflow `.github/workflows/build.yml` runs `./gradlew build` on Temurin 25.
- ADR 0000 (template), ADR 0001 (Java and Gradle), this log, a short README.

**How it was verified**
- `./gradlew build`: BUILD SUCCESSFUL; 10 tests, 0 failures.
- Acceptance check 2: added `raftkv.core.SleepyProbe` calling `Thread.sleep(1)`;
  `./gradlew build` failed with `DeterminismRulesTest > NO_THREADS FAILED: Method
  <raftkv.core.SleepyProbe.nap()> calls method <java.lang.Thread.sleep(long)>`. Deleted the
  class; the build is green again.
- CI: runs once the GitHub repository exists (end of this session).

**Open issues**
- The packages are empty, and ArchUnit refuses rules that match no classes, so the rules
  use `allowEmptyShould(ALLOW_EMPTY_PACKAGES)`. Set it to `false` once every deterministic
  package has code (Phase 5, when `kv` gets its first class).
- In this sandbox, Gradle needs network access outside the command sandbox to download
  dependencies.

**Interview questions**
1. Why enforce determinism with an ArchUnit test instead of a rule in a code review?
2. `new Random(seed)` is allowed but `new Random()` and `Set.of(...)` are not. Why is each
   one a determinism problem?
3. What does the committed Gradle wrapper (with a pinned SHA-256) give a newcomer and CI
   that a globally installed Gradle does not?

---

## 2026-12-14: Phase 1, deterministic simulator

**What changed**
- `raftkv.sim`: `SimClock`, `SimRandom`, `Node`, `NodeFactory`, `Outgoing`,
  `NetworkConfig`, `SimNetwork`, `Simulator`, `StepListener`, `Trace`, and the toy
  `EchoNode` protocol (ping every 100 ms, answer with pong).
- ADR 0002 (deterministic simulation instead of threads in tests).

**Design in plain words**
- Time: the simulator keeps a priority queue of future events ordered by (time, sequence
  number). It takes the earliest one, jumps the clock to its time and handles it. Nothing
  else moves time, so idle periods cost nothing.
- Randomness: one `java.util.Random` built from the seed is the only source of randomness.
  Because the simulator is single-threaded, the draws always happen in the same order, so
  the whole run is a function of the seed.
- No threads: with threads, the operating system decides the order of events and the run
  cannot be replayed. The ArchUnit rule forbids them in `sim`.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 20 tests, 0 failures)
- Check 1: `SimulatorDeterminismTest.sameSeedGivesByteIdenticalTraceAcross100Seeds`: 100
  seeds, each run twice (5 echo nodes, 10% drop, 10% duplicate, 10% reorder, 1 to 20 ms
  delay, 10 random crash/restart pairs and a random partition and heal), SHA-256 of the
  two traces equal for every seed.
- Check 2: `differentSeedsGiveDifferentTraces`: 100 seeds give 100 distinct hashes.
- Check 3: `SimNetworkTest`: with drop probability 1.0 no `deliver` event appears and no
  node receives anything; with partition {0} | {1, 2} no delivery involves node 0 while 1
  and 2 keep talking, and after `heal()` node 0 receives pings and pongs again; messages
  in flight when a partition starts are dropped; duplication delivers more pings than
  were sent; a crashed node receives nothing and restarts as a fresh object; same-time
  events run in scheduling order.
- Check 4: `SimulatorPerformanceTest`: 10,000 simulated seconds of a 3-node echo cluster =
  4,200,000 steps in 770 ms of real time (asserted under 5,000 ms).

**Open issues**
- None for the simulator. The Raft-specific adapter comes in Phase 2.

**Interview questions**
1. Two events are due at the same simulated millisecond. How does the simulator decide
   which runs first, and why must that rule not depend on anything but the run itself?
2. Why does `SimRandom.chance(p)` draw a random number even when p is 0 or 1?
3. What kinds of bugs can this simulator never find, and what would you use to find them?

---

## 2026-12-14: Phase 2, leader election

**What changed**
- `raftkv.core`: `RaftNode` (follower, candidate and leader roles; `currentTerm`,
  `votedFor`; randomized election timeouts; heartbeats as empty AppendEntries),
  `RaftConfig`, `Role`, `LogEntry`, the message records (`RequestVote`,
  `RequestVoteReply`, `AppendEntries`, `AppendEntriesReply`), `Send`, `RandomSource`.
  Every rule cites the paper, for example `// Fig. 2, RequestVote receiver rule 2`.
- `raftkv.storage`: `Storage` (currentTerm and votedFor) and `MemoryStorage`. Durable state
  was needed already: the Phase 2 chaos test crashes servers, and a server that forgot its
  vote after a crash could vote twice in one term. Phase 4 adds the log, sync semantics and
  file storage.
- `raftkv.sim`: `RaftSimNode` (adapter from `RaftNode` to the simulator's `Node`, with a
  trace state of role, term, vote and leader), `RaftCluster` (servers whose storage
  survives crashes), `FaultInjector` (random crashes, restarts and partitions from the
  run's RNG; heals everything at a set time). `SimRandom` now implements `RandomSource`.
- `raftkv.check`: `SafetyChecker` (Election Safety after every step, remembering every
  term's leader, so it also catches a second leader elected after the first crashed) and
  `InvariantViolation`.
- ADR 0003 (timing values).

**Handlers and the rules they implement**
- `onTick`: Fig. 2 Followers rule 2 and Candidates rule 4: no leader heard from and no vote
  granted within the timeout, so start an election. Leaders send heartbeats every 50 ms.
- `startElection`: Fig. 2 Candidates rule 1: increment the term, vote for self, reset the
  timer, send RequestVote. The term and vote are persisted before any message leaves.
- `handleRequestVote`: receiver rules 1 and 2: reject an older term; grant at most one vote
  per term, and only to a candidate whose log is at least as up-to-date (section 5.4.1).
- `handleRequestVoteReply`: Candidates rule 2: a majority of votes makes a leader; votes are
  counted per server, so a duplicated reply cannot count twice.
- `onMessage`: All Servers rule 2: any message with a higher term turns the receiver into a
  follower of that term.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 35 tests, 0 failures)
- Check 1: `ElectionClusterTest.neverTwoLeadersInOneTermAcross1000FaultySeeds`: 1,000
  seeds (3 and 5 servers alternating), network with 5% drop, 2% duplicate, 2% reorder and
  1 to 20 ms delay, `FaultInjector.Settings.aggressive` (a crash or partition decision
  every 50 to 500 ms) for 8 s, then 2 s healed; Election Safety checked after every step.
  No violation; 7,015 terms had a leader in total, so elections really happened.
- Check 2: `healthyFiveNodeClusterElectsALeaderWithinTheBoundInEverySeed`: 1,000 seeds,
  every one elects a leader within the stated bound of 3,000 ms; slowest was 443 ms.
- Check 3: `crashedLeaderIsReplacedByALeaderWithAHigherTerm`: 100 seeds.
- Check 4: `isolatedServerNeverBecomesLeaderAndClusterSettlesAfterHeal`: 100 seeds; the
  isolated server's term rose by at least 5 in 3 s without it ever becoming leader, the
  majority kept its leader, and after heal all 5 servers followed one leader in one term.
- `SafetyCheckerTest`: the Election Safety check throws on two leaders in one term, also
  when the first one is gone before the second is elected.
- `RaftNodeElectionTest`: 9 handler-level unit tests (one vote per term, older terms
  rejected, higher terms adopted, votes counted once per server, vote survives restart).

**Open issues**
- No seed failed, so there was no regression seed to keep in this phase.
- A server partitioned alone raises its term and disrupts the leader when it returns (no
  Pre-Vote). It is safe; the paper's section 9.6 Pre-Vote extension would avoid it. Not
  planned.

**Interview questions**
1. Why are election timeouts randomized, and what goes wrong if every server uses 200 ms?
2. Why must `votedFor` be saved before the RequestVoteReply is sent?
3. A server was partitioned alone for a minute. What is its term when it comes back, and
   what happens to the current leader?

---

## 2026-12-14: Phase 3, log replication

**What changed**
- `raftkv.core`: `RaftLog` (1-based log; reports the lowest index changed since the checker
  last looked), `RaftNode` now replicates: AppendEntries with the `prevLogIndex`/`prevLogTerm`
  check, conflict truncation, `nextIndex`/`matchIndex`, the current-term commit rule,
  `commitIndex`/`lastApplied` and applying to a `StateMachine`; `propose()` for client
  commands (followers return a leader hint). New types: `Output`, `Applied`,
  `ProposeResult`, `StateMachine`, `Mutation`. `AppendEntriesReply` carries `matchIndex`,
  `conflictTerm` and `conflictIndex`.
- `raftkv.storage`: `Storage` gains `loadLog`, `appendLog`, `truncateLog`.
- `raftkv.sim`: `CounterStateMachine`, `ApplyListener`; `RaftCluster` keeps each server's
  applied history, offers commands to leaders, and can switch on mutations.
- `raftkv.check`: `SafetyChecker` checks all five properties of Figure 3 after every step:
  Election Safety; Leader Append-Only (a leader of the same term before and after the step
  changed nothing at or below its old last index); Log Matching (by induction: every log
  holding entry (index, term) must agree on its command and on the previous entry's term);
  Leader Completeness (a new leader holds every entry committed in earlier terms, and a
  newly committed entry is in every leader of a higher term); State Machine Safety (no two
  servers apply or commit different entries at one index).
- ADR 0004 (commit rule, Figure 8 test, no no-op) and ADR 0005 (conflict rollback and
  optimistic `nextIndex`).

**The Figure 8 problem, in short.** An entry from an earlier term can sit on a majority and
still be overwritten: S1 (term 2) copies index 2 to S2 and crashes; S5 wins term 3 and
writes a different index 2; S1 returns, wins term 4 and copies its index 2 to S3. Now
three servers hold it, but S5 can still win term 5 (its last term 3 beats their 2) and
overwrite index 2 everywhere. So a leader counts replicas only for entries of its own term.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 50 tests, 0 failures)
- Check 1: `ReplicationChaosTest.invariantsHoldAndEveryServerAppliesTheSameEntriesAcross1000Seeds`:
  1,000 seeds (3 and 5 servers), 5% drop, 2% duplicate, 2% reorder, swarm profiles (per
  seed: a command every 10 ms up to 30/100/400/1,500 ms; crash and partition probabilities
  0.1/0.3/0.5; downtime up to 0.3/1/3 s) for 8 s of faults. All five invariants held at
  every step; 135,356 entries committed in total.
- Check 2: in the same test, after the faults: every server's applied history equals the
  leader's whole log, in order, for every seed.
- Check 3: `Figure8Test` (3 tests): states (a) to (e) by hand; the term-2 entry is not
  committed in (c); S5 legally overwrites it in (d); committing a term-4 entry in (e)
  commits index 2 and makes S5 unelectable.
- Check 4 (mutation): `checkerCatchesCommittingEntriesFromEarlierTerms`: with
  `COMMIT_ENTRIES_FROM_PREVIOUS_TERMS` on, the checker failed **1 of the 1,000 seeds**:
  seed 298, `Leader Completeness violated: leader 2 of term 25 lacks committed entry
  LogEntry[term=19, index=21, command=cmd-26] (t=5981)`. Replaying seed 298 with tracing
  on gives the identical failure. The trace's node states show the Figure 8 pattern:
  - t=5702 `partition [0, 4] | [1, 2, 3]`; node 4 is leader of term 23 (since t=5666) with
    entries 21 and 22 from term 19, which nodes 1 and 0 also store;
  - t=5791 node 4 (term 23) moves commitIndex to 22: the mutated rule counts the term-19
    entries on nodes 4, 1 and 0;
  - nodes 2 and 3 hold different entries 21 and 22 from term 21 (node 3 was leader of
    term 21);
  - t=5981 node 2 (last log term 21 > 19) wins term 25 with votes from nodes 1 and 3, and
    the checker reports that the new leader lacks committed entry 21.
  With the unmutated rule the same seed passes.
- `RaftNodeReplicationTest`: 9 handler-level tests (receiver rules 1 to 5, conflict hints,
  duplicates do not truncate, leader commit and retry from the conflict index).

**Failing seed found and fixed:** seed 606 failed the convergence check: the final command
of the run went to the term-4 leader, which then lost its leadership on the still-lossy
network before replicating it. The new term-5 leader held term-4 entries it may not commit
without an entry of its own term, and no more commands came. Not a Raft bug: the test sent
a single command. It now retries every 500 ms like a real client;
`seed606RegressionNewLeaderNeedsACommandOfItsOwnTermToCommit` keeps the seed.

**Open issues**
- The mutation is caught in 1 of 1,000 seeds only: the Figure 8 window needs a specific
  sequence. Enough for the acceptance check; Phase 6's chaos runner runs it over more seeds.

**Interview questions**
1. Walk through Figure 8. Why is "stored on a majority" not enough to commit?
2. Why does a follower set `commitIndex = min(leaderCommit, prevLogIndex + entries)`
   instead of `min(leaderCommit, its last index)`?
3. Your Log Matching check does not compare whole logs. Why is checking (command, previous
   term) per (index, term) enough?

---

## 2026-12-14: Phase 4, persistence and crash recovery

**What changed**
- `raftkv.storage`: `Storage` gains `sync()`; writes are not durable until it returns.
  `MemoryStorage` became `SimStorage`: pending writes, `sync()` makes them durable,
  `crash()` loses them, `crashDuringNextSync()` simulates power loss while persisting.
  `FileStorage`: append-only file of `[length][CRC32][payload]` records with fsync on
  `sync()`; recovery cuts a torn last record and refuses to start on mid-file corruption
  (`StorageCorruptedException`).
- `raftkv.core.RaftNode`: every input ends in `finish()`, which calls `storage.sync()`
  before returning the output, so nothing is sent before it is durable. New mutation
  `SKIP_PERSISTING_VOTED_FOR`.
- `raftkv.sim`: `RaftCluster` uses `SimStorage` and calls `crash()` on it when a server is
  rebuilt after a crash; `FaultInjector` counts crashes and partitions.
- ADR 0006 (storage format and fsync policy).

**Why votedFor must be durable.** A vote is a promise: "in term T, I back only candidate
C". If server V votes for A, crashes and comes back with the vote forgotten, it can vote for
B in the same term. A and B can then both reach a majority (A with V's first vote, B with
V's second), and two leaders in one term can overwrite each other's committed entries.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 64 tests, 0 failures)
- Check 1: `CrashRecoveryTest.invariantsHoldWithFrequentCrashesAndRestartsAcross1000Seeds`:
  1,000 seeds, crash-heavy profile (a decision every 20 to 200 ms, 60% of them a crash,
  downtime 10 to 300 ms; 10% partitions), 5% drop, 2% duplicate, 2% reorder. 43,158
  crashes injected in total; all five invariants held at every step; every seed converged
  afterwards with no unsynced writes left in any storage.
- Check 2 (mutation): `forgettingVotedForProducesTwoLeadersInOneTerm`: with
  `SKIP_PERSISTING_VOTED_FOR`, **54 of 1,000 seeds** failed Election Safety. First: seed 5,
  `Election Safety violated: servers 0 and 2 were both leader in term 1 (t=717)`. Its trace:
  - t=180 node 2 crashes; t=251 node 0 becomes candidate in term 1;
  - t=263 node 1 grants node 0 its vote (term 1); t=266 node 0 becomes LEADER of term 1;
  - t=288 node 1 crashes; t=519 node 1 restarts with `term 1, votedFor None` (the vote was
    never written);
  - t=695 node 2 (restarted at 443) becomes candidate in term 1; node 0 refuses it, but at
    t=712 node 1 grants it a second vote in term 1;
  - t=717 node 2 becomes LEADER of term 1: two leaders in one term.
  The replay with tracing on fails identically.
- Check 3: `FileStorageTest` (7 tests): exact read-back after restart (including a
  truncation record and non-ASCII commands); `null` vote; unsynced writes absent after
  reopen; a truncated last record is cut (earlier records intact, new appends work after
  the cut); half a header is cut; a flipped byte in the last record is detected and cut; a
  flipped byte in the first record refuses to start with "checksum mismatch in the record at
  byte 0".
- Persist-before-reply tests in `CrashRecoveryTest`: a crash during the sync of a vote
  sends no reply and leaves no vote (so voting again is safe); a crash right after the
  vote is synced keeps the promise; the same two cases for acknowledged entries; every input
  leaves no unsynced writes.

**Open issues**
- `FileStorage` is tested directly here; real nodes use it from Phase 8.
- Known limit of the format (ADR 0006): a corrupt length field in a middle record looks like
  a torn tail.

**Interview questions**
1. Why must `votedFor` be persisted, and what exactly goes wrong without it? (Seed 5.)
2. Why is fsync done once per handled message and not after every write? What would
   "fsync every 10 ms in the background" break?
3. How does recovery tell a torn last write from real corruption, and why treat them
   differently?

## 2026-12-14: Phase 5, key-value service and clients

**What changed**
- `raftkv.kv`: `Op`, `KvCommand(clientId, sequence, op, key, value)`, `KvCodec` (JSON with
  Jackson), `KvStateMachine` (get, put, delete, append; per-client sessions with the last
  sequence and result, ADR 0007), `ClientRequest`, `ClientReply` (ok, value, leader hint),
  `Envelope`, `KvServer` (a `RaftNode` plus the client protocol; every request, reads too,
  goes through the log, ADR 0008), `History` (every operation's invoke and return, with a
  total order of events for the Phase 6 checker).
- `raftkv.sim`: `RaftHost` (what the safety checker needs from a simulated server, so it
  checks plain Raft and KV clusters alike), `KvSimNode`, `SimKvClient` (one request
  outstanding; follows leader hints; times out and retries the same sequence on the next
  server; writes `invoke` and `return` events into the trace), `KvCluster`.
- `SafetyChecker.attachTo(KvCluster)`.
- `DeterminismRulesTest`: empty packages are no longer allowed, now that every package has
  classes.
- ADR 0007 (client sessions and duplicate detection), ADR 0008 (reads through the log,
  ReadIndex as a later option).

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 73 tests, 0 failures)
- Check 1: `KvClusterTest.anAppendIsNeverAppliedTwiceDespiteDuplicationRetriesAndCrashes`:
  300 seeds, 3 servers and 3 clients appending to one key, 10% loss, 20% duplication, 5%
  reordering, aggressive crashes and partitions for 8 s. In every seed the final value has
  no repeated token and contains every append that returned OK. Totals: 39,540 appends
  completed, 31,178 client retries, 16,931 duplicate entries skipped by the leader's state
  machine. All Raft invariants held at every step.
- Mutation: the same check with duplicate detection off finds a double append in seed 1.
- `KvStateMachineTest` (5): the operations; a retry returns the saved result and is not
  applied again (a retried `get` returns what it saw the first time); an older sequence is
  ignored; sessions are per client; without detection a retry applies twice.
- Check 2: `clientsMakeProgressWheneverAMajorityIsConnected`: 100 seeds, 5 servers and 3
  clients; with {3, 4} cut off every client completes operations within 5 s; then with two
  servers crashed (including the leader) every client completes operations within 5 s.
- Check 3: `theHistoryIsWrittenToTheTrace`: the number of `invoke` and `return` lines in the
  trace equals the history's operations and completions.

**Open issues**
- Sessions never expire (ADR 0007); fine for a fixed set of clients.
- Reads cost a log entry (ADR 0008); ReadIndex is the later optimization.

**Interview questions**
1. What goes wrong without client sequence numbers? Give a concrete schedule where an append
   is applied twice, and one where a retried put overwrites a newer put.
2. Why must duplicate detection live in the replicated state machine and not in the leader's
   memory?
3. Why is a read through the log linearizable, and why is a local read on the leader not?

## 2026-12-14: Phase 6, linearizability checker and chaos testing

**What changed**
- `raftkv.check.LinearizabilityChecker`: Wing and Gong search with Lowe-style memoization of
  (linearized set, value), per key, operations that never returned placed at the end, a
  search budget that reports `GAVE_UP` (a failure, never a pass). ADR 0009 walks through it
  with a four-operation example.
- `raftkv.check.ChaosRun`: one deterministic seed. Swarm scenario from the seed (3 or 5
  servers; 2 to 5 clients; one hot key or three keys; delay up to 5, 20 or 50 ms; loss 0, 2 or
  10%; duplication 0, 2 or 10%; reordering 0, 2 or 5%; crash and partition rates 0.1 to 0.5;
  downtime up to 0.3, 1 or 3 s; client retry after 100, 300 or 1000 ms); faults for 8 s, then
  heal and restart all; stop at 12 s; invariants after every step, history at the end.
- `raftkv.chaos.ChaosMain` and `./gradlew simulate` (`-Pseeds=N`, `-Pseed=S -Ptrace`,
  `-Pmutation=NAME`, `-Pfirst`, `-Pthreads`, `-Pout`). The only code with threads and a wall
  clock, in its own package outside the deterministic ones (ADR 0009). Prints the first failing
  seed and its replay command; writes a JSON summary.
- New mutation `SERVE_READS_LOCALLY` (a leader answers GET from its own state);
  `KvCluster.Bugs.named(...)` maps the command-line names `no-dedup`, `local-reads`,
  `commit-old-terms`, `forget-vote`.
- CI also runs 500 chaos seeds.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 93 tests, 0 failures)
- `LinearizabilityCheckerTest` (16): sequential and concurrent histories, the ADR example
  both ways, stale reads, reads that see a write and then stop seeing it, pending writes that
  may or may not have happened (but cannot be seen early or undone), double appends, keys
  checked separately, the budget, and 300 generated histories from a correct map (all pass)
  each with one read corrupted (all fail).
- Check 1, **10,000 seeds** (`./gradlew simulate -Pseeds=10000 -Pout=bench/results/chaos-10000.json`):
  **0 failures** (zero invariant violations, zero linearizability violations, no exceptions,
  checker never gave up). 66.4 s wall clock on 8 threads (Apple M1, 8 cores, Java 25.0.1).
  3,260,128 operations invoked, 3,235,389 returned; 97,934 crashes and 107,329 partitions
  injected; 1,176,378 client retries; 120,841,321 simulator steps.
- Check 3, checker cost: largest history 3,762 operations (seed 3185; 3,761 on one key),
  checked in 8.33 ms. Slowest check: seed 22, 1,408 operations, 97.86 ms (26,757 search
  steps). Times are wall clock while 8 seeds run at once, so they are noisy upper bounds.
- Check 2, mutations (1,000 seeds each, results in `bench/results/mutation-*.json`):

  | mutation | seeds caught | how | first seed |
  |---|---|---|---|
  | `local-reads` | 221 / 1000 | not linearizable | 1 |
  | `no-dedup` | 817 / 1000 | not linearizable | 1 |
  | `commit-old-terms` | 2 / 1000 | Leader Completeness | 417 |
  | `forget-vote` | 12 / 1000 | Election Safety | 124 |

  `ChaosRunTest` checks that both KV mutations are caught and that the first failing seed
  replays to the same failure message and the same trace hash.
- `local-reads`, seed 1 (from the replayed trace): client c101's PUT on k0 returned at
  t=642. Its next operation, a GET invoked at t=655, kept timing out through crashes and
  partitions. At t=8176 it reached node 1, which had restarted at t=7885 and just become
  leader of term 5: 11 entries in its log, but commitIndex 0 and nothing applied, because a
  new leader only learns what is committed once an entry of its own term commits (ADR 0004).
  With the bug it answered from its empty state: "absent". No order of operations explains
  a read that misses the client's own completed write.
- `no-dedup`, seed 1: a GET returned `"c100.8,c100.9,c100.9,"`: append `c100.9,` was retried
  and both copies were applied.

**Open issues**
- The checker is exponential in the worst case (ADR 0009); fine for at most 5 overlapping
  operations. Failure messages give the deepest point of the search, not a minimal
  counterexample; the trace is the real explanation.

**Interview questions**
1. What does linearizable mean, in one sentence? How is it different from serializable?
2. Walk through how the checker decides a four-operation history. Why does memoizing
   (linearized set, value) keep it fast, and why can each key be checked on its own?
3. A new leader answers a read from its own state machine. Describe exactly how that returns
   a stale value even though it really is the leader (seed 1).

## 2026-12-14: Phase 7, snapshots and log compaction

**What changed**
- `raftkv.core`: `Snapshot(lastIncludedIndex, lastIncludedTerm, data)`; messages
  `InstallSnapshot` (whole snapshot, no chunks) and `InstallSnapshotReply(term, matchIndex)`;
  `StateMachine.takeSnapshot()` / `restoreSnapshot()`; `RaftConfig.snapshotEveryEntries`
  (0 = never; `withSnapshotEvery`).
- `RaftLog` has a base (snapshot index and term); `compactUpTo`; reading a compacted entry
  throws.
- `RaftNode`: starts from the stored snapshot; takes a snapshot every K applied entries; the
  leader sends its snapshot when a follower's nextIndex is inside it; follower rules of Figure
  13 (reject older term, ignore what is already committed, keep a matching suffix or discard
  the log, restore the state machine); AppendEntries that start inside the snapshot are
  checked from its end.
- `Storage.loadSnapshot/saveSnapshot`. `SimStorage`: one more pending write. `FileStorage`:
  a snapshot rewrites the file (snapshot record, term and vote, remaining entries) via a temp
  file, force, atomic rename, directory force where allowed; leftover temp files are deleted
  on open (ADR 0010).
- `KvStateMachine` snapshots the data and the session table (JSON, sorted keys); new
  mutation `snapshot-without-sessions`.
- `SafetyChecker`: entries inside a snapshot count as present once the snapshot's last entry
  is checked against the committed one (and a snapshot must not pass the commit index).
- `ChaosRun` draws K from {never, 3, 10, 50} per seed (drawn last, so the other draws are as
  in Phase 6) and counts snapshots taken and installed over a run (`SnapshotWatcher`).
- ADR 0010.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 113 tests, 0 failures)
- Check 1, **10,000 chaos seeds with snapshots** (`./gradlew simulate -Pseeds=10000`,
  `bench/results/chaos-10000.json`, which now holds this run): **0 failures**. 58.4 s on 8
  threads (Apple M1). 7,491 seeds had snapshots on: 1,263,322 snapshots taken, 119,235
  installed through InstallSnapshot. 3,268,212 operations invoked, 3,243,539 returned; 97,848
  crashes, 106,928 partitions, 1,174,029 client retries. Largest history 3,789 operations
  (seed 2620), checked in 4.99 ms. Longest log in a seed with snapshots: 74 entries (seed
  4809, K = 50).
- Check 2: `SnapshotClusterTest.aFollowerCutOffForALongTimeCatchesUpThroughInstallSnapshot`:
  20 seeds, 3 servers, K = 10; one follower cut off for 5 s while clients write; the leader's
  snapshot index passes the follower's last index; after healing, the follower installs a
  snapshot (33 installs over the 20 seeds) and reaches the leader's applied index with the
  same data.
- Check 3, the bound: a server's log holds at most K - 1 applied entries plus the entries not
  yet applied (ADR 0010). `logsStayUnderTwiceKInALongRunWithFaults`: 120 simulated seconds,
  3 servers, 4 clients, crashes and partitions for 115 s, K = 100: the longest log (memory or
  storage, any server, any step) was **103 entries**, under the stated bound of 2K = 200.
  The same run without snapshots reached 6,284 entries.
- Restart from snapshot plus log: `InstallSnapshotTest` (SimStorage; restored count, not
  replayed) and `aServerOnFileStorageRestartsFromItsSnapshotAndRemainingLog` (one-server
  cluster on FileStorage, 434 appends, K = 100: restarts with lastApplied 400 and log up to
  434; after a new entry commits, every key holds exactly the expected appends; the file never
  exceeded 11,164 bytes).
- `InstallSnapshotTest` (9 unit tests): compaction base, snapshot every K with storage
  compacted, restart, conflicting snapshot discards the log, matching snapshot keeps the
  suffix, already-committed snapshot ignored, older term rejected, AppendEntries starting
  inside the snapshot, leader sends its snapshot for compacted entries.
- `FileStorageTest` (12): + snapshot survives restart with the later entries; truncate then
  snapshot leaves an empty log; 1,000 appends with a snapshot every 100 keep the file under
  6,000 bytes; a leftover temp file is ignored and deleted; a torn write after a snapshot is
  still cut.
- `KvStateMachineTest`: a snapshot carries data and sessions (a retry after restore is not
  applied); without sessions the retry applies twice.
- Mutations, 1,000 seeds each with the Phase 7 scenarios (`bench/results/mutation-*.json`):

  | mutation | seeds caught | how | first seed |
  |---|---|---|---|
  | `no-dedup` | 823 / 1000 | not linearizable | 1 |
  | `local-reads` | 213 / 1000 | not linearizable | 2 |
  | `snapshot-without-sessions` | 71 / 1000 | not linearizable | 10 |
  | `forget-vote` | 14 / 1000 | Election Safety | 124 |
  | `commit-old-terms` | 2 / 1000 | Leader Completeness | 417 |

- `snapshot-without-sessions`, seed 10 (3 servers, 4 clients, one key, retry after 100 ms,
  snapshot every 3 entries), from the replayed trace: client c100 invoked `append "c100.6,"`
  at t=4894 and kept retrying until it returned at t=8287, so the command reached the log
  three times (indexes 29, 37 and 39). The first copy was applied at index 29. Node 1
  installed a snapshot at t=7224 whose session table was empty (the mutation), so it no
  longer knew c100's request 6 was done. A DELETE emptied k0 (returned t=8284); then node 1
  applied the copy at index 37 as new. At t=8677 it answered a GET with
  `"c100.6,c103.6,..."`: one append took effect twice, before and after the DELETE.

**Why the session table must be inside the snapshot:** the session table is part of the
state that decides what `apply` does. Leave it out and a restored server forgets which
requests it executed, so a retry that sits in the log after the snapshot is executed again
(seed 10 above).

**Open issues**
- Snapshots go in one message and are taken synchronously; large states would need chunks
  (Figure 13's offset and done) and a byte-size trigger (ADR 0010).
- A cut-off server's rising term still disrupts the leader when it returns (no PreVote);
  safe, but causes one extra election.

**Interview questions**
1. Why must the client session table be part of the snapshot? Walk through seed 10.
2. A follower receives InstallSnapshot whose last entry matches an entry in its log. What does
   it keep, and why is discarding everything wrong there?
3. How does FileStorage make "new snapshot plus remaining log" atomic, and what happens if the
   power fails halfway through the rewrite?
