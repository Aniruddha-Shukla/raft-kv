package raftkv.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import raftkv.net.KvClient;
import raftkv.net.Options;
import raftkv.net.StatusReply;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Phase 8 acceptance check with real processes and SIGKILL:
 *
 * <ol>
 *   <li>write 500 keys to a 3-node cluster;
 *   <li>kill each follower in turn and write 100 keys while it is down; restart it and let it catch
 *       up;
 *   <li>kill the leader: writes go on (500 more), every earlier write is still readable;
 *   <li>kill a second node: writes stop (the client gets no answer within 3 s);
 *   <li>restart both: writes resume (500 more);
 *   <li>kill all three at once and restart them: every acknowledged write is still there.
 * </ol>
 *
 * Nodes snapshot every 100 entries, so restarts load a snapshot plus a log suffix. Exits 1 if any
 * step fails. Run with {@code ./gradlew clusterCheck}; results in {@code run/cluster-check.json}
 * (git-ignored scratch), or in the file given with {@code -Pout}: {@code scripts/run-benchmarks.sh}
 * writes the committed {@code bench/results/cluster-check.json}.
 */
public final class ClusterCheck {
  private static final int KEYS_PER_STEP = 500;

  private final LocalCluster cluster;
  private final TreeMap<String, String> acknowledged = new TreeMap<>();
  private final ArrayNode steps = Results.JSON.createArrayNode();
  private boolean allPassed = true;

  private ClusterCheck(LocalCluster cluster) {
    this.cluster = cluster;
  }

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = Options.parse(args);
    int port = Integer.parseInt(options.getOrDefault("port", "17300"));
    String out = options.getOrDefault("out", Results.SCRATCH_DIR + "cluster-check.json");
    boolean passed;
    ObjectNode result = Results.newResult("cluster-check");
    try (LocalCluster cluster = new LocalCluster("cluster-check", 3, port, 100)) {
      ClusterCheck check = new ClusterCheck(cluster);
      check.run();
      passed = check.allPassed;
      result.put("nodes", 3);
      result.put("snapshot_every_entries", 100);
      result.put("acknowledged_writes", check.acknowledged.size());
      result.put("passed", passed);
      result.set("steps", check.steps);
    }
    Results.write(result, out);
    System.out.println(passed ? "CLUSTER CHECK PASSED" : "CLUSTER CHECK FAILED");
    System.exit(passed ? 0 : 1);
  }

  private void run() throws Exception {
    cluster.startAll();
    int leader = cluster.awaitLeader(20_000);
    try (KvClient client = new KvClient(cluster.config(), "check-writer", 500, 15_000)) {
      long t = System.nanoTime();
      writeBatch(client, 0);
      record("write 500 keys with 3 nodes up", true, t, "leader was node " + leader);

      // Followers first (the leader is killed in the next step), one at a time.
      t = System.nanoTime();
      StringBuilder rotation = new StringBuilder();
      boolean allWereFollowers = true;
      int leaderBefore = cluster.awaitLeader(10_000);
      for (int id : cluster.config().ids()) {
        if (id == leaderBefore) {
          continue;
        }
        boolean isFollower = id != cluster.awaitLeader(10_000);
        allWereFollowers &= isFollower;
        cluster.kill(id);
        writeKeys(client, "down-" + id, 100);
        cluster.start(id);
        cluster.awaitCaughtUp(30_000);
        rotation
            .append(rotation.isEmpty() ? "" : "; ")
            .append("node ")
            .append(id)
            .append(isFollower ? " (follower)" : " (leader, unexpectedly)")
            .append(" down: 100 writes ok");
      }
      boolean rotationRead = readAll(client);
      record(
          "kill each follower in turn; write 100 keys while it is down; restart it",
          rotationRead && allWereFollowers,
          t,
          rotation
              + "; leader before: node "
              + leaderBefore
              + ", after: node "
              + cluster.awaitLeader(10_000)
              + "; all "
              + acknowledged.size()
              + " keys read back");

      t = System.nanoTime();
      leader = cluster.awaitLeader(10_000);
      cluster.kill(leader);
      writeBatch(client, 1);
      boolean allRead = readAll(client);
      int newLeader = cluster.awaitLeader(10_000);
      record(
          "kill the leader (node " + leader + "); write 500 more; read all",
          allRead && newLeader != leader,
          t,
          "new leader node " + newLeader + "; all " + acknowledged.size() + " keys read back");

      t = System.nanoTime();
      int second = newLeader;
      cluster.kill(second);
      boolean refused;
      try (KvClient minorityClient = new KvClient(cluster.config(), "check-minority", 300, 3_000)) {
        minorityClient.put("written-without-majority", "x");
        refused = false;
      } catch (KvClient.Unavailable e) {
        refused = true;
      }
      record(
          "kill a second node (node " + second + "); try one write",
          refused,
          t,
          refused
              ? "no acknowledgement within 3 s, as expected with 1 of 3 nodes up"
              : "a write was acknowledged without a majority");

      t = System.nanoTime();
      cluster.start(leader);
      cluster.start(second);
      writeBatch(client, 2);
      cluster.awaitCaughtUp(30_000);
      record(
          "restart both; write 500 more; all nodes catch up",
          true,
          t,
          describe(cluster.statuses()));
    }

    long t = System.nanoTime();
    for (int id : cluster.config().ids()) {
      cluster.kill(id);
    }
    cluster.startAll();
    cluster.awaitLeader(20_000);
    try (KvClient reader = new KvClient(cluster.config(), "check-reader", 500, 15_000)) {
      boolean allRead = readAll(reader);
      cluster.awaitCaughtUp(30_000);
      record(
          "kill all three at once; restart; read every acknowledged write",
          allRead,
          t,
          acknowledged.size() + " keys checked; " + describe(cluster.statuses()));
    }
  }

  private void writeBatch(KvClient client, int batch) {
    writeKeys(client, String.valueOf(batch), KEYS_PER_STEP);
  }

  private void writeKeys(KvClient client, String prefix, int count) {
    for (int i = 0; i < count; i++) {
      String key = "key-" + prefix + "-" + i;
      String value = "value-" + prefix + "-" + i;
      client.put(key, value);
      acknowledged.put(key, value);
    }
  }

  private boolean readAll(KvClient client) {
    List<String> wrong = new ArrayList<>();
    for (var entry : acknowledged.entrySet()) {
      String value = client.get(entry.getKey());
      if (!entry.getValue().equals(value)) {
        wrong.add(entry.getKey() + "=" + value);
      }
    }
    if (!wrong.isEmpty()) {
      System.out.println("WRONG VALUES: " + wrong.subList(0, Math.min(10, wrong.size())));
    }
    return wrong.isEmpty();
  }

  private static String describe(TreeMap<Integer, StatusReply> statuses) {
    StringBuilder text = new StringBuilder();
    for (StatusReply s : statuses.values()) {
      text.append(text.isEmpty() ? "" : "; ")
          .append("node ")
          .append(s.nodeId())
          .append(' ')
          .append(s.role())
          .append(" applied ")
          .append(s.lastApplied())
          .append(" snapshot ")
          .append(s.snapshotIndex());
    }
    return text.toString();
  }

  private void record(String step, boolean passed, long startNanos, String detail) {
    allPassed &= passed;
    double seconds = Math.round((System.nanoTime() - startNanos) / 1e7) / 100.0;
    System.out.printf("[%s] %s (%.2f s): %s%n", passed ? "PASS" : "FAIL", step, seconds, detail);
    ObjectNode entry = steps.addObject();
    entry.put("step", step);
    entry.put("passed", passed);
    entry.put("seconds", seconds);
    entry.put("detail", detail);
  }
}
