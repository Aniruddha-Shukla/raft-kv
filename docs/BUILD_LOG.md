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


## 2026-12-14: Phase 8, real network runtime and benchmarks

**What changed**
- `raftkv.net`: the same `KvServer`/`RaftNode` as real processes (ADR 0011).
  - `Frames` (4-byte length + payload, 64 MiB limit) and `WireCodec` (type-tagged JSON; only
    eleven known types accepted; `warmUp()` at start-up).
  - `NodeRuntime`: one event-loop thread owns all Raft state and storage; reader threads queue
    decoded frames; one `PeerLink` writer thread per peer with drop-and-reconnect (10 ms
    doubling to a 50 ms cap), plus a watcher thread per connection that reconnects as soon as
    the peer closes it. Group commit through `GroupCommitStorage`: the loop handles every
    waiting input (up to 256), syncs once, and only then sends what the batch produced. The
    node's clock starts when the loop starts. Log lines, with wall-clock timestamps, for role
    and term changes, snapshots, lost connections and any loop turn over 100 ms.
  - `NodeMain` (options or `RAFTKV_*` environment variables), `ClusterConfig`
    (`0=host:port,...`), `KvClient` (blocking client: leader hints, timeouts, same sequence on
    retry; counts redirects, timeouts and connection errors), `Cli` (put/get/append/delete/
    status/demo), `StatusRequest`/`StatusReply` (not part of Raft).
- `raftkv.bench`: `LocalCluster` (node JVMs on localhost, SIGKILL), `LoadBench` (HdrHistogram;
  each configuration 3 times on a fresh cluster, the median-throughput run reported, all runs
  kept), `FailoverBench` (stall and terms per kill), `ClusterCheck` (acceptance check 1 with
  real processes), `ResultsTables` (README tables from `bench/results/*.json`),
  `Results.SleepWatch` (refuses a run during which the machine slept) and an fsync probe.
- Gradle: `application` plugin (`installDist`), tasks `bench`, `failover`, `clusterCheck`,
  `resultsTables`; `scripts/run-benchmarks.sh` runs them all (11 min 15 s here).
- `Dockerfile` (multi-stage, JRE runtime, non-root user), `.dockerignore`, `docker-compose.yml`
  (3 nodes with their own volumes, ports on 127.0.0.1 only, and a demo client).
- New dependency: `org.hdrhistogram:HdrHistogram:2.2.2`, for the load benchmark's latency
  percentiles (planned for Phase 8 in CLAUDE.md): exact percentiles over every request
  without storing every sample.
- README: Quick start (Docker and Gradle) and a generated Results section. CLAUDE.md: layout
  and commands. ADR 0011.

**Bugs found and fixed on the way (the failover benchmark found most of them)**
1. **Restarted nodes always started an election (runtime bug).** The node's clock started when
   the `NodeRuntime` object was built, but the Raft code's first election deadline (150-300 ms
   after time 0) was only checked once the event loop ran, after the JSON warm-up and the replay
   of the log file. Every restarted node's first log line was `CANDIDATE` (at t = 719 ms and
   t = 2,991 ms in two of them): it campaigned on its first tick, before any leader could reach
   it, and its higher term forced the leader to step down. In the first diagnostic failover run
   the term reached 57 after 15 kills. Fix: time 0 is when the event loop starts. After the fix,
   every restarted node's first line is `FOLLOWER` at t = 1-3 ms, and 0 of 6 restarts caused an
   election in a short check at either reconnect cap.
2. **Peer reconnect pause up to 1 s (runtime, design).** A restarted follower must hear a
   heartbeat within 150-300 ms, so the leader's reconnect pause must stay below that. Cap now
   50 ms (`--reconnect-max-ms`). In the final runs, 11 of 25 restarts were followed by an
   election with the old 1 s cap and 1 of 25 with 50 ms (Results below).
3. **First sends took about 600 ms (runtime).** The "slow batch" log showed each node's first
   batch of sends taking 563-663 ms: Jackson building its serializers on first use, on all three
   nodes during the first election. `WireCodec.warmUp()` now runs at start-up, before the clock.
4. **Catch-up check chased a moving target (harness bug).** `awaitCaughtUp` compared every node's
   `lastApplied` with the leader's *current* commit index while a client kept writing. The
   diagnostic showed a healthy cluster (all in term 57, leader 1) with node 0 at 12,077 applied
   and the leader at 12,078 committed. Fix: read the target once, then wait for it.
5. **A failed benchmark never exited (harness bug).** The writer thread was not a daemon, so
   after `main` threw, the JVM kept retrying writes against a stopped cluster; the benchmark
   script hung for over 10 minutes. Fix: daemon thread.
6. **Rare latency spikes of 1-4 s (investigated; the evidence points to this laptop, not RaftKV).** One
   diagnostic 30 s load run had a max of 4,143.1 ms and 41 client timeouts. Wall-clock
   timestamps were added to the nodes' "slow batch" lines and to client lines for any request
   over 500 ms. They showed all three node JVMs stalling *together* at the same instant (handling
   749 ms, sending 588 ms, sync 248 ms in a single loop turn, on different nodes), followed by
   elections in terms 2-6. Each node is its own JVM, so a garbage-collection pause or a slow code
   path in one node cannot freeze the other two in the same second; a stall of the whole machine
   can. At the time macOS had 6.5 GB of its 8 GB swap in use. Independently, the disk
   occasionally took 100-313 ms for one sync. Snapshots were ruled out: in two runs each with
   and without snapshots there was no spike at snapshot time. Changes that came out of this:
   timestamps in the logs (kept, useful), `-Psnapshot-every` on the load benchmark, and every
   load configuration now runs 3 times on a fresh cluster. The README reports the run with the
   median throughput, and every run (with its latencies) is kept in the results file, so a run
   hit by a machine stall is visible but does not decide the headline number.
7. **Vote requests lost on links to restarted peers (runtime bug).** In the failover run with
   the earlier fixes in place, 16 of 25 failovers needed two or more election terms; their median
   stall was 442.44 ms against 233.11 ms for the 9 that took one. The node logs (with the new
   timestamps) showed one cause. A follower's `PeerLink` to another follower is idle between
   elections, so when that peer was killed and restarted, the link still held a socket to the
   dead process. The first write into such a socket succeeds (the kernel takes the bytes, and the
   peer's kernel answers with a reset), so a candidate's vote request could be lost; only the next
   write failed with "Broken pipe". Example: node 2 was restarted at about 17:48:03.1.
   At 17:48:04.886, in the next election, node 0's link to node 2 failed with "Broken pipe": it
   had still been connected to node 2's previous process, so what node 0 had sent node 2 in that
   election was lost. That failover took terms 18, 19 and 20 (the two candidates had also timed
   out about 11 ms apart, a genuine split vote, so not every extra term is this bug). Fix: each
   connection has a watcher thread that blocks reading the socket (the peer never sends on it), sees the end of the stream as soon as
   the peer's process dies, and makes the link reconnect at once. Regression test:
   `PeerLinkTest` (fails with "Accept timed out" when the watcher is switched off, passes with
   it). Not a safety bug (Raft copes with lost messages; the simulator drops them all the time),
   but it slowed failover.
8. **A benchmark suite ran on a sleeping laptop (harness gap).** One suite run took about four
   hours instead of twenty minutes: the Mac's lid was closed on battery, and `pmset -g log` shows
   it alternating between sleep and maintenance wakes from about 18:00 to 21:43. Every run in
   that window (5-node load, single-client load, the group-commit-off runs) came from a
   throttled, half-asleep machine, so the whole suite was thrown away and rerun. To make this
   impossible to miss again, `Results.SleepWatch` wakes every 100 ms and keeps the longest
   wall-clock gap between wake-ups. A load or failover run with a gap over 10 s is refused
   (the benchmark fails instead of writing a results file), and every results file records
   `longest_benchmark_pause_ms`. The suite now runs under `caffeinate -i -m`, which stops idle
   sleep (but not a closed lid).

**Results** (final suite: `caffeinate -i -m ./scripts/run-benchmarks.sh`, 11 min 15 s; Apple
M1, 8 cores, macOS 27.2.1, Java 25.0.1; every node and client on one machine over localhost;
each load configuration 3 runs on a fresh cluster, the run with the median throughput
reported, all runs in the files):

| Configuration | Runs (ops/s) | Reported: ops/s | p50 | p99 | p99.9 | max (ms) | Errors |
|---|---|---:|---:|---:|---:|---:|---:|
| 3 nodes, 16 clients | 495, 481, 470 | 481 | 33.25 | 58.14 | 76.74 | 79.49 | 0 |
| 5 nodes, 16 clients | 355, 361, 374 | 361 | 44.42 | 74.18 | 97.66 | 107.84 | 0 |
| 3 nodes, 1 client | 98, 98, 88 | 98 | 10.17 | 16.34 | 26.8 | 54.34 | 0 |
| 3 nodes, 16 clients, group commit off | 95, 94, 93 | 94 | 158.21 | 283.39 | 305.41 | 311.3 | 0 |

- Group commit: 481 against 94 ops/s on the same cluster and load (5.1 times), p50 33.25
  against 158.21 ms. One `FileChannel.force` took a median of 3.85-3.88 ms on this disk during
  these runs (`median_fsync_ms_on_this_disk`), about the same as `fcntl(F_FULLFSYNC)` (3.899
  ms, measured separately) and far above a plain `fsync()` (0.031 ms).
- One client: 98 ops/s at p50 10.17 ms, which is about two disk syncs in series per write
  (leader, then a follower) plus the network and the event loop.
- Spikes: the 5-node run 1 had a max of 998.91 ms; the benchmark process itself paused for
  368 ms in that run, against 106-114 ms in the runs without a spike. That supports a
  machine stall but does not account for the whole second.

Failover (25 SIGKILLs of the leader per run, one client writing back to back):

| Peer reconnect cap | Median stall | p95 | min | max | Failovers needing 2+ terms | Restarts followed by an election |
|---:|---:|---:|---:|---:|---:|---:|
| 50 ms | 224.9 ms | 300.7 | 173.0 | 312.0 | 0 of 25 | 1 of 25 |
| 1000 ms | 242.5 ms | 303.7 | 174.7 | 471.1 | 1 of 25 | 11 of 25 |

- Before bug 7 was fixed, the 50 ms run had a median stall of 420.0 ms (p95 701.0) with 16 of
  25 failovers needing 2+ terms; after the fix, 224.9 ms (p95 300.7) and 0 of 25.
- The reconnect cap: with 1 s, 11 of 25 restarted nodes were followed by an election. The node
  logs show the mechanism: the leader's link to the restarted node is still backing off, the
  node hears nothing for its 150-300 ms timeout, campaigns (node 2's third start campaigned in
  terms 15, 16 and 17 before it heard from a leader), cannot win with a log that is behind,
  but its higher term makes the leader step down. With 50 ms: 1 of 25.
- The one election after a restart at 50 ms is unexplained: that run's node logs were deleted
  by the next run (`LocalCluster` clears `run/failover/` at start). A diagnostic rerun with the
  same code (25 kills, written to a scratch file, not reported above) had 0 of 25 restarts
  followed by an election and one failover that took two terms (561.1 ms); its logs show
  both followers becoming candidates in term 20, a genuine split vote, with no lost
  connection.

Crash check (`./gradlew clusterCheck`, `bench/results/cluster-check.json`): every step passed.
One node killed at a time (each follower in turn, then the leader) with writes continuing;
with two of three down, no write was acknowledged within 3 s; after restarting both, all nodes
caught up (applied 3,600, snapshot 3,501); after killing all three at once and restarting,
every one of the 1,700 acknowledged keys read back with its value.

**How it was verified** (`./gradlew build`: BUILD SUCCESSFUL, 121 tests, 0 failures; spotless
and the ArchUnit determinism rules pass)
- New tests: `WireCodecTest` (5: every message type round-trips; unknown types and absurd
  frame lengths are refused; cluster config parsing), `NodeRuntimeTest` (2: a 3-node TCP
  cluster in one JVM survives losing and restarting its leader; with 2 of 3 down a write is
  refused as Unavailable, and after restarts the cluster recovers), `PeerLinkTest` (1, bug 7).
- Acceptance check 1 (one node killed, cluster keeps serving; restarted node catches up from
  its own disk; majority loss means no acknowledgements; nothing acknowledged is lost after
  killing everything): `./gradlew clusterCheck`, all six steps passed (above).
- Acceptance check 2 (benchmarks with measured numbers): `bench/results/load-*.json`,
  `failover.json`, `failover-reconnect-1000ms.json`, every number in the README generated by
  `./gradlew resultsTables -Pwrite` from those files.
- Acceptance check 3 (Docker Compose, one command): `docker compose build` (image 499 MB,
  JRE base, non-root user), `docker compose up -d`: three nodes and the demo client running,
  node 2 leader in term 1. `docker compose kill node2`: the client's next write was served by
  node 0 with one retry and writes continued; `docker compose start node2`: it caught up
  (all three at index 62). `put greeting hello` then `get greeting` returned `hello`. Killing
  the leader node 0: status showed `node 0: down`, node 1 leader in term 4, the client kept
  writing; after `start node0` all three were at index 114. `docker compose down -v` removed
  everything. Found on the way: `docker compose run` starts the client's dependencies, so a
  status check silently restarted the node just killed; the documented commands now use
  `run --rm --no-deps`.

**Open issues**
- A restarted node whose log is behind cannot win an election, but by campaigning before it
  hears from the leader it can still force one (11 of 25 restarts with a 1 s reconnect cap,
  1 of 25 with 50 ms). The paper's section 6 rule (ignore RequestVote within the minimum
  election timeout of hearing from a leader) or Pre-Vote would stop that; both change core
  logic and would need the simulator and mutations first. Not done.
- The leader writes its own log before replicating (one sync on each side in series); the
  thesis's section 10.2.1 parallel write is future work (ADR 0011).
- No TLS or authentication; fixed membership; a client that never reads its replies could
  block the event loop (ADR 0011).
- Benchmarks run every node on one laptop that shares one SSD and was under memory pressure
  (6.5-7.4 GB of 8 GB swap in use during these runs); a real deployment would put nodes on
  separate machines and disks.

**Interview questions**
1. *Why does group commit not break the rule that a node must persist before it replies?*
   Every input in a batch is applied in memory, then one sync covers all of them, and only
   then are the replies and messages the batch produced sent. Nothing leaves the node before
   the state it depends on is on disk; a crash before the sync loses inputs nobody was told
   about, which looks like lost messages, and Raft handles lost messages.
2. *Your failover benchmark said median 420 ms; after a fix it said 225 ms. What changed?*
   Followers never write to each other between elections, so a follower's connection to a
   restarted peer still pointed at the dead process. The first write into such a TCP
   connection succeeds locally and is lost; it was a vote request. A watcher thread now reads
   each outgoing connection and sees end-of-stream as soon as the peer dies, so the link
   reconnects before it is needed. All 25 failovers then took one term.
3. *Why must the peer reconnect pause be shorter than the election timeout?* A restarted
   follower waits 150-300 ms for a heartbeat and then campaigns. If the leader is still
   backing off its reconnect, the follower campaigns with a log that is behind; it cannot
   win, but its higher term makes the leader step down. Measured: 11 of 25 restarts caused
   an election with a 1 s cap, 1 of 25 with 50 ms.

## 2026-12-14: Phase 9, visualizer, final README and demo

**What changed**
- Traces now carry what a replay needs (ADR 0012): each `state` event has the log after the
  snapshot as term runs (`[[term, count], ...]`); the fault injector writes a `heal` note when a
  partition ends; and the last line is the checkers' verdict (`"e":"check"`, `OK` or the failure
  kind and message), written by the new `ChaosRun.recordVerdict`. `ChaosRun.Simulation` gained
  `endMillis`, the simulated time the run stopped. Bulk chaos runs use `Trace.off()`, so none of
  this is computed there.
- `raftkv.chaos.DemoTraces` (`./gradlew demoTraces`) records three traces into
  `visualizer/traces/`, plus `index.json` with a title and a description built from facts of
  each run (who led which term, commit indexes, the checker's verdict):
  - `election.jsonl`: 3 servers, 1 client, 12 operations, no faults, 2 simulated seconds;
  - `partition-5-nodes.jsonl`: 5 servers, 2 clients; at 1,500 ms the leader and one follower
    are cut off from the other three and the clients; the network heals at 3,500 ms; the run
    ends at 4,500 ms;
  - `mutation-forget-vote.jsonl`: chaos seed 282 with `forget-vote`, stopped by the checker.
  The partition run was first 1,000 operations per client over 6 s (916,528 bytes, too close
  to the 1 MB limit) and was cut to 40 operations per client over 4.5 s (639,267 bytes).
- `visualizer/`: a static page in plain HTML, CSS and JavaScript, no framework and no build
  step. It lists the traces from `index.json` (or opens any trace file), and on a timeline
  with a slider, play/pause and step buttons it draws the servers with role and term, crashed
  servers, partitions, messages in flight, each server's log coloured by term (committed,
  uncommitted, compacted), the clients' pending operations, the event list, and the verdict.
  Marks above the slider show new leaders, partitions, heals, crashes, restarts and checker
  failures. Two fixes after the first browser check: clients were drawn as servers (they also
  write `tick` events; now only nodes with `state` events are servers), and the verdict line
  read a field that does not exist (`message`, now `detail`).
- `DemoTracesTest` records the traces into a temporary folder and checks that they equal the
  committed copies (so the demo cannot go stale), each is under 1 MB, and each shows what it
  claims: 5 servers with a `partition` note, a `heal` note and at least two leaders; the
  mutation trace ends in an `INVARIANT` verdict for Election Safety.
- `.github/workflows/pages.yml` publishes `visualizer/` with `actions/configure-pages@v6`,
  `upload-pages-artifact@v5` and `deploy-pages@v5` (the latest releases, checked with
  `gh api`). It skips itself while the repository is private. Pages was **not** switched on:
  the owner decides (settings below).
- `README.md` rewritten as the final version: what RaftKV is, the live demo link, quick start,
  an architecture diagram (Mermaid) and package table, how correctness is tested, the
  generated results tables (unchanged), how to reproduce every results file, limitations,
  what is out of scope, and next steps.
- ADR 0012 (visualizer and recorded traces). CLAUDE.md: the layout notes for `chaos/` and
  `visualizer/`, plus the `demoTraces` and local visualizer commands. `.gitignore` keeps
  ignoring `traces/` but not `visualizer/traces/`.
- Citation fix: the leader's parallel disk write is section 10.2.1 of Ongaro's PhD thesis, not
  of the Raft paper; corrected in ADR 0011 and in the Phase 8 open issues.

**Newcomer check** (fresh `git clone --branch phase-9` into a temp folder, following only the
README). First pass, at commit e636128:
- `./gradlew build`: BUILD SUCCESSFUL. `./gradlew simulate -Pseeds=1000`: BUILD SUCCESSFUL
  (the task exits with an error if any seed fails, so 0 failures). `./gradlew clusterCheck`:
  CLUSTER CHECK PASSED, all steps. `./gradlew demoTraces`: the three files came out identical
  to the committed ones. `./gradlew resultsTables -Pwrite`: ran.
- **Broke 1:** `./gradlew simulate -Pseed=282 -Pmutation=forget-vote -Ptrace` ends in BUILD
  FAILED. That is correct (the seed is caught on purpose, and a failing seed exits with an
  error), but the README did not say so; it now explains it and how to open the trace.
- **Broke 2:** the quick start's `./gradlew clusterCheck` overwrote the committed
  `bench/results/cluster-check.json` with this run's results (different leaders), and
  `resultsTables -Pwrite` then changed the README. Now `clusterCheck`, `bench` and `failover`
  write to the git-ignored `run/` folder unless `-Pout` is given; `scripts/run-benchmarks.sh`
  already names every `bench/results/` file explicitly, so the committed results still come
  from the script.
- README wording fixed on the way: `caffeinate` is macOS only; the benchmark duration was
  removed because no results file records it (acceptance check 3); memory pressure added to
  the limitations.

Second pass, fresh clone at commit 6b62766 (after the fixes):
- `./gradlew build`: BUILD SUCCESSFUL. `./gradlew simulate -Pseeds=1000`: BUILD SUCCESSFUL.
- `./gradlew clusterCheck`: CLUSTER CHECK PASSED, every step: leader node 0; both followers
  killed in turn with 100 writes each; leader killed, node 2 took over, 1,200 keys read back;
  a second node killed and one write got no acknowledgement within 3 s, as expected; both
  restarted, all nodes applied 3,600 (snapshot 3,501); all three killed at once, 1,700 keys
  checked, all applied 5,300. The report went to `run/cluster-check.json`.
- The replay with `forget-vote` printed `FAIL (INVARIANT): Election Safety violated: servers 2
  and 0 were both leader in term 1 (t=1375)` and BUILD FAILED, as the README now says; the
  same seed without the mutation printed `PASS`.
- `./gradlew demoTraces` and `./gradlew resultsTables -Pwrite`: ran; `git status` was empty
  afterwards (no committed file changed).
- `python3 -m http.server 8000 --directory visualizer`: the page, `app.js`, `index.json` and
  the traces were all served (HTTP 200).
- Docker (`docker compose up --build`, run detached): node 1 led term 1 and the client wrote
  and read back a counter; after `docker compose kill node1` the client went on through node 0
  (its retry count went from 1 to 3); `docker compose start node1` brought it back, and
  `status` showed all three nodes in term 2 at index 52 with node 0 leading. `run --rm
  --no-deps client put greeting hello` printed `OK` and `get greeting` printed `hello`.
  `docker compose down -v` removed everything.

**How it was verified**
- `./gradlew build`: BUILD SUCCESSFUL, 122 tests, 0 failures (121 before, plus
  `DemoTracesTest`).
- `DemoTracesTest` passes; `./gradlew demoTraces` run twice gave byte-identical files (same
  `shasum` for all four). Sizes: `election.jsonl` 110,396 bytes (1,303 events),
  `partition-5-nodes.jsonl` 639,267 bytes (5,979 events), `mutation-forget-vote.jsonl` 49,161
  bytes (993 events).
- Browser check (local `python3 -m http.server`, the in-app browser): all three traces load
  from the list with no console errors. Election: server 2 leader of term 1 at t=248 ms; at
  1,500 ms every log holds 12 committed entries. Partition (acceptance check 1): at 2,600 ms
  the minority side (servers 1 and 2) shows server 1 still leader of term 1 with commit 24,
  while server 0 leads term 3 with commit 35 on the majority side, and the cut links are drawn
  dashed; at 4,200 ms after the heal all five servers are in term 3 with logs at index 67.
  Mutation: at t=230 ms server 2 is leader of term 1; at t=1,375 ms server 0 is also leader of
  term 1, and the verdict line shows the Election Safety failure. Play, pause, the slider and
  the file picker (a local copy of `election.jsonl`) work.
- Acceptance check 3: every number in the README outside the generated tables is a setting,
  a command argument or a paper reference; the measured ones are all in the generated block,
  rebuilt from `bench/results/` (re-running `resultsTables -Pwrite` changed nothing). The
  replay example's seed 282 is in `bench/results/mutation-forget-vote.json` (`first_failures`).
- CI on phase-9: run 49342288322 (commit e636128) passed; the branch's last push is checked
  again before the merge.

**Settings the owner must switch on (not done by this session)**
1. Make the repository public: Settings, General, Danger Zone, Change visibility.
2. Settings, Pages, Build and deployment, Source: **GitHub Actions**.
3. Then run the `pages` workflow once (Actions, pages, Run workflow), or push any change to
   `visualizer/`. The demo is then at https://aniruddha-shukla.github.io/raft-kv/.

**Open issues**
- The live demo link in the README does not work until the two settings above are on.
- The visualizer replays from the start of the trace (with a saved state every 2,000 events);
  traces much larger than the demo ones (largest 639,267 bytes, 5,979 events) were not tried.
- Everything in the Phase 8 open issues still stands (no Pre-Vote or section 6 rule, no
  parallel leader write, fixed membership, no TLS, one-laptop benchmarks).

**Interview questions (the five most likely about the whole project)**
1. *How do you know your Raft is correct?* Four layers: unit tests per rule; Raft's five
   safety properties checked after every simulated step; every client history checked for
   linearizability; and 10,000 swarm chaos seeds (each draws its own cluster size, faults
   and workload) with 0 failures. Mutation tests show the checks have teeth: all five
   deliberate bugs are caught. It is evidence, not proof: the chaos runs only produce the
   faults the simulator models (crashes, partitions, message delay, loss, duplication and
   reordering).
2. *Why a deterministic simulator, and how is the code kept deterministic?* So a failure can
   be replayed exactly. `RaftNode` is a pure object (input: a message or a tick; output:
   messages to send); time, randomness and the network belong to the simulator and come from
   one seed. ArchUnit forbids threads, the system clock, unseeded `Random` and hash-ordered
   collections in the deterministic packages, and a test compares SHA-256 hashes of traces.
3. *Explain Figure 8. Why can't a leader commit an old-term entry by counting replicas?* An
   entry from an earlier term can be on a majority and still be overwritten, because a server
   that never had it can win an election with a log from a later term. A leader only counts
   replicas for entries of its own term; earlier entries commit indirectly. The
   `commit-old-terms` mutation breaks this and is caught (2 of 1,000 seeds, first at 417).
4. *Your cluster does 481 operations per second. Why so few?* Every operation, reads
   included, goes through the log, and each node flushes to disk before replying; one flush
   took a median of 3.85-3.88 ms on this laptop. Group commit makes one flush cover a batch:
   without it the same setup does 94 operations per second. ReadIndex or leases, and the
   leader's parallel disk write, are the next steps.
5. *What happens when the leader dies, and how long does it take?* Followers stop getting
   heartbeats; after a random 150-300 ms timeout one campaigns and wins. Measured over 25
   SIGKILLs: median stall 224.9 ms, p95 300.7 ms, every failover in one term. Before a fix,
   followers kept dead TCP connections to restarted peers and lost the first vote request;
   16 of 25 failovers then took two or more terms and the median was 420 ms.

## 2026-12-14: live demo published

- With the owner's go-ahead, the repository was made public (`gh repo edit --visibility
  public`) and GitHub Pages was set to build from GitHub Actions (`POST /repos/.../pages`,
  `build_type=workflow`).
- `pages` workflow run 49351082478 deployed `visualizer/` in 12 s.
- Checked in the browser at https://aniruddha-shukla.github.io/raft-kv/: the three traces are
  listed, the 5-server partition trace replays (at 2,600 ms server 1 still leads term 1 on the
  cut-off side while server 0 leads term 3), and the console shows no errors.
