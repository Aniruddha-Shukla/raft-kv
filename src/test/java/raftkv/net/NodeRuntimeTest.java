package raftkv.net;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Three real nodes in one JVM, talking over TCP on localhost: writes and reads work, the cluster
 * survives losing its leader, refuses writes without a majority, and a restarted node keeps its
 * data. The process-level version of these checks is {@code ./gradlew clusterCheck}.
 */
class NodeRuntimeTest {
  @TempDir Path dir;

  private ClusterConfig cluster;
  private final TreeMap<Integer, NodeRuntime> nodes = new TreeMap<>();

  @AfterEach
  void stopAll() {
    for (NodeRuntime node : nodes.values()) {
      node.close();
    }
  }

  private void startCluster() throws IOException {
    StringBuilder spec = new StringBuilder();
    for (int id = 0; id < 3; id++) {
      try (ServerSocket probe = new ServerSocket(0)) {
        spec.append(id == 0 ? "" : ",")
            .append(id)
            .append("=127.0.0.1:")
            .append(probe.getLocalPort());
      }
    }
    cluster = ClusterConfig.parse(spec.toString());
    for (int id : cluster.ids()) {
      start(id);
    }
  }

  private void start(int id) throws IOException {
    NodeRuntime.Settings settings = NodeRuntime.Settings.DEFAULTS.withSnapshotEvery(20);
    nodes.put(id, NodeRuntime.start(id, cluster, dir.resolve("node-" + id), settings));
  }

  private void stop(int id) {
    nodes.remove(id).close();
  }

  private int leader() throws Exception {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (System.nanoTime() < deadline) {
      for (int id : nodes.keySet()) {
        try {
          StatusReply status = KvClient.status(cluster, id, 200);
          if (status.role().equals("LEADER")) {
            return id;
          }
        } catch (IOException e) {
          // not answering yet
        }
      }
      Thread.sleep(20);
    }
    throw new AssertionError("no leader within 5 s");
  }

  @Test
  void aRealClusterServesWritesSurvivesALostLeaderAndKeepsData() throws Exception {
    startCluster();
    leader();
    try (KvClient client = new KvClient(cluster, "test-client", 300, 10_000)) {
      for (int i = 0; i < 50; i++) {
        client.put("k" + i, "v" + i);
      }
      assertThat(client.get("k7")).isEqualTo("v7");

      int oldLeader = leader();
      stop(oldLeader); // like a crash: only what was synced survives
      client.append("k7", "+after-failover");
      assertThat(client.get("k7")).isEqualTo("v7+after-failover");
      assertThat(leader()).isNotEqualTo(oldLeader);

      start(oldLeader); // restarts from its file: snapshot plus log
      for (int i = 50; i < 100; i++) {
        client.put("k" + i, "v" + i);
      }
      for (int i = 0; i < 100; i++) {
        assertThat(client.get("k" + i)).isEqualTo(i == 7 ? "v7+after-failover" : "v" + i);
      }
    }
  }

  @Test
  void withoutAMajorityWritesStopAndResumeWhenNodesReturn() throws Exception {
    startCluster();
    int leader = leader();
    try (KvClient client = new KvClient(cluster, "majority-client", 200, 1_500)) {
      client.put("before", "1");
      int follower = cluster.next(leader);
      stop(leader);
      stop(follower);
      assertThatThrownBy(() -> client.put("during", "2")).isInstanceOf(KvClient.Unavailable.class);
      start(leader);
      start(follower);
    }
    try (KvClient client = new KvClient(cluster, "after-client", 300, 10_000)) {
      client.put("after", "3");
      assertThat(client.get("before")).isEqualTo("1");
      assertThat(client.get("after")).isEqualTo("3");
    }
  }
}
