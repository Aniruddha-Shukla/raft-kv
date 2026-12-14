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
