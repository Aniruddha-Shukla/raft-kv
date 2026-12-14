package raftkv.kv;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;
import raftkv.core.Applied;
import raftkv.core.Mutation;
import raftkv.core.Output;
import raftkv.core.ProposeResult;
import raftkv.core.RaftConfig;
import raftkv.core.RaftMessage;
import raftkv.core.RaftNode;
import raftkv.core.RandomSource;
import raftkv.core.Role;
import raftkv.core.Send;
import raftkv.storage.Storage;

/**
 * One key-value server: a {@link RaftNode} replicating a {@link KvStateMachine}, plus the client
 * side of the protocol. Deterministic, like the core.
 *
 * <p>Both runtimes drive this class: the simulator ({@code raftkv.sim.KvSimNode}) and the TCP node
 * process ({@code raftkv.net}). It receives Raft messages from other servers and {@link
 * ClientRequest}s from clients, and returns {@link Envelope}s to send.
 *
 * <p>Every request, reads included, goes through the log (ADR 0008): the leader proposes it, and
 * whichever server applies it while the client is waiting for that server sends the {@link
 * ClientReply}. A server that is not leader answers at once with a hint.
 */
public final class KvServer {

  /** A client waiting on this server for the result of request {@code sequence}. */
  private record Waiting(long sequence, int clientNode) {}

  private final RaftNode raft;
  private final KvStateMachine stateMachine;
  private final Consumer<Applied> appliedObserver;
  private final TreeMap<String, Waiting> waiting = new TreeMap<>();
  private final boolean serveReadsLocally; // a deliberate bug for the mutation tests only

  /**
   * @param appliedObserver told about every applied entry (the simulator's safety checker uses it);
   *     pass {@code applied -> {}} if nobody needs it
   */
  public KvServer(
      RaftConfig config,
      Storage storage,
      RandomSource random,
      KvStateMachine stateMachine,
      Consumer<Applied> appliedObserver,
      long now) {
    this.stateMachine = stateMachine;
    this.appliedObserver = appliedObserver;
    this.raft = new RaftNode(config, storage, random, stateMachine, now);
    this.serveReadsLocally = config.has(Mutation.SERVE_READS_LOCALLY);
  }

  /** Handles a Raft message from another server or a request from a client. */
  public List<Envelope> onMessage(int from, Object message, long now) {
    return switch (message) {
      case RaftMessage raftMessage -> deliver(raft.onMessage(from, raftMessage, now));
      case ClientRequest request -> handleClientRequest(from, request, now);
      default -> throw new IllegalArgumentException("unexpected message " + message);
    };
  }

  /** Called regularly; drives Raft's timers. */
  public List<Envelope> onTick(long now) {
    return deliver(raft.onTick(now));
  }

  private List<Envelope> handleClientRequest(int clientNode, ClientRequest request, long now) {
    KvCommand command = request.command();
    if (serveReadsLocally && command.op() == Op.GET && raft.role() == Role.LEADER) {
      // The bug: this server may no longer be leader, or may not have applied every committed
      // write yet. The correct path below puts the read in the log (ADR 0008).
      String value = stateMachine.get(command.key());
      return List.of(
          new Envelope(
              clientNode,
              new ClientReply(command.clientId(), command.sequence(), true, value, null)));
    }
    ProposeResult result = raft.propose(KvCodec.encode(command), now);
    if (!result.accepted()) {
      ClientReply notLeader =
          new ClientReply(command.clientId(), command.sequence(), false, null, result.leaderHint());
      return List.of(new Envelope(clientNode, notLeader));
    }
    // The client waits here until the entry is applied. A newer request from the same client
    // replaces the older one: a client has at most one request outstanding.
    waiting.put(command.clientId(), new Waiting(command.sequence(), clientNode));
    return deliver(result.output());
  }

  /** Turns Raft's output into envelopes, answering clients whose requests were just applied. */
  private List<Envelope> deliver(Output output) {
    List<Envelope> out = new ArrayList<>();
    for (Send send : output.messages()) {
      out.add(new Envelope(send.to(), send.message()));
    }
    for (Applied applied : output.applied()) {
      appliedObserver.accept(applied);
      KvCommand command = KvCodec.decode(applied.entry().command());
      Waiting client = waiting.get(command.clientId());
      if (client != null && client.sequence() == command.sequence()) {
        waiting.remove(command.clientId());
        ClientReply done =
            new ClientReply(command.clientId(), command.sequence(), true, applied.result(), null);
        out.add(new Envelope(client.clientNode(), done));
      }
    }
    return out;
  }

  public RaftNode raft() {
    return raft;
  }

  public KvStateMachine stateMachine() {
    return stateMachine;
  }
}
