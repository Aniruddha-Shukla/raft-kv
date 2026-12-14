# 0003: Election timeout, heartbeat interval and tick values

- Status: accepted
- Date: 2026-12-14
- Phase: 2

## Context

Raft's timing requirement (section 5.6) is
`broadcastTime << electionTimeout << MTBF`: heartbeats must arrive well within a follower's
election timeout, or followers start needless elections; timeouts must be short enough that
a crashed leader is replaced quickly. Section 5.2 randomizes each timeout so that two
followers rarely time out together (split votes), and section 9.3 measured that a range of
150 to 300 ms works well on a LAN.

In the simulator the one-way message delay is 1 to 20 ms (10 to 200 ms with the "reorder"
fault), and real localhost delays (Phase 8) are well under 1 ms.

## Options considered

1. **Fixed timeout**: simple, but servers that time out together split the vote forever.
2. **Randomized 150 to 300 ms (the paper's measured choice), heartbeat every 50 ms**: three
   heartbeats per minimum timeout tolerate one or two lost heartbeats before a needless
   election.
3. **Much shorter timeouts (for example 10 to 20 ms)**: faster failover in benchmarks, but
   too close to the simulated network delay, so normal jitter would cause elections.

## Decision

- Election timeout: uniform in [150, 300) ms, drawn from the run's RNG
  (`RandomSource`), redrawn each time the timer is reset.
- Heartbeat interval: 50 ms. `RaftConfig` rejects a heartbeat interval that is not shorter
  than the minimum election timeout.
- Tick: every node gets `onTick` every 10 ms of simulated time (first tick at a random
  offset), so timers fire with at most 10 ms of lateness.
- A leader or candidate that steps down to follower because it saw a higher term gets a
  fresh election timer, so it does not start an election on its very next tick.
- Stated liveness bound for Phase 2's acceptance check: a healthy 5-node cluster elects a
  leader within 10 maximum election timeouts (3,000 ms) in every seed.

## Consequences

- Measured over 1,000 healthy 5-node seeds: the slowest first election took 443 ms of
  simulated time, far under the 3,000 ms bound.
- Failover time in the real cluster will be dominated by the 150 to 300 ms timeout plus one
  round of voting; Phase 8 measures it.
- These values are part of the spec of the tests. Rule from CLAUDE.md: a failing seed is
  never fixed by changing them.
