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
