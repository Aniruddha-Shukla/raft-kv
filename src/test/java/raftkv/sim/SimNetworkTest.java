package raftkv.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Phase 1 acceptance check 3: message loss, partitions and healing behave as specified. */
class SimNetworkTest {

  @Test
  void dropProbabilityOneDeliversNothing() {
    StringBuilder out = new StringBuilder();
    Simulator sim =
        EchoCluster.create(
            1, 3, NetworkConfig.reliable().withDropProbability(1.0), Trace.writingTo(out));
    sim.runFor(2_000);
    for (int id = 0; id < 3; id++) {
      assertThat(EchoCluster.echo(sim, id).pingsSent()).isGreaterThan(0);
      assertThat(EchoCluster.echo(sim, id).pingsReceived()).isZero();
      assertThat(EchoCluster.echo(sim, id).pongsReceived()).isZero();
    }
    assertThat(out.toString()).doesNotContain("\"e\":\"deliver\"").contains("\"reason\":\"loss\"");
  }

  @Test
  void noMessageCrossesAPartitionAndMessagesFlowAfterHeal() {
    StringBuilder out = new StringBuilder();
    Simulator sim = EchoCluster.create(2, 3, NetworkConfig.reliable(), Trace.writingTo(out));
    sim.network().partition(List.of(List.of(0), List.of(1, 2)));
    sim.runFor(2_000);

    // Node 0 (A) is alone: it hears nothing, and nothing it sends gets through.
    assertThat(EchoCluster.echo(sim, 0).pingsReceived()).isZero();
    assertThat(EchoCluster.echo(sim, 0).pongsReceived()).isZero();
    // B and C still talk to each other.
    assertThat(EchoCluster.echo(sim, 1).pongsReceived()).isGreaterThan(0);
    assertThat(EchoCluster.echo(sim, 2).pongsReceived()).isGreaterThan(0);
    for (String line : out.toString().split("\n")) {
      if (line.contains("\"e\":\"deliver\"")) {
        boolean involvesA = line.contains("\"from\":0,") || line.contains("\"to\":0,");
        assertThat(involvesA).as(line).isFalse();
      }
    }

    sim.network().heal();
    sim.runFor(2_000);
    assertThat(EchoCluster.echo(sim, 0).pingsReceived()).isGreaterThan(0);
    assertThat(EchoCluster.echo(sim, 0).pongsReceived()).isGreaterThan(0);
  }

  @Test
  void messagesInFlightWhenAPartitionStartsAreDropped() {
    StringBuilder out = new StringBuilder();
    Simulator sim =
        EchoCluster.create(3, 2, new NetworkConfig(50, 60, 0, 0, 0), Trace.writingTo(out));
    // Pings go out at the first tick (<= 10 ms) and need 50+ ms; partition at 20 ms.
    sim.schedule(20, "partition", () -> sim.network().partition(List.of(List.of(0), List.of(1))));
    sim.runFor(1_000);
    assertThat(EchoCluster.echo(sim, 0).pingsReceived()).isZero();
    assertThat(EchoCluster.echo(sim, 1).pingsReceived()).isZero();
    assertThat(out.toString()).contains("\"reason\":\"partition\"");
  }

  @Test
  void duplicationDeliversSomeMessagesTwice() {
    Simulator sim =
        EchoCluster.create(
            4, 2, NetworkConfig.reliable().withDuplicateProbability(0.5), Trace.off());
    sim.runFor(10_000);
    EchoNode a = EchoCluster.echo(sim, 0);
    EchoNode b = EchoCluster.echo(sim, 1);
    assertThat(b.pingsReceived()).isGreaterThan(a.pingsSent());
  }

  @Test
  void crashedNodeReceivesNothingAndRestartsFresh() {
    Simulator sim = EchoCluster.create(5, 2, NetworkConfig.reliable(), Trace.off());
    sim.runFor(1_000);
    EchoNode before = EchoCluster.echo(sim, 1);
    assertThat(before.pingsReceived()).isGreaterThan(0);

    sim.crash(1);
    assertThat(sim.isUp(1)).isFalse();
    int pongsBefore = EchoCluster.echo(sim, 0).pongsReceived();
    sim.runFor(1_000);
    // Pings to the crashed node get no answer (at most replies already in flight arrive).
    assertThat(EchoCluster.echo(sim, 0).pongsReceived()).isLessThanOrEqualTo(pongsBefore + 1);

    sim.restart(1);
    EchoNode after = EchoCluster.echo(sim, 1);
    assertThat(after).isNotSameAs(before);
    assertThat(after.pingsReceived()).isZero(); // nothing carried over in memory
    sim.runFor(1_000);
    assertThat(after.pingsReceived()).isGreaterThan(0);
  }

  @Test
  void eventsAtTheSameTimeRunInTheOrderTheyWereScheduled() {
    Simulator sim = new Simulator(1, NetworkConfig.reliable(), Trace.off(), 10);
    StringBuilder order = new StringBuilder();
    for (int i = 0; i < 5; i++) {
      int n = i;
      sim.schedule(100, "event " + n, () -> order.append(n));
    }
    sim.runFor(200);
    assertThat(order.toString()).isEqualTo("01234");
  }
}
