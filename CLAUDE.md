# RaftKV

RaftKV is a fault-tolerant key-value store replicated with the Raft consensus algorithm,
written in Java. Its point is not the key-value store: it is **proving** the system stays
correct while machines crash and the network misbehaves. A deterministic simulator runs
whole clusters in one thread from a random seed, injects faults, checks Raft's safety
invariants after every step, and checks the recorded client history for linearizability.
A real TCP runtime runs the same Raft code as separate processes for benchmarks.

This is a student portfolio project. **Clarity beats cleverness**, and the author must be
able to explain every line at a whiteboard.

## Repo layout (grows phase by phase)

```
CLAUDE.md            this file: rules and commands for every session
README.md            project overview for visitors (final version in Phase 9)
docs/                BUILD_PLAN.md, PHASE_PROMPTS.md, BUILD_LOG.md, decisions/ (ADRs)
src/main/java/raftkv/
  core/              Raft itself: pure, deterministic, no threads, no clock, no I/O
  kv/                the key-value state machine and client sessions
  sim/               deterministic simulator: clock, network, faults, traces
  check/             safety-invariant checks, the linearizability checker, one chaos run
  chaos/             ./gradlew simulate driver: runs many seeds in parallel (not deterministic);
                     DemoTraces records the visualizer's example traces
  storage/           durable storage: in-memory (simulated) and file-based
  net/               real TCP transport, the node process (NodeMain) and the CLI client
  bench/             local process clusters, load and failover benchmarks, README tables
src/test/java/raftkv/  tests, mirroring the packages above
bench/results/       benchmark and chaos results (JSON); README tables are built from these
scripts/             run-benchmarks.sh: every Phase 8 measurement in one go
Dockerfile, docker-compose.yml   a 3-node cluster plus a client: docker compose up --build
run/                 scratch data and logs of local benchmark clusters (git-ignored)
visualizer/          static HTML/JS page that replays simulation traces; traces/ holds the
                     recorded examples (published to GitHub Pages by .github/workflows/pages.yml)
```

## The spec

The Raft paper is the spec: Ongaro and Ousterhout, "In Search of an Understandable
Consensus Algorithm (Extended Version)", especially **Figure 2** and sections 5 and 7.
Every rule in `core/` cites the paper (for example `// Fig. 2, AppendEntries rule 3`).
Do not copy or adapt code from MIT 6.5840 (6.824) labs or any other Raft implementation.

## How to build and test

```bash
./gradlew build                 # compile, format check, all tests
./gradlew test                  # tests only
./gradlew test --tests '*Election*'      # one area
./gradlew spotlessApply         # format the code
./gradlew simulate -Pseeds=1000          # randomized chaos runs (from Phase 6)
./gradlew simulate -Pseed=12345 -Ptrace  # replay one seed and write its trace
./gradlew clusterCheck          # real processes: kill one, kill two, restart, no data lost
./gradlew bench -Pnodes=3 -Pclients=16 -Pseconds=30   # throughput and latency (Phase 8)
./gradlew failover -Pkills=25   # leader failover time
# clusterCheck, bench and failover write to run/ (git-ignored) unless given -Pout=FILE
./scripts/run-benchmarks.sh     # all of the above into bench/results/ (about 11 minutes)
./gradlew resultsTables -Pwrite # rebuild the README tables from bench/results/
./gradlew demoTraces            # re-record visualizer/traces/ (deterministic: same files each time)
python3 -m http.server 8000 --directory visualizer   # open the visualizer at localhost:8000
docker compose up --build       # 3 nodes + a demo client in Docker
```

## Rules for every session

**Working style**
- Work only on the current phase in `docs/BUILD_PLAN.md`. If something from a later phase
  is needed, stop and ask.
- Start each phase in plan mode: read this file, the phase in `docs/BUILD_PLAN.md` and the
  last entry of `docs/BUILD_LOG.md`, then propose a plan and wait for approval.
- Small steps. After each step run `./gradlew build`. Do not start the next step while it
  is red.
- Plain, readable Java: explicit names, small methods, records for messages, no
  reflection, no clever generics, no premature abstraction. Comment the *why*.
- Every class starts with a Javadoc saying **what it does** and **who uses it**.
- Explain as you go: after writing a piece of `core/`, explain in two or three sentences
  which paper rule it implements and why it is needed.

**Determinism (the most important rule)**
- Code in `raftkv.core`, `raftkv.kv`, `raftkv.sim` and `raftkv.check` must be
  deterministic: no threads, no `java.util.concurrent`, no `System.currentTimeMillis` or
  `nanoTime`, no unseeded `Random`, no iteration over `HashMap`/`HashSet` where order
  matters (use `TreeMap`/`LinkedHashMap`). Time comes from a clock interface; randomness
  from a seeded RNG passed in.
- An ArchUnit test enforces this. Never weaken it to make something pass.
- The same seed must always produce the same trace, byte for byte.

**Correctness**
- Raft's five safety properties (Election Safety, Leader Append-Only, Log Matching, Leader
  Completeness, State Machine Safety) are checked by the simulator after every step.
- Durable state (`currentTerm`, `votedFor`, log) is persisted **before** a node replies.
- A failing seed is a bug until proven otherwise. Never "fix" a failure by changing a
  timeout or skipping a seed; find the cause and add the seed as a regression test.

**Documentation**
- Record each significant design choice as `docs/decisions/NNNN-title.md` (context,
  options considered, decision, consequences). Number in order; never renumber.
- At the end of every session append to `docs/BUILD_LOG.md`: date, what changed, how it was
  verified (commands and results), open issues.
- At the end of each phase, ask the author three questions about it, the kind an
  interviewer would ask, and record the questions in the BUILD_LOG entry.

**Dependencies**
- Allowed from the start: JUnit 5, AssertJ, ArchUnit, Jackson, Spotless
  (google-java-format). Add anything else only when needed, and say why in the BUILD_LOG.

**Git**
- One branch per phase (`phase-N`), small commits with clear messages
  (`phase N: ...`), merged with `--no-ff` only when the author says so.
- Never commit generated traces larger than 1 MB, benchmark scratch output, or anything
  with secrets.
