package raftkv.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records the visualizer's demo traces into a temporary folder and checks them: they match the
 * committed copies in {@code visualizer/traces/} (so those are current and the recording is
 * deterministic), each stays under 1 MB, and each shows what its description promises.
 */
class DemoTracesTest {
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final Path COMMITTED = Path.of("visualizer/traces");
  private static final long ONE_MEGABYTE = 1_000_000;

  @TempDir Path dir;

  @Test
  void recordedTracesMatchTheCommittedOnesAndShowWhatTheyDescribe() throws IOException {
    DemoTraces.main(new String[] {dir.toString()});

    List<String> files = new ArrayList<>();
    for (JsonNode entry : JSON.readTree(Files.readString(dir.resolve("index.json")))) {
      files.add(entry.get("file").asString());
    }
    assertThat(files)
        .containsExactly("election.jsonl", "partition-5-nodes.jsonl", "mutation-forget-vote.jsonl");
    for (String file : files) {
      assertThat(Files.size(dir.resolve(file))).as(file).isLessThan(ONE_MEGABYTE);
      assertThat(Files.readString(dir.resolve(file)))
          .as(file + " is current (run ./gradlew demoTraces)")
          .isEqualTo(Files.readString(COMMITTED.resolve(file)));
    }
    assertThat(Files.readString(dir.resolve("index.json")))
        .isEqualTo(Files.readString(COMMITTED.resolve("index.json")));

    assertThat(lastEvent(dir.resolve("election.jsonl")).get("verdict").asString()).isEqualTo("OK");

    // Acceptance check 1 of Phase 9: five servers, a partition, a heal, and a leader change.
    Path partition = dir.resolve("partition-5-nodes.jsonl");
    assertThat(serversIn(partition)).hasSize(5);
    assertThat(notes(partition)).hasSize(2);
    assertThat(notes(partition).get(0)).startsWith("partition [");
    assertThat(notes(partition).get(1)).isEqualTo("heal");
    assertThat(leadersIn(partition)).hasSizeGreaterThanOrEqualTo(2);
    assertThat(lastEvent(partition).get("verdict").asString()).isEqualTo("OK");

    JsonNode caught = lastEvent(dir.resolve("mutation-forget-vote.jsonl"));
    assertThat(caught.get("verdict").asString()).isEqualTo("INVARIANT");
    assertThat(caught.get("detail").asString()).startsWith("Election Safety violated");
  }

  private static List<JsonNode> events(Path file) throws IOException {
    List<JsonNode> events = new ArrayList<>();
    for (String line : Files.readAllLines(file)) {
      events.add(JSON.readTree(line));
    }
    return events;
  }

  private static JsonNode lastEvent(Path file) throws IOException {
    List<JsonNode> events = events(file);
    JsonNode last = events.get(events.size() - 1);
    assertThat(last.get("e").asString()).isEqualTo("check");
    return last;
  }

  private static TreeSet<Integer> serversIn(Path file) throws IOException {
    TreeSet<Integer> servers = new TreeSet<>();
    for (JsonNode event : events(file)) {
      if (event.get("e").asString().equals("state")) {
        servers.add(event.get("node").asInt());
      }
    }
    return servers;
  }

  private static List<String> notes(Path file) throws IOException {
    List<String> notes = new ArrayList<>();
    for (JsonNode event : events(file)) {
      if (event.get("e").asString().equals("note")) {
        notes.add(event.get("text").asString());
      }
    }
    return notes;
  }

  /** Each server that was leader at some point, as "node@term". */
  private static TreeSet<String> leadersIn(Path file) throws IOException {
    TreeSet<String> leaders = new TreeSet<>();
    for (JsonNode event : events(file)) {
      if (event.get("e").asString().equals("state")
          && event.get("state").get("role").asString().equals("LEADER")) {
        leaders.add(event.get("node").asInt() + "@" + event.get("state").get("term").asLong());
      }
    }
    return leaders;
  }
}
