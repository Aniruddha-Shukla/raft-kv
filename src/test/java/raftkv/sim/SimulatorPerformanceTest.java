package raftkv.sim;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Phase 1 acceptance check 4: 10,000 simulated seconds of the echo protocol run in a few seconds of
 * real time. (Reading the real clock is fine here: tests are not simulated code.)
 */
class SimulatorPerformanceTest {

  @Test
  void tenThousandSimulatedSecondsRunInAFewRealSeconds() {
    Simulator sim = EchoCluster.create(42, 3, NetworkConfig.reliable(), Trace.off());
    long start = System.nanoTime();
    sim.runFor(10_000_000);
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
    System.out.printf(
        "10,000 simulated seconds: %d steps in %d ms of real time%n", sim.steps(), elapsedMillis);
    assertThat(sim.now()).isEqualTo(10_000_000);
    assertThat(EchoCluster.echo(sim, 0).pongsReceived()).isGreaterThan(100_000);
    assertThat(elapsedMillis).isLessThan(5_000);
  }
}
