package raftkv.net;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import org.junit.jupiter.api.Test;
import raftkv.core.RequestVote;

/**
 * {@link PeerLink} against a fake peer (a plain server socket). Regression test for BUILD_LOG Phase
 * 8, bug 7: when the peer's process dies, the link must reconnect by itself, so the next message
 * (in the failover benchmark, a vote request) goes to the new process instead of being written into
 * the dead connection and lost.
 */
class PeerLinkTest {

  @Test
  void reconnectsAsSoonAsThePeerClosesTheConnection() throws Exception {
    try (ServerSocket peer = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
      peer.setSoTimeout(5_000); // accept() fails the test instead of hanging
      PeerLink link =
          new PeerLink(
              0,
              1,
              new ClusterConfig.Address(
                  InetAddress.getLoopbackAddress().getHostAddress(), peer.getLocalPort()),
              50);
      link.start();
      try {
        // First connection: the link says hello; then the peer "dies" without a word.
        try (Socket first = peer.accept()) {
          assertThat(readMessage(input(first))).isEqualTo(new Hello(Hello.PEER, 0));
        }

        // Nothing has been sent since, yet the link must come back on its own.
        try (Socket second = peer.accept()) {
          DataInputStream in = input(second);
          assertThat(readMessage(in)).isEqualTo(new Hello(Hello.PEER, 0));

          RequestVote vote = new RequestVote(7, 0, 42, 6);
          link.send(WireCodec.encode(vote));
          assertThat(readMessage(in)).isEqualTo(vote);
        }
      } finally {
        link.close();
      }
    }
  }

  private static DataInputStream input(Socket socket) throws IOException {
    socket.setSoTimeout(5_000); // a read fails the test instead of hanging
    return new DataInputStream(new BufferedInputStream(socket.getInputStream()));
  }

  private static Object readMessage(DataInputStream in) throws IOException {
    return WireCodec.decode(Frames.read(in));
  }
}
