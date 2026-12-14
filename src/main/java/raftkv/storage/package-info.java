/**
 * Durable storage for Raft state ({@code currentTerm}, {@code votedFor}, the log, snapshots): an
 * in-memory version that survives simulated crashes, and a file-based version for real nodes.
 */
package raftkv.storage;
