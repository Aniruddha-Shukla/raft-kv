# 0012: Visualizer replays recorded simulator traces

- Status: accepted
- Date: 2026-12-14
- Phase: 9

## Context

Phase 9 needs a live demo: a page anyone can open that shows Raft at work (servers, roles,
terms, logs, messages in flight, partitions, crashes) and one run where the checker catches a
bug. It must be hosted for free on GitHub Pages, which only serves static files. The project
already has a deterministic simulator that writes every event of a run as JSON lines
(`raftkv.sim.Trace`), and the same seed always gives the same trace, byte for byte.

## Options considered

1. **Run the cluster in the browser** (compile the Java to JavaScript or WebAssembly, or
   rewrite Raft in JavaScript): visitors could start their own runs; but it needs a second
   toolchain or a second Raft implementation, and the page would no longer show what the tested
   Java code did.
2. **Replay recorded traces in a static page** (plain HTML, CSS and JavaScript): the page reads
   a trace file and rebuilds the cluster's state up to the time on a slider. It shows exactly
   what the tested code did, needs no build step, and works on Pages. Visitors cannot start new
   runs, only open recorded ones (or any trace they record themselves).
3. **Record a video or GIF of runs**: simplest to host, but nobody can pause on a message or a
   log entry, and it would have to be re-recorded by hand after every change.

## Decision

Option 2. `visualizer/` is a static page with no framework and no build step.
`raftkv.chaos.DemoTraces` (`./gradlew demoTraces`) records three traces into
`visualizer/traces/` with an `index.json` whose descriptions are built from facts of each run:
a 3-server election, a 5-server partition that isolates the leader and later heals, and chaos
seed 282 with the `forget-vote` mutation. A GitHub Actions workflow
(`.github/workflows/pages.yml`) publishes `visualizer/` to Pages.

To make traces replayable, three things were added to them:

- each `state` event carries the log after the snapshot as term runs (`[[term, count], ...]`),
  enough to draw the log coloured by term while staying small;
- the fault injector writes a `heal` note when a partition ends (it already wrote one when a
  partition started);
- the last line is the checkers' verdict (`"e":"check"`, `OK` or the failure kind and message),
  written by `ChaosRun.recordVerdict`, so a trace says how its run ended.

These only cost anything when tracing is on; the bulk chaos runs use `Trace.off()`.

## Consequences

- The demo shows the very code the tests check, and `DemoTracesTest` fails if a committed trace
  no longer matches a fresh recording, so the demo cannot silently go stale.
- Traces are committed, as an exception to the "traces are git-ignored" rule
  (`!visualizer/traces/` in `.gitignore`). Each must stay under 1 MB (the test checks it); the
  partition run is kept to 4.5 simulated seconds and 40 operations per client for that reason.
- The page rebuilds state by replaying events from the start, with a saved state every 2,000
  events so that dragging the slider stays fast. The largest demo trace (639,267 bytes, 5,979
  events) loads and seeks without a visible delay; much larger traces were not tried.
- Pages only serves public repositories on the free plan, so the demo is live only after the
  owner makes the repository public and sets Settings, Pages, Source to "GitHub Actions". Until
  the repository is public the workflow skips itself instead of failing.
