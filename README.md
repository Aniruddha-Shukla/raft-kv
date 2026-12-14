# RaftKV

A fault-tolerant key-value store replicated with the
[Raft consensus algorithm](https://raft.github.io/raft.pdf), written from the paper in Java 25,
with no Raft library.

The key-value store is the small part. The real point is **showing that it stays correct**
while servers crash, restart and lose messages, and while the network splits:

- **A deterministic simulator** runs a whole cluster in one thread from a random seed. Message
  delays, losses, duplicates, crashes and partitions all come from that seed, so any failing run
  can be replayed exactly, event for event.
- **Raft's five safety properties** (Figure 3 of the paper) are checked after every simulated
  step.
- **A linearizability checker** verifies every client history the simulator records.
- **Mutation tests** break real Raft rules on purpose and show that the checks catch each one.
- **The same Raft code runs as real processes** over TCP, where it is killed with SIGKILL and
  benchmarked.

**Live demo: [aniruddha-shukla.github.io/raft-kv](https://aniruddha-shukla.github.io/raft-kv/)**
replays recorded simulator runs in the browser: a leader election, a 5-server partition with a
leader change, and a deliberately broken server caught by the checker. To open it locally
instead, run `python3 -m http.server 8000 --directory visualizer` and go to
<http://localhost:8000>.

## Quick start

You need either **Docker** (for the cluster) or **JDK 25** (for everything else); the Gradle
wrapper downloads the rest.

**A 3-node cluster and a client in Docker, one command:**

```bash
docker compose up --build
```

The client writes a counter once a second and prints which node answered. In a second terminal,
kill a node and watch the client carry on (if you kill the leader, writes pause for a moment
while the others elect a new one):

```bash
docker compose kill node1
```

```bash
docker compose start node1
```

Send your own commands with a one-off client (`--no-deps` matters: without it, `run` also
restarts any node you have just killed):

```bash
docker compose run --rm --no-deps client put greeting hello
```

```bash
docker compose run --rm --no-deps client get greeting
```

```bash
docker compose run --rm --no-deps client status
```

`docker compose down -v` stops everything and deletes the data volumes.

**Build, test and run the chaos simulation (JDK 25):**

```bash
./gradlew build
```

```bash
./gradlew simulate -Pseeds=1000
```

```bash
./gradlew clusterCheck
```

`build` compiles, checks formatting and runs every test. `simulate` runs 1,000 random crash and
partition scenarios and checks every history; `clusterCheck` starts three real node processes,
kills them with SIGKILL and checks that no acknowledged write is lost (its report goes to
`run/cluster-check.json`).

## Architecture

```mermaid
flowchart TB
  subgraph det["Deterministic: one thread, no clock, no I/O, no unseeded randomness"]
    direction TB
    kv["kv/ KvServer, KvStateMachine<br/>client sessions, reads through the log"]
    core["core/ RaftNode, RaftLog<br/>Figure 2 as code: elections, replication, snapshots"]
    kv --> core
  end
  subgraph simbox["Proving it: sim/ and check/"]
    sim["Simulator<br/>seeded network, crashes, partitions"]
    checks["SafetyChecker after every step<br/>LinearizabilityChecker at the end"]
  end
  subgraph realbox["Running it: net/ and bench/"]
    net["NodeRuntime<br/>one event loop, TCP, group commit"]
    bench["Load and failover benchmarks"]
  end
  sim --> kv
  checks -.-> sim
  net --> kv
  bench --> net
  core --> storage["storage/ SimStorage (simulated disk) or FileStorage (CRC-checked file, fsync)"]
```

`RaftNode` is a plain object: it receives a message or a clock tick and returns the messages to
send. It never reads a clock, starts a thread or touches the network. That is what lets the very
same class run inside the simulator and inside a real server process. ArchUnit tests enforce
the rules for `core`, `kv`, `sim` and `check` (no threads, no `java.util.concurrent`, no system
clock, no unseeded `Random`, no hash-ordered collections).

| Package | What it does |
|---|---|
| `core` | Raft: leader election, log replication, the commit rule, snapshots (Figures 2, 3 and 13) |
| `kv` | The key-value state machine, client sessions for exactly-once writes, reads through the log |
| `storage` | Durable state: `SimStorage` for the simulator, `FileStorage` (length + CRC32 records, fsync) |
| `sim` | The deterministic simulator: clock, network, faults, JSON-lines traces |
| `check` | Safety invariants, the linearizability checker, one chaos run |
| `chaos` | `./gradlew simulate` (many seeds in parallel) and the visualizer's demo traces |
| `net` | Real nodes: TCP framing, the event loop, peer links, the CLI client |
| `bench` | Local process clusters, load and failover benchmarks, the README tables |
| `visualizer/` | A static HTML and JavaScript page that replays a trace on a timeline |

Every design choice is written down as an ADR in [docs/decisions/](docs/decisions/): Java and
Gradle, deterministic simulation, election timing, the Figure 8 commit rule, conflict rollback
and pipelining, the storage format and fsync, client sessions, reads through the log, the
linearizability checker, snapshots, and the network runtime.

## How correctness is tested

Four layers, from small to large. `./gradlew build` runs the first three; the chaos runs use
`./gradlew simulate`.

1. **Unit tests for the Raft rules**: voting, the log-matching check, conflict rollback, the
   Figure 8 commit rule, InstallSnapshot, and storage recovery after a torn or corrupted write.
   The Raft code cites the paper next to each rule it implements (for example
   `// Fig. 2, RequestVote receiver rule 1`).
2. **Safety invariants after every simulated step.** `SafetyChecker` watches every server and
   fails the run the moment one of Raft's five properties breaks: Election Safety (at most one
   leader per term), Leader Append-Only, Log Matching, Leader Completeness, and State Machine
   Safety. The failure report prints the seed, the property, and the last trace lines.
3. **Linearizability of every client history.** Simulated clients record when each operation
   was invoked and when it returned. `LinearizabilityChecker` (Wing and Gong's search with Lowe's
   memoization, one key at a time) looks for an order of the operations that a single copy of
   the store could have produced and that respects real time. Operations still pending at the
   end may or may not have taken effect, and the checker allows both.
   [ADR 0009](docs/decisions/0009-linearizability-checker.md) walks through a small example by
   hand.
4. **Chaos runs with swarm testing.** Each seed draws its own scenario: 3 or 5 servers, 2 to 5
   clients, one key or several, message delay, loss, duplication and reordering, crash and
   partition rates, client retry timing, and how often to snapshot. Faults run for 8 simulated
   seconds; then the network heals, every server restarts, and the run continues to 12 seconds
   so the cluster must recover. Checks 2 and 3 apply throughout. The same seed always gives the
   same trace, byte for byte (a test compares SHA-256 hashes), so any failure can be replayed
   with `./gradlew simulate -Pseed=N -Ptrace`.

**Mutation tests** show the checks are not empty. Each mutation is a small, realistic Raft bug
switched on by a flag:

| Mutation | The bug |
|---|---|
| `commit-old-terms` | A leader counts replicas to commit entries from earlier terms (the Figure 8 mistake) |
| `forget-vote` | `votedFor` is not saved before answering, so a restarted server can vote twice in one term |
| `local-reads` | A leader answers reads from its own state without checking it is still leader |
| `no-dedup` | The state machine forgets which client requests it has already executed |
| `snapshot-without-sessions` | Snapshots leave out the client session table |

Every mutation is caught (table below). [docs/BUILD_LOG.md](docs/BUILD_LOG.md) walks through
several caught runs event by event, and the live demo replays one.

## Results

Every number below is generated from the JSON files in [bench/results/](bench/results/) by
`./gradlew resultsTables -Pwrite`; `./scripts/run-benchmarks.sh` and
`./gradlew simulate -Pseeds=10000` reproduce them.

<!-- results:begin (generated by ./gradlew resultsTables -Pwrite) -->

### Simulation: chaos seeds

| Measure | Value |
|---|---|
| Seeds run (12 simulated seconds each) | 10,000 |
| Invariant or linearizability failures | 0 |
| Client operations invoked / returned | 3,268,212 / 3,243,539 |
| Crashes / partitions injected | 97,848 / 106,928 |
| Snapshots taken / installed | 1,263,322 / 119,235 |
| Simulator steps | 121,074,645 |
| Largest history checked | 3,789 operations (seed 2620), 4.99 ms |
| Wall-clock time | 58.4 s on 8 threads (Java 25.0.1) |

### Mutation tests: deliberately broken builds

| Mutation | Seeds | Seeds that caught it | First caught at | Caught by |
|---|---:|---:|---:|---|
| `commit-old-terms` | 1,000 | 2 | seed 417 | INVARIANT |
| `forget-vote` | 1,000 | 14 | seed 124 | INVARIANT |
| `local-reads` | 1,000 | 213 | seed 2 | NOT_LINEARIZABLE |
| `no-dedup` | 1,000 | 823 | seed 1 | NOT_LINEARIZABLE |
| `snapshot-without-sessions` | 1,000 | 71 | seed 10 | NOT_LINEARIZABLE |

### Real cluster: throughput and latency

| Nodes | Clients | Group commit | Throughput (ops/s) | p50 (ms) | p99 (ms) | p99.9 (ms) | max (ms) | Errors | Throughput of each run (ops/s) |
|---:|---:|---|---:|---:|---:|---:|---:|---:|---|
| 3 | 16 | on (up to 256) | 481 | 33.25 | 58.14 | 76.74 | 79.49 | 0 | 495, **481**, 470 |
| 3 | 16 | off | 94 | 158.21 | 283.39 | 305.41 | 311.3 | 0 | 95, **94**, 93 |
| 3 | 1 | on (up to 256) | 98 | 10.17 | 16.34 | 26.8 | 54.34 | 0 | **98**, 98, 88 |
| 5 | 16 | on (up to 256) | 361 | 44.42 | 74.18 | 97.66 | 107.84 | 0 | 355, **361**, 374 |

Measured on Apple M1 (8 cores), Mac OS X 27.2.1, Java 25.0.1, 2026-12-14. Every node and client on the one machine over localhost TCP; 30 s measured after 5 s warm-up, on a fresh cluster each time; each configuration ran 3 times and the table shows the run with the median throughput (all runs, with their latencies, are in the results files). Workload: 50% GET / 50% PUT, 1000 keys chosen uniformly, 32-byte values; every request (reads too) goes through the log. Each node syncs its log file with `FileChannel.force` before replying; one such sync took a median of 3.85-3.88 ms on this disk (measured before each configuration), which is what bounds these numbers.

### Real cluster: leader failover

| Peer reconnect cap (ms) | Leader kills (SIGKILL) | Median stall (ms) | p95 (ms) | Min (ms) | Max (ms) | Failovers that needed 2+ terms | Restarts followed by an election |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 50 | 25 | 224.9 | 300.7 | 173.0 | 312.0 | 0 of 25 | 1 of 25 |
| 1000 | 25 | 242.5 | 303.7 | 174.7 | 471.1 | 1 of 25 | 11 of 25 |

Stall: one client writes back to back; SIGKILL the leader; stall = time from the kill to the first write acknowledged by another node; the killed node is restarted and caught up before the next kill. Election timeout 150-300 ms, heartbeat 50 ms, 3 nodes.

### Real cluster: crash check (`./gradlew clusterCheck`)

| Step | Result |
|---|---|
| write 500 keys with 3 nodes up | pass: leader was node 0 |
| kill each follower in turn; write 100 keys while it is down; restart it | pass: node 1 (follower) down: 100 writes ok; node 2 (follower) down: 100 writes ok; leader before: node 0, after: node 0; all 700 keys read back |
| kill the leader (node 0); write 500 more; read all | pass: new leader node 2; all 1200 keys read back |
| kill a second node (node 2); try one write | pass: no acknowledgement within 3 s, as expected with 1 of 3 nodes up |
| restart both; write 500 more; all nodes catch up | pass: node 0 LEADER applied 3600 snapshot 3501; node 1 FOLLOWER applied 3600 snapshot 3501; node 2 FOLLOWER applied 3600 snapshot 3501 |
| kill all three at once; restart; read every acknowledged write | pass: 1700 keys checked; node 0 FOLLOWER applied 5300 snapshot 5201; node 1 FOLLOWER applied 5300 snapshot 5201; node 2 LEADER applied 5300 snapshot 5201 |


<!-- results:end -->

## Reproduce everything

Every results file in [bench/results/](bench/results/) comes from one of these commands (JDK 25;
the Gradle wrapper downloads Gradle and the libraries).

**Simulation and mutations** (deterministic: the same seeds give the same failures on any
machine; only the wall-clock time changes):

```bash
./gradlew simulate -Pseeds=10000 -Pout=bench/results/chaos-10000.json
```

```bash
./gradlew simulate -Pseeds=1000 -Pmutation=forget-vote -Pout=bench/results/mutation-forget-vote.json
```

The other mutations are `commit-old-terms`, `local-reads`, `no-dedup` and
`snapshot-without-sessions`, each written to `bench/results/mutation-<name>.json`. To replay
one seed and write its full trace (JSON lines) to `traces/`:

```bash
./gradlew simulate -Pseed=282 -Pmutation=forget-vote -Ptrace
```

This seed fails on purpose: it prints `FAIL (INVARIANT): Election Safety violated: ...`, and
Gradle reports `BUILD FAILED` because a failing seed exits with an error. The trace is still
written to `traces/seed-282-forget-vote.jsonl`; open it in the visualizer with "open a trace
file". Leave out `-Pmutation` to replay a seed of the correct code.

**Real-cluster benchmarks** (every load, failover and crash-check run, one after another;
`caffeinate -i -m` keeps a Mac awake, so leave it out on other systems; the harness refuses a
run if the machine paused for more than 10 seconds):

```bash
caffeinate -i -m ./scripts/run-benchmarks.sh
```

These numbers depend on the machine, above all on how long the disk takes to flush.

**The README tables** are rebuilt from the results files:

```bash
./gradlew resultsTables -Pwrite
```

**The visualizer's traces** are recorded by a deterministic driver, so the files come out the
same each time:

```bash
./gradlew demoTraces
```

## Limitations

- **No membership changes.** The set of servers is fixed at start-up (section 6 of the paper is
  not implemented).
- **No PreVote.** A server that was cut off returns with a higher term and forces an extra
  election. This is safe, but it costs availability. PreVote, or the section 6 rule that a
  server ignores RequestVote while it still hears from a leader, would stop that.
- **Snapshots go in one message** and are taken on the node's event-loop thread. Large states
  would need chunked InstallSnapshot (Figure 13's `offset` and `done` fields) and snapshots
  taken in the background.
- **Reads go through the log.** Simple and linearizable, but every read is written to the log
  and flushed to disk like a write. ReadIndex or leader leases (section 8 of the paper) would
  make reads cheaper.
- **Benchmarks run on one laptop.** Every node and client shares one machine and one SSD over
  localhost TCP, and the laptop was short of memory (swapping) during the runs, so the numbers
  show how the code behaves, not what separate servers on a real network would give. The disk
  flush is the bottleneck.
- **No TLS or authentication** between nodes or from clients.

**Out of scope:** cluster membership changes, multi-Raft sharding, Byzantine faults, a
production wire protocol (the nodes speak length-prefixed JSON), and anything beyond localhost
benchmarks.

## Next steps

- PreVote (Ongaro's PhD thesis, section 9.6) and leader leases for reads (thesis section 6.4).
- The leader writing to its own disk in parallel with replicating to followers (thesis section
  10.2.1), to take one disk flush off each write's critical path.
- Membership changes, one server at a time (thesis chapter 4).
- Chunked snapshots taken in the background.

## Project history

The project was built in ten phases. [docs/BUILD_PLAN.md](docs/BUILD_PLAN.md) has the plan, and
[docs/BUILD_LOG.md](docs/BUILD_LOG.md) records what was done in each phase, how it was
verified, and the bugs found on the way.
