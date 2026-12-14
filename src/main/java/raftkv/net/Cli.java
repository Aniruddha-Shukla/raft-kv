package raftkv.net;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A small command-line client.
 *
 * <pre>
 *   java -cp 'lib/*' raftkv.net.Cli --cluster 0=127.0.0.1:7000,... put greeting hello
 *   ... get greeting | append greeting ", world" | delete greeting | status
 *   ... demo            write and read once a second, forever (the Docker Compose client)
 *   ... (no command)    read commands from standard input, one per line
 * </pre>
 *
 * The cluster can also come from {@code RAFTKV_CLUSTER}. Uses {@link KvClient}.
 */
public final class Cli {
  private Cli() {}

  public static void main(String[] args) throws Exception {
    TreeMap<String, String> options = Options.parse(args);
    ClusterConfig cluster =
        ClusterConfig.parse(Options.require(options, "cluster", "RAFTKV_CLUSTER"));
    String clientId = "cli-" + UUID.randomUUID().toString().substring(0, 8);
    try (KvClient client = new KvClient(cluster, clientId, 1_000, 10_000)) {
      String command = options.get("").trim();
      if (!command.isEmpty()) {
        System.exit(run(client, cluster, args(command)) ? 0 : 1);
      }
      BufferedReader stdin =
          new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
      System.out.println(
          "connected as " + clientId + "; commands: put, get, append, delete, status");
      String line;
      while ((line = stdin.readLine()) != null) {
        if (!line.isBlank()) {
          run(client, cluster, args(line.trim()));
        }
      }
    }
  }

  private static String[] args(String line) {
    return line.split("\\s+", 3); // the value (third part) may contain spaces
  }

  /** Runs one command and prints its result; returns false if it failed. */
  static boolean run(KvClient client, ClusterConfig cluster, String[] words) {
    try {
      switch (words[0]) {
        case "put" -> {
          client.put(words[1], words[2]);
          System.out.println("OK");
        }
        case "append" -> {
          client.append(words[1], words[2]);
          System.out.println("OK");
        }
        case "get" -> {
          String value = client.get(words[1]);
          System.out.println(value == null ? "(absent)" : value);
        }
        case "delete" -> {
          client.delete(words[1]);
          System.out.println("OK");
        }
        case "status" -> printStatus(cluster);
        case "demo" -> demo(client, cluster);
        default -> {
          System.out.println("unknown command: " + words[0]);
          return false;
        }
      }
      return true;
    } catch (ArrayIndexOutOfBoundsException e) {
      System.out.println("usage: put KEY VALUE | append KEY VALUE | get KEY | delete KEY | status");
      return false;
    } catch (KvClient.Unavailable e) {
      System.out.println("UNAVAILABLE: " + e.getMessage());
      return false;
    }
  }

  private static void printStatus(ClusterConfig cluster) {
    for (int id : cluster.ids()) {
      try {
        StatusReply s = KvClient.status(cluster, id, 500);
        System.out.printf(
            "node %d: %-9s term %d, leader %s, last index %d, commit %d, applied %d, snapshot %d%n",
            id,
            s.role(),
            s.term(),
            s.leaderId(),
            s.lastIndex(),
            s.commitIndex(),
            s.lastApplied(),
            s.snapshotIndex());
      } catch (IOException e) {
        System.out.printf("node %d: down (%s)%n", id, e.getMessage());
      }
    }
  }

  /** Appends a counter to one key and reads it back, once a second, printing who answered. */
  private static void demo(KvClient client, ClusterConfig cluster) {
    printStatus(cluster);
    for (long i = 1; ; i++) {
      try {
        client.put("demo-counter", Long.toString(i));
        String value = client.get("demo-counter");
        System.out.printf(
            "write %d ok, read back %s (leader: node %d, retries so far: %d)%n",
            i, value, client.lastServedBy(), client.retries());
      } catch (KvClient.Unavailable e) {
        System.out.println("write " + i + " failed: " + e.getMessage());
      }
      try {
        Thread.sleep(1_000);
      } catch (InterruptedException e) {
        return;
      }
    }
  }
}
