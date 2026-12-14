/**
 * The real runtime: a TCP transport and a node process that drives the same {@code RaftNode} from
 * one event-loop thread with a real clock and file storage.
 *
 * <p>Threads and wall-clock time are allowed here, and in the {@code raftkv.bench} and {@code
 * raftkv.chaos} drivers; never in the deterministic packages.
 */
package raftkv.net;
