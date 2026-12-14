package raftkv.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Phase 1 acceptance checks 1 and 2: the same seed gives a byte-identical trace, and different
 * seeds give different traces. The scenario uses every kind of fault the simulator offers.
 */
class SimulatorDeterminismTest {

  private static final NetworkConfig FAULTY = new NetworkConfig(1, 20, 0.1, 0.1, 0.1);

  /** Runs an echo cluster with random faults for 5 simulated seconds; returns the trace hash. */
  static String runScenario(long seed) {
    Simulator sim = EchoCluster.create(seed, 5, FAULTY, Trace.hashing());
    // Fault times and targets come from the run's own RNG, so they are part of the replay too.
    for (int i = 0; i < 10; i++) {
      long at = sim.random().between(0, 5_000);
      int victim = sim.random().nextInt(5);
      sim.schedule(at, "crash " + victim, () -> sim.crash(victim));
      sim.schedule(at + 300, "restart " + victim, () -> sim.restart(victim));
    }
    sim.schedule(
        sim.random().between(0, 2_500),
        "partition",
        () -> sim.network().partition(List.of(List.of(0, 1), List.of(2, 3, 4))));
    sim.schedule(sim.random().between(2_500, 5_000), "heal", () -> sim.network().heal());
    sim.runFor(5_000);
    assertThat(sim.trace().lineCount()).isGreaterThan(1_000);
    return sim.trace().hash();
  }

  @Test
  void sameSeedGivesByteIdenticalTraceAcross100Seeds() {
    for (long seed = 1; seed <= 100; seed++) {
      assertThat(runScenario(seed)).as("seed %d", seed).isEqualTo(runScenario(seed));
    }
  }

  @Test
  void differentSeedsGiveDifferentTraces() {
    TreeSet<String> hashes = new TreeSet<>();
    for (long seed = 1; seed <= 100; seed++) {
      hashes.add(runScenario(seed));
    }
    assertThat(hashes).hasSize(100);
  }

  @Test
  void writtenTraceMatchesItsHashAndIsOneJsonObjectPerLine() {
    StringBuilder out = new StringBuilder();
    Simulator sim = EchoCluster.create(7, 3, FAULTY, Trace.writingTo(out));
    sim.runFor(1_000);
    String[] lines = out.toString().split("\n");
    assertThat(lines).hasSize((int) sim.trace().lineCount());
    assertThat(lines).allMatch(line -> line.startsWith("{\"t\":") && line.endsWith("}"));
    assertThat(out.toString()).contains("\"e\":\"send\"", "\"e\":\"deliver\"", "\"type\":\"Ping\"");
  }
}
