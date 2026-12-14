/**
 * Raft itself: elections, log replication, commitment and snapshots, written from Figure 2 of the
 * Raft paper.
 *
 * <p>Everything here is a pure, deterministic state machine: no threads, no clock, no I/O. A {@code
 * RaftNode} is driven from outside (by the simulator in tests, by the TCP runtime in production)
 * and returns the messages it wants sent instead of sending them.
 */
package raftkv.core;
