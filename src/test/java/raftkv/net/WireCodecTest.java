package raftkv.net;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import raftkv.core.AppendEntries;
import raftkv.core.AppendEntriesReply;
import raftkv.core.InstallSnapshot;
import raftkv.core.InstallSnapshotReply;
import raftkv.core.LogEntry;
import raftkv.core.RequestVote;
import raftkv.core.RequestVoteReply;
import raftkv.kv.ClientReply;
import raftkv.kv.ClientRequest;
import raftkv.kv.KvCommand;
import raftkv.kv.Op;

/** The wire format (ADR 0011): every message survives encode and decode; frames and limits. */
class WireCodecTest {

  @Test
  void everyMessageTypeRoundTrips() {
    List<Object> messages =
        List.of(
            new RequestVote(3, 1, 10, 2),
            new RequestVoteReply(3, true),
            new AppendEntries(4, 0, 9, 3, List.of(new LogEntry(4, 10, "{\"op\":\"PUT\"} ✓")), 8),
            new AppendEntriesReply(4, false, 0, 3, 7),
            new InstallSnapshot(5, 2, 100, 4, "{\"data\":{}}"),
            new InstallSnapshotReply(5, 100),
            new ClientRequest(new KvCommand("c1", 7, Op.APPEND, "k", "v,")),
            new ClientReply("c1", 7, false, null, 2),
            new Hello(Hello.PEER, 1),
            new StatusRequest(),
            new StatusReply(0, "LEADER", 5, 0, 120, 119, 119, 100));
    for (Object message : messages) {
      assertThat(WireCodec.decode(WireCodec.encode(message))).isEqualTo(message);
    }
  }

  @Test
  void unknownTypesAndGarbageAreRefused() {
    assertThatThrownBy(() -> WireCodec.encode("a string"))
        .isInstanceOf(IllegalArgumentException.class);
    byte[] unknown = "{\"type\":\"ProcessBuilder\",\"body\":{}}".getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> WireCodec.decode(unknown))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> WireCodec.decode("not json".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void framesSeparateMessagesOnAStream() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    Frames.write(out, new byte[] {1, 2, 3});
    Frames.write(out, new byte[0]);
    Frames.write(out, new byte[] {4});
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    assertThat(Frames.read(in)).containsExactly(1, 2, 3);
    assertThat(Frames.read(in)).isEmpty();
    assertThat(Frames.read(in)).containsExactly(4);
    assertThat(Frames.read(in)).isNull(); // clean end of stream
  }

  @Test
  void anAbsurdFrameLengthIsRefused() {
    byte[] hugeLength = {0x7f, 0, 0, 0};
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(hugeLength));
    assertThatThrownBy(() -> Frames.read(in)).hasMessageContaining("bad frame length");
  }

  @Test
  void clusterConfigParsesAndWrapsAround() {
    ClusterConfig cluster = ClusterConfig.parse("0=127.0.0.1:7000, 1=node1:7000,2=node2:7001");
    assertThat(cluster.ids()).containsExactly(0, 1, 2);
    assertThat(cluster.address(1)).isEqualTo(new ClusterConfig.Address("node1", 7000));
    assertThat(cluster.next(2)).isZero();
    assertThat(ClusterConfig.parse(cluster.toString())).isEqualTo(cluster);
  }
}
