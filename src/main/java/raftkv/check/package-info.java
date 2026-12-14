/**
 * Correctness checks: Raft safety invariants checked after every simulator step, and a
 * linearizability checker for recorded client histories.
 *
 * <p>Deterministic, like the simulator that calls it.
 */
package raftkv.check;
