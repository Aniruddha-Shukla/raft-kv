/**
 * The deterministic simulator: a simulated clock, one seeded random number generator, a simulated
 * network that delays, drops, duplicates and partitions messages, crash and restart of nodes, and a
 * trace of every event.
 *
 * <p>A whole cluster runs in one thread, so the same seed always produces the same run.
 */
package raftkv.sim;
