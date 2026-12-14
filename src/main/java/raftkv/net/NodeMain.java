package raftkv.net;

import java.nio.file.Path;
import java.util.TreeMap;

/**
 * Starts one RaftKV server process.
 *
 * <pre>
 *   java -cp 'lib/*' raftkv.net.NodeMain --id 0 \
 *       --cluster 0=127.0.0.1:7000,1=127.0.0.1:7001,2=127.0.0.1:7002 \
 *       --data data/node-0 [--snapshot-every 1000] [--max-batch 256] [--reconnect-max-ms 50]
 * </pre>
 *
 * Each option can also come from an environment variable ({@code RAFTKV_ID}, {@code
 * RAFTKV_CLUSTER}, {@code RAFTKV_DATA}, {@code RAFTKV_SNAPSHOT_EVERY}, {@code RAFTKV_MAX_BATCH},
 * {@code RAFTKV_RECONNECT_MAX_MS}), which is how docker-compose.yml configures its nodes. Started
 * by {@code scripts/cluster.sh}, Docker Compose and the benchmarks ({@code
 * raftkv.bench.LocalCluster}).
 */
public final class NodeMain {
  private NodeMain() {}

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = Options.parse(args);
    int id = Integer.parseInt(Options.require(options, "id", "RAFTKV_ID"));
    ClusterConfig cluster =
        ClusterConfig.parse(Options.require(options, "cluster", "RAFTKV_CLUSTER"));
    Path data = Path.of(Options.require(options, "data", "RAFTKV_DATA"));
    NodeRuntime.Settings defaults = NodeRuntime.Settings.DEFAULTS;
    NodeRuntime.Settings settings =
        new NodeRuntime.Settings(
            Long.parseLong(
                Options.optional(
                    options,
                    "snapshot-every",
                    "RAFTKV_SNAPSHOT_EVERY",
                    String.valueOf(defaults.snapshotEvery()))),
            Integer.parseInt(
                Options.optional(
                    options, "max-batch", "RAFTKV_MAX_BATCH", String.valueOf(defaults.maxBatch()))),
            Long.parseLong(
                Options.optional(
                    options,
                    "reconnect-max-ms",
                    "RAFTKV_RECONNECT_MAX_MS",
                    String.valueOf(defaults.reconnectMaxBackoffMillis()))));

    NodeRuntime runtime = NodeRuntime.start(id, cluster, data, settings);
    System.out.printf(
        "node %d listening on port %d; cluster %s; data in %s; %s%n",
        id, cluster.address(id).port(), cluster, data.toAbsolutePath(), settings);
    Runtime.getRuntime().addShutdownHook(new Thread(runtime::close, "shutdown"));
    runtime.awaitStop();
  }
}
