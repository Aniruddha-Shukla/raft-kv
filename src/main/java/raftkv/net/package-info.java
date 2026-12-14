/**
 * The real runtime: a TCP transport and a node process that drives the same {@code RaftNode} from
 * one event-loop thread with a real clock and file storage.
 *
 * <p>Threads and wall-clock time are allowed here and only here (and in {@code raftkv.bench}).
 */
package raftkv.net;
