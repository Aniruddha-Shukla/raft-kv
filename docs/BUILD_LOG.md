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
