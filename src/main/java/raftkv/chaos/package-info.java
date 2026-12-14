/**
 * The command-line driver for chaos runs ({@code ./gradlew simulate}): runs many seeds of {@code
 * raftkv.check.ChaosRun} in parallel, times them and reports. Each seed is still a deterministic
 * single-threaded simulation; only this driver uses threads and the wall clock (ADR 0009).
 */
package raftkv.chaos;
