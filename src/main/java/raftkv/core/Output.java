package raftkv.core;

import java.util.List;

/**
 * Everything a {@link RaftNode} wants done after handling one input: messages to send and the
 * entries it applied to the state machine. By the time an Output is returned, everything it depends
 * on is already in durable storage.
 */
public record Output(List<Send> messages, List<Applied> applied) {
  public Output {
    messages = List.copyOf(messages);
    applied = List.copyOf(applied);
  }
}
