package raftkv.chaos;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import raftkv.check.ChaosRun;
import raftkv.check.InvariantViolation;
import raftkv.check.LinearizabilityChecker;
import raftkv.check.SafetyChecker;
import raftkv.core.RaftNode;
import raftkv.core.Role;
import raftkv.sim.KvCluster;
import raftkv.sim.NetworkConfig;
import raftkv.sim.SimKvClient;
import raftkv.sim.Trace;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Records the visualizer's example traces into {@code visualizer/traces/}, plus the {@code
 * index.json} the page reads to list them. Started by {@code ./gradlew demoTraces}.
 *
 * <ul>
 *   <li>{@code election.jsonl}: three servers and one client, no faults: the first election and a
 *       few replicated writes.
 *   <li>{@code partition-5-nodes.jsonl}: five servers; the leader and one follower are cut off from
 *       the other three and the clients; the majority elects a new leader and keeps serving; after
 *       the partition heals, the old leader steps down.
 *   <li>{@code mutation-forget-vote.jsonl}: chaos seed 282 with the {@code forget-vote} mutation (a
 *       server forgets its vote when it restarts): two leaders in one term, caught by the Election
 *       Safety check.
 * </ul>
 *
 * <p>Every run is a deterministic simulation, so running this again writes the same files. Each
 * description in {@code index.json} is built from what happened in the run, not written by hand.
 */
public final class DemoTraces {
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final NetworkConfig QUIET_NETWORK = new NetworkConfig(2, 10, 0.0, 0.0, 0.0);
  private static final long MUTATION_SEED = 282;
  private static final String MUTATION = "forget-vote";

  private DemoTraces() {}

  public static void main(String[] args) throws IOException {
    Path dir = Path.of(args.length > 0 ? args[0] : "visualizer/traces");
    Files.createDirectories(dir);
    ArrayNode index = JSON.createArrayNode();
    index.add(election(dir.resolve("election.jsonl")));
    index.add(partition(dir.resolve("partition-5-nodes.jsonl")));
    index.add(mutation(dir.resolve("mutation-forget-vote.jsonl")));
    Files.writeString(
        dir.resolve("index.json"),
        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(index) + "\n");
    for (var entry : index) {
      Path file = dir.resolve(entry.get("file").asString());
      System.out.printf("%s: %,d bytes%n", file, Files.size(file));
    }
  }

  /** Three servers, one client, no faults, two simulated seconds. */
  private static ObjectNode election(Path file) throws IOException {
    try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      Trace trace = Trace.writingTo(out);
      KvCluster cluster = newCluster(1, 3, 1, trace, 12);
      String failure = runAndCatch(cluster, 2_000);
      String verdict = finish(cluster, trace, failure);
      RaftNode leader = leaderOf(cluster);
      long lowestCommit = Long.MAX_VALUE;
      for (int id : cluster.serverIds()) {
        lowestCommit = Math.min(lowestCommit, cluster.raft(id).commitIndex());
      }
      return entry(
          file,
          "Leader election (3 servers)",
          "Three servers start as followers; the first whose election timeout runs out becomes a"
              + " candidate and asks for votes. Server "
              + leader.id()
              + " is leader in term "
              + leader.currentTerm()
              + (leader.currentTerm() == 1 ? " (the first election succeeded)" : "")
              + ". At the end the leader has committed up to index "
              + leader.commitIndex()
              + " and every server up to at least "
              + lowestCommit
              + ". "
              + verdict);
    }
  }

  /** Five servers; the leader and one follower are cut off for 2 s, then the network heals. */
  private static ObjectNode partition(Path file) throws IOException {
    try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      Trace trace = Trace.writingTo(out);
      KvCluster cluster = newCluster(2, 5, 2, trace, 40);
      String failure = runAndCatch(cluster, 1_500);
      RaftNode oldLeader = leaderOf(cluster);
      int oldId = oldLeader.id();
      long oldTerm = oldLeader.currentTerm();

      // Minority: the leader and the next server. Majority: the other three and every client.
      List<Integer> minority = new ArrayList<>();
      List<Integer> majority = new ArrayList<>();
      List<Integer> servers = cluster.serverIds();
      int partner = servers.get((servers.indexOf(oldId) + 1) % servers.size());
      for (int id : servers) {
        (id == oldId || id == partner ? minority : majority).add(id);
      }
      majority.addAll(cluster.clientIds());
      cluster.sim().network().partition(List.of(minority, majority));
      cluster.sim().note("partition " + minority + " | " + majority);
      long partitionAt = cluster.sim().now();
      long oldCommitAtPartition = oldLeader.commitIndex();

      if (failure == null) {
        failure = runAndCatch(cluster, 2_000);
      }
      RaftNode newLeader = leaderAmong(cluster, majority);
      long oldCommitAtHeal = cluster.raft(oldId).commitIndex();
      cluster.sim().network().heal();
      cluster.sim().note("heal");
      long healAt = cluster.sim().now();
      if (failure == null) {
        failure = runAndCatch(cluster, 1_000);
      }
      String verdict = finish(cluster, trace, failure);
      return entry(
          file,
          "Partition and leader change (5 servers)",
          "Server "
              + oldId
              + " leads term "
              + oldTerm
              + ". At "
              + partitionAt
              + " ms it and server "
              + partner
              + " are cut off from the other three servers and the clients. The majority side"
              + " elects server "
              + newLeader.id()
              + " in term "
              + newLeader.currentTerm()
              + " and keeps serving (commit index "
              + newLeader.commitIndex()
              + " when the partition heals); the old leader's commit index goes from "
              + oldCommitAtPartition
              + " to "
              + oldCommitAtHeal
              + " while it is cut off. At "
              + healAt
              + " ms the partition heals and server "
              + oldId
              + " learns the higher term and steps down (it is "
              + cluster.raft(oldId).role()
              + " at the end). "
              + verdict);
    }
  }

  /** A chaos seed whose run the checker fails because of a deliberately broken server. */
  private static ObjectNode mutation(Path file) throws IOException {
    ChaosRun.Outcome outcome;
    try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      outcome = ChaosRun.run(MUTATION_SEED, KvCluster.Bugs.named(MUTATION), Trace.writingTo(out));
    }
    if (outcome.failureKind() == ChaosRun.FailureKind.NONE) {
      throw new IllegalStateException("seed " + MUTATION_SEED + " no longer catches " + MUTATION);
    }
    return entry(
        file,
        "Mutation caught: a server forgets its vote",
        "Chaos seed "
            + MUTATION_SEED
            + " run with the "
            + MUTATION
            + " mutation: a server does not save its vote before answering, so after a crash"
            + " it can vote twice in the same term. Scenario: "
            + outcome.scenario().describe()
            + ". "
            + twoLeadersInOneTerm(file)
            + " The checker stops the run: "
            + outcome.failure()
            + ".");
  }

  /**
   * Reads a trace back and says when each server first became leader of the first term that had two
   * leaders. Election Safety is about the whole run, not one moment, so the replay alone (which
   * shows one moment) does not make this obvious.
   */
  private static String twoLeadersInOneTerm(Path file) throws IOException {
    TreeMap<Long, TreeMap<Integer, Long>> firstLeaderTime = new TreeMap<>(); // term -> node -> t
    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      JsonNode event = JSON.readTree(line);
      if (!event.get("e").asString().equals("state")) {
        continue;
      }
      JsonNode state = event.get("state");
      if (state.get("role").asString().equals("LEADER")) {
        firstLeaderTime
            .computeIfAbsent(state.get("term").asLong(), term -> new TreeMap<>())
            .putIfAbsent(event.get("node").asInt(), event.get("t").asLong());
      }
    }
    for (var term : firstLeaderTime.entrySet()) {
      if (term.getValue().size() >= 2) {
        StringBuilder text = new StringBuilder("In term " + term.getKey() + ",");
        String separator = " ";
        List<Map.Entry<Integer, Long>> inTimeOrder = new ArrayList<>(term.getValue().entrySet());
        inTimeOrder.sort(Map.Entry.comparingByValue());
        for (var leader : inTimeOrder) {
          text.append(separator)
              .append("server ")
              .append(leader.getKey())
              .append(" became leader at t=")
              .append(leader.getValue())
              .append(" ms");
          separator = " and ";
        }
        return text.append(" (drag the slider to each time to see it).").toString();
      }
    }
    return "";
  }

  private static KvCluster newCluster(
      long seed, int servers, int clients, Trace trace, int operationsPerClient) {
    SimKvClient.Settings settings =
        new SimKvClient.Settings(operationsPerClient, 300, 150, List.of("k0", "k1"), false);
    KvCluster cluster =
        new KvCluster(
            seed, servers, clients, QUIET_NETWORK, trace, settings, KvCluster.Bugs.none());
    new SafetyChecker().attachTo(cluster);
    return cluster;
  }

  /** Runs the simulation; returns the invariant violation's message, or null if none. */
  private static String runAndCatch(KvCluster cluster, long millis) {
    try {
      cluster.sim().runFor(millis);
      return null;
    } catch (InvariantViolation e) {
      return e.getMessage();
    }
  }

  /** Checks the history, writes the verdict line, and returns it as a sentence. */
  private static String finish(KvCluster cluster, Trace trace, String invariantFailure) {
    long now = cluster.sim().now();
    if (invariantFailure != null) {
      ChaosRun.recordVerdict(trace, now, ChaosRun.FailureKind.INVARIANT, invariantFailure);
      return "Checker: " + invariantFailure;
    }
    var operations = cluster.history().operations();
    LinearizabilityChecker.Result result = LinearizabilityChecker.check(operations);
    if (!result.isLinearizable()) {
      throw new IllegalStateException("demo run is not linearizable: " + result.explanation());
    }
    String detail =
        "every invariant held and the history of "
            + operations.size()
            + " operations is linearizable";
    ChaosRun.recordVerdict(trace, now, ChaosRun.FailureKind.NONE, detail);
    return "Checker: " + detail + ".";
  }

  private static RaftNode leaderOf(KvCluster cluster) {
    return leaderAmong(cluster, cluster.serverIds());
  }

  /** The leader with the highest term among these nodes (clients in the list are skipped). */
  private static RaftNode leaderAmong(KvCluster cluster, List<Integer> nodes) {
    RaftNode best = null;
    for (int id : nodes) {
      if (!cluster.serverIds().contains(id)) {
        continue;
      }
      RaftNode raft = cluster.raft(id);
      if (raft.role() == Role.LEADER && (best == null || raft.currentTerm() > best.currentTerm())) {
        best = raft;
      }
    }
    if (best == null) {
      throw new IllegalStateException("no leader among " + nodes);
    }
    return best;
  }

  private static ObjectNode entry(Path file, String title, String description) {
    ObjectNode entry = JSON.createObjectNode();
    entry.put("file", file.getFileName().toString());
    entry.put("title", title);
    entry.put("description", description);
    return entry;
  }
}
