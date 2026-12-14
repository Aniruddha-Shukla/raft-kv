# 0011: TCP transport, wire format and the real node runtime

- Status: accepted
- Date: 2026-12-14
- Phase: 8

## Context

Until Phase 7 the Raft code ran only inside the simulator: one thread, a fake clock, and a fake
network that is a priority queue. Phase 8 runs the **same** `KvServer` and `RaftNode`, unchanged,
as real processes that crash for real (SIGKILL), so we can measure throughput, latency and
failover time.

The core code is a pure state machine: `onTick(now)` and `onMessage(from, message, now)` return a
list of envelopes to send. It must never be called from two threads at once (the determinism
rules forbid threads and locks in `core`, `kv`, `sim` and `check`), and it relies on storage
being durable before any message leaves (Figure 2: "Updated on stable storage before responding
to RPCs"; ADR 0006).

The runtime needs to settle four things:

1. how bytes on a TCP stream become messages (framing and encoding);
2. how a single-threaded core is driven by a world that has many connections;
3. what happens when a peer is down or a connection breaks;
4. how to pay for fsync without losing the "persist before replying" rule.

## Options considered

**Framing.**

1. **Length-prefixed frames**: a 4-byte big-endian length, then the payload. The reader always
   knows where a message ends. A length above 64 MiB is refused, so a corrupt or hostile length
   cannot make us allocate gigabytes.
2. **Newline-delimited JSON**: simple, but a newline inside a value must be escaped and every
   reader must scan byte by byte.

**Encoding.**

1. **JSON with a type tag** (`{"type": "AppendEntries", "body": {...}}`) via Jackson, which is
   already a dependency for traces. Readable in a packet capture, and the records in `core` and
   `kv` serialise as they are. Only the eleven types in `WireCodec` are accepted, so a peer cannot
   make us build an arbitrary class.
2. **A binary format** (hand-written `DataOutputStream` or protobuf): smaller and faster, but
   more code (or a new dependency outside the allowed list) and harder to debug. JSON encoding is
   not the bottleneck here (see Consequences).

**Threads.**

1. **One event-loop thread per node** that owns the `KvServer`, the Raft state and storage. Reader
   threads (one per incoming connection) only decode frames and put them on a queue; one writer
   thread per peer (`PeerLink`) only writes. The core stays single-threaded exactly as in the
   simulator, so everything the simulator proved about it still applies.
2. **Locks around the core**: lets reader threads call the core directly, but the core was never
   written or tested for that, and a lock order mistake would be a bug the simulator cannot find.
3. **Non-blocking NIO with one selector thread**: fewer threads, but much more code (partial
   reads, write interest) for a 3- or 5-node cluster that has a handful of connections.

**Broken connections.**

1. **Drop and reconnect**: if a peer is down, `PeerLink` drops what is queued for it and retries
   the connection with a growing pause (10 ms doubling up to a cap, 50 ms by default). Dropping
   is safe because Raft already copes with lost messages: the leader resends what a follower
   still needs on its next heartbeat, and elections repeat. The simulator tested exactly this
   with message loss. The cap must stay below the election timeout: a restarted follower that
   hears nothing for 150-300 ms starts an election. (The first version capped it at 1 s; the
   README's failover table compares the two caps.)
2. **Buffer until the peer comes back**: replays stale messages (old terms, old heartbeats) and
   needs a bound anyway.

Either way, a link must find out that its peer died. A writer learns that only from a failed
write, and the first write into a connection whose peer process has died does not fail: the
kernel accepts it and the bytes are lost. The leader writes to every follower every 50 ms, but
followers never write to each other until an election, so a follower's link to a peer that was
restarted still pointed at the old process, and its first vote request was lost (bug 7 in the
BUILD_LOG). Each connection therefore has a small watcher thread that blocks on reading the
socket. The peer never sends on that connection, so the read returns only when the connection
ends, which the kernel reports as soon as the peer's process dies; the link then reconnects at
once. A peer machine that vanishes without closing its sockets (a cut cable) is not detected
this way; that would need heartbeats in both directions or TCP keepalive.

**fsync.**

1. **Sync after every input** (as the simulator does). Measured: with 16 clients on 3 nodes the
   leader handles requests one at a time and each waits for its own disk flush.
2. **Group commit**: the event loop takes every event already waiting (up to 256), hands each to
   the server, syncs **once**, and only then sends everything the batch produced. `RaftNode` still
   calls `sync()` after every input; `GroupCommitStorage` makes that call a no-op and the loop
   calls `commit()` before sending. Nothing leaves the node before the state it depends on is on
   disk, so the Figure 2 rule holds. A crash before `commit()` loses the batch's inputs, but no
   one was told anything about them, which is the same as those messages being lost.
3. **Leader writes its log in parallel with replication** (Ongaro's PhD thesis, section
   10.2.1): would cut one disk flush from each write's critical path, but changes core logic
   (the leader's own match index must wait for its disk), so it is left as future work.

## Decision

Length-prefixed frames carrying type-tagged JSON; one event-loop thread per node that owns all
Raft state, with reader threads feeding it a queue and one writer thread per peer; connections
are dropped and re-established with backoff, and re-established at once when the peer closes
them; and group commit of up to 256 inputs per fsync.
Clients connect over the same port with a `Hello("client")` frame and get replies on the
connection their request came in on. A small `StatusRequest` (not part of Raft) lets the CLI and
benchmarks find the leader.

Real nodes use `snapshotEvery = 1000` entries by default (`--snapshot-every`), so a long-running
node's file and restart time stay bounded (ADR 0010).

**The node's clock starts when its event loop starts.** The Raft code is created with `now = 0`,
so its first election deadline is 150-300 ms after time 0. If time 0 is when the process starts
loading, a node that spends longer than that loading its log file (up to 3 s was seen) starts an
election on its very first tick, before any leader could reach it. Time 0 is therefore the
moment the node can receive messages.

## Consequences

- The Raft and KV code is byte-for-byte the code the simulator checked; Phase 8 adds no logic to
  `core` or `kv`. The ArchUnit determinism rules still cover `core`, `kv`, `sim` and `check`;
  threads and the wall clock appear only in `raftkv.net` and the `raftkv.bench` drivers.
- The numbers are bounded by the disk, not the network or JSON. Measured on this Mac: one
  `FileChannel.force` took a median of 3.85-3.88 ms in the final benchmark runs, about the same
  as `fcntl(F_FULLFSYNC)` (3.899 ms, a full flush of the SSD's cache) and over 100 times a plain
  `fsync()` (0.031 ms). All nodes
  share that one SSD. The measured effect of group commit is in `bench/results/` and the README
  tables.
- A single client still pays two flushes in series per write (leader, then follower), so its
  latency does not benefit from group commit; only concurrency does.
- A client that stops reading replies could block the event loop while it writes to that
  connection. Clients in this project always read their replies; a production server would use
  per-client queues with a bound. Noted, not fixed.
- The failover benchmark found three runtime bugs and two harness bugs, all fixed (BUILD_LOG
  Phase 8): the clock above (every restarted node campaigned at once; in the first diagnostic
  run the term reached 57 after 15 kills); a JSON warm-up of about 600 ms on each node's first
  sends, now done at start-up by `WireCodec.warmUp()`; vote requests lost on links to restarted
  peers (the watcher above); a catch-up check that chased a moving commit index; and a writer
  thread that kept a failed benchmark's JVM alive.
- No TLS and no authentication: the cluster is meant for localhost and a private Docker network.
  The Docker Compose file publishes the ports on 127.0.0.1 only.
- Membership is fixed at start-up (`--cluster`); adding or removing nodes (section 6 of the paper)
  is out of scope.
