# RaftKV

A fault-tolerant key-value store replicated with the Raft consensus algorithm, written in
Java 25. **Work in progress**: see [docs/BUILD_PLAN.md](docs/BUILD_PLAN.md) for the plan and
[docs/BUILD_LOG.md](docs/BUILD_LOG.md) for what is done.

The point is not the key-value store; it is **proving** the store stays correct while
machines crash and the network misbehaves:

- a deterministic simulator runs a whole cluster in one thread from a random seed, so any
  run can be replayed exactly;
- Raft's safety invariants are checked after every simulated step;
- a linearizability checker verifies every recorded client history;
- mutation tests deliberately break real Raft rules to show the checks catch them.

The same Raft code also runs as real processes over TCP for benchmarks.

## Build

Requires JDK 25. The Gradle wrapper downloads everything else.

```bash
./gradlew build
```
