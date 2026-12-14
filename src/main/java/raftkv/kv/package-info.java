/**
 * The key-value state machine that Raft replicates, and client sessions that give each request
 * exactly-once effect despite retries.
 *
 * <p>Deterministic, like {@code raftkv.core}: the same log always produces the same state.
 */
package raftkv.kv;
