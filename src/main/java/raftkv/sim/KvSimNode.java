package raftkv.sim;

import java.util.ArrayList;
import java.util.List;
import raftkv.core.RaftNode;
import raftkv.kv.Envelope;
import raftkv.kv.KvServer;

/**
 * Plugs a {@link KvServer} (Raft plus the key-value store) into the {@link Simulator}. Created by
 * {@link KvCluster}.
 */
public final class KvSimNode implements Node, RaftHost {
  private final KvServer server;

  public KvSimNode(KvServer server) {
    this.server = server;
  }

  public KvServer server() {
    return server;
  }

  @Override
  public RaftNode raft() {
    return server.raft();
  }

  @Override
  public List<Outgoing> onMessage(int from, Object message, long now) {
    return toOutgoing(server.onMessage(from, message, now));
  }

  @Override
  public List<Outgoing> onTick(long now) {
    return toOutgoing(server.onTick(now));
  }

  @Override
  public Object traceState() {
    return RaftSimNode.stateOf(server.raft());
  }

  private static List<Outgoing> toOutgoing(List<Envelope> envelopes) {
    List<Outgoing> out = new ArrayList<>(envelopes.size());
    for (Envelope envelope : envelopes) {
      out.add(new Outgoing(envelope.to(), envelope.message()));
    }
    return out;
  }
}
