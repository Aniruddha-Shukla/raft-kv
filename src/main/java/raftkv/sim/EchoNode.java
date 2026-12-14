package raftkv.sim;

import java.util.ArrayList;
import java.util.List;

/**
 * A toy protocol used only to test the simulator itself: every {@code pingIntervalMillis} each node
 * sends a {@link Ping} to every peer, and answers every ping with a {@link Pong}.
 *
 * <p>Created by the simulator tests. It counts what it receives so tests can see what the network
 * delivered.
 */
public final class EchoNode implements Node {
  /** A ping carrying the sender's running number. */
  public record Ping(int number) {}

  /** The answer to a ping, echoing its number. */
  public record Pong(int number) {}

  private final List<Integer> peers;
  private final long pingIntervalMillis;
  private long nextPingAt = 0;
  private int pingsSent = 0;
  private int pingsReceived = 0;
  private int pongsReceived = 0;

  public EchoNode(List<Integer> peers, long pingIntervalMillis) {
    this.peers = List.copyOf(peers);
    this.pingIntervalMillis = pingIntervalMillis;
  }

  @Override
  public List<Outgoing> onTick(long now) {
    List<Outgoing> out = new ArrayList<>();
    if (now >= nextPingAt) {
      for (int peer : peers) {
        pingsSent++;
        out.add(new Outgoing(peer, new Ping(pingsSent)));
      }
      nextPingAt = now + pingIntervalMillis;
    }
    return out;
  }

  @Override
  public List<Outgoing> onMessage(int from, Object message, long now) {
    if (message instanceof Ping ping) {
      pingsReceived++;
      return List.of(new Outgoing(from, new Pong(ping.number())));
    }
    if (message instanceof Pong) {
      pongsReceived++;
    }
    return List.of();
  }

  public int pingsSent() {
    return pingsSent;
  }

  public int pingsReceived() {
    return pingsReceived;
  }

  public int pongsReceived() {
    return pongsReceived;
  }
}
