package raftkv.kv;

import java.util.ArrayList;
import java.util.List;

/**
 * The record of every client operation in a run: when it was invoked, when (and if) it returned,
 * and what it returned. This is the input of the linearizability checker (Phase 6).
 *
 * <p>Filled in by the simulated clients. Besides simulated times it keeps an {@code order}: a
 * counter that grows with every invocation and return. The simulator is single-threaded, so this
 * order is a strict total order of events that agrees with time, and it separates two events in the
 * same millisecond.
 */
public final class History {

  /**
   * One client operation.
   *
   * @param returned false if the client never got an answer (the operation may or may not have
   *     taken effect)
   * @param output the value a GET returned (null if absent); null for other operations
   */
  public record Operation(
      int id,
      String clientId,
      Op op,
      String key,
      String input,
      long invokeOrder,
      long invokeTime,
      boolean returned,
      long returnOrder,
      long returnTime,
      String output) {

    Operation completed(long order, long time, String result) {
      return new Operation(
          id, clientId, op, key, input, invokeOrder, invokeTime, true, order, time, result);
    }
  }

  private final List<Operation> operations = new ArrayList<>();
  private long order = 0;

  /** Records that a client started an operation; returns its id. */
  public int invoke(String clientId, Op op, String key, String input, long time) {
    int id = operations.size();
    order++;
    operations.add(new Operation(id, clientId, op, key, input, order, time, false, 0, 0, null));
    return id;
  }

  /** Records that operation {@code id} returned {@code output}. */
  public void complete(int id, String output, long time) {
    order++;
    operations.set(id, operations.get(id).completed(order, time, output));
  }

  /** Every operation so far, in invocation order. */
  public List<Operation> operations() {
    return List.copyOf(operations);
  }

  /** How many operations returned. */
  public long completedCount() {
    return operations.stream().filter(Operation::returned).count();
  }
}
