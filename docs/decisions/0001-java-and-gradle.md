# 0001: Java 25 and Gradle (Kotlin DSL) with the wrapper

- Status: accepted
- Date: 2026-12-14
- Phase: 0

## Context

RaftKV is a systems project: concurrency, networking, failure handling and consistency.
The author lists Java on their resume and wants a project that uses it seriously. We need a
language with records (for message types), sealed interfaces, a good test ecosystem
(JUnit, AssertJ, ArchUnit) and real threads and sockets for the networked runtime.

Two JDKs were installed on the author's machine when the project started:
`openjdk 25.0.1` (LTS) and `openjdk 26` (an early-access, non-LTS build, the default
`java` on the PATH). Gradle was not installed.

## Options considered

1. **Java 26 (the default `java`)**: newest language features. But it is not an LTS
   release, the installed build is early access, and CI images and Docker base images
   track LTS releases.
2. **Java 25 (LTS)**: records, sealed interfaces, pattern matching for `switch`, virtual
   threads; supported by Temurin in GitHub Actions and Docker.
3. **Build tool: Maven**: simple and declarative, but custom tasks (`simulate`, the
   benchmark runners) are clumsier to write.
4. **Build tool: Gradle with the Kotlin DSL and the wrapper**: custom tasks are short,
   `./gradlew` pins the Gradle version so a newcomer needs only a JDK.

## Decision

Java 25 via a Gradle toolchain, and Gradle (Kotlin DSL) through the committed wrapper.
Library versions were checked on Maven Central on 2026-12-14 instead of guessed: JUnit
6.1.3 (BOM), AssertJ 3.27.7, ArchUnit 1.5.1, Jackson 3.3.1 (`tools.jackson`), Spotless
8.12.0 with google-java-format 2.0.0.

## Consequences

- The toolchain pins compilation and tests to Java 25 even though the default `java` is
  26; Gradle finds the installed JDK 25 on its own.
- `./gradlew build` runs the format check (Spotless), all tests and the ArchUnit
  determinism rules, so habits are enforced from the first commit.
- Anyone cloning the repo needs only JDK 25; the wrapper downloads the right Gradle.
