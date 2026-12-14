package raftkv.sim;

import java.util.ArrayList;
import java.util.List;

/** Test helper: builds a simulator running {@link EchoNode}s on nodes 0..n-1. */
final class EchoCluster {
  static final long TICK_MILLIS = 10;
  static final long PING_INTERVAL_MILLIS = 100;

  private EchoCluster() {}

  static Simulator create(long seed, int nodes, NetworkConfig config, Trace trace) {
    Simulator sim = new Simulator(seed, config, trace, TICK_MILLIS);
    for (int id = 0; id < nodes; id++) {
      List<Integer> peers = new ArrayList<>();
      for (int other = 0; other < nodes; other++) {
        if (other != id) {
          peers.add(other);
        }
      }
      sim.addNode(id, nodeId -> new EchoNode(peers, PING_INTERVAL_MILLIS));
    }
    return sim;
  }

  static EchoNode echo(Simulator sim, int id) {
    return (EchoNode) sim.node(id);
  }
}
