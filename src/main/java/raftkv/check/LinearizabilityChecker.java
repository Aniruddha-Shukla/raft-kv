package raftkv.check;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import raftkv.kv.History;
import raftkv.kv.Op;

/**
 * Decides whether a recorded key-value history is linearizable: whether every operation can be
 * given one instant between its invocation and its return so that, taken in that order, the
 * operations behave like a single correct map (every GET returns the latest value written before
 * it).
 *
 * <p>Used by {@link ChaosRun} after every chaos run, and by the tests. Written from the algorithm's
 * description in Wing and Gong, "Testing and verifying concurrent objects" (1993), with the
 * memoization of Lowe, "Testing for linearizability" (2017). ADR 0009 explains it with a
 * four-operation example.
 *
 * <p>How it works, for one key:
 *
 * <ol>
 *   <li>Put every invocation and every return in one list, ordered by when they happened.
 *   <li>Walk the list from the front. At an invocation, try to linearize that operation now: check
 *       it is allowed in the current state (a GET must return the current value), apply it, take
 *       its invocation and return out of the list, and start again from the front.
 *   <li>Reaching a return means that operation should already have been linearized: every operation
 *       that returned before another was invoked must come first. So the choice made last was
 *       wrong: undo it, put its entries back, and try the next invocation after it.
 *   <li>The list empties: a valid order was found. Undoing with nothing left to undo: no order
 *       exists, so the history is not linearizable.
 * </ol>
 *
 * <p>Memoization: a search state is (which operations are linearized, current value). If a state
 * was reached before, everything after it was already tried, so the search does not go there again.
 * That turns an exponential search into one bounded by the number of distinct states.
 *
 * <p>Keys are checked one at a time: linearizability is compositional (Herlihy and Wing, 1990), so
 * a history is linearizable exactly when its sub-history for every key is.
 *
 * <p>Operations that never returned may or may not have taken effect. Their return is placed after
 * every other event, so they can be linearized anywhere after their invocation, including at the
 * very end, where they change nothing anybody observed. A GET that never returned observed nothing
 * and is left out.
 */
public final class LinearizabilityChecker {

  /** The default search budget per key; far above what the chaos histories need (ADR 0009). */
  public static final long DEFAULT_MAX_STEPS_PER_KEY = 20_000_000;

  /** What the check found. */
  public enum Verdict {
    LINEARIZABLE,
    NOT_LINEARIZABLE,
    /** The search budget ran out; nothing is proven either way. */
    GAVE_UP
  }

  /**
   * The outcome of a check.
   *
   * @param key the key whose history failed (null when linearizable)
   * @param explanation what could not be placed (null when linearizable)
   * @param steps search steps taken over all keys
   * @param largestKeyHistory the most operations checked for one key
   */
  public record Result(
      Verdict verdict, String key, String explanation, long steps, int largestKeyHistory) {

    public boolean isLinearizable() {
      return verdict == Verdict.LINEARIZABLE;
    }
  }

  private LinearizabilityChecker() {}

  /** Checks a whole history with the default budget. */
  public static Result check(List<History.Operation> operations) {
    return check(operations, DEFAULT_MAX_STEPS_PER_KEY);
  }

  /** Checks a whole history, key by key, giving up on a key after {@code maxStepsPerKey}. */
  public static Result check(List<History.Operation> operations, long maxStepsPerKey) {
    TreeMap<String, List<History.Operation>> byKey = new TreeMap<>();
    for (History.Operation operation : operations) {
      boolean observedNothing = operation.op() == Op.GET && !operation.returned();
      if (!observedNothing) {
        byKey.computeIfAbsent(operation.key(), k -> new ArrayList<>()).add(operation);
      }
    }
    long steps = 0;
    int largest = 0;
    for (var entry : byKey.entrySet()) {
      largest = Math.max(largest, entry.getValue().size());
      KeySearch search = new KeySearch(entry.getValue(), maxStepsPerKey);
      Verdict verdict = search.run();
      steps += search.steps;
      if (verdict != Verdict.LINEARIZABLE) {
        return new Result(verdict, entry.getKey(), search.explain(), steps, largest);
      }
    }
    return new Result(Verdict.LINEARIZABLE, null, null, steps, largest);
  }

  // ---------------------------------------------------------------------------------------------
  // The model: a single register per key, holding a string or nothing (null).

  /** Whether {@code operation} could have returned what it did when the key held {@code value}. */
  static boolean allowed(History.Operation operation, String value) {
    if (operation.op() != Op.GET) {
      return true; // writes return nothing we check
    }
    return Objects.equals(operation.output(), value);
  }

  /** The key's value after {@code operation} is applied to {@code value}. */
  static String apply(History.Operation operation, String value) {
    return switch (operation.op()) {
      case GET -> value;
      case PUT -> operation.input();
      case DELETE -> null;
      case APPEND -> (value == null ? "" : value) + operation.input();
    };
  }

  // ---------------------------------------------------------------------------------------------
  // The search for one key.

  /** One invocation or return in the doubly linked list of events. */
  private static final class Event {
    final int operation; // index into the key's operation list
    final boolean isCall;
    final long order;
    Event match; // a call's return, a return's call
    Event prev;
    Event next;

    Event(int operation, boolean isCall, long order) {
      this.operation = operation;
      this.isCall = isCall;
      this.order = order;
    }
  }

  /** A choice that can be undone: the call that was linearized and the value before it. */
  private record Choice(Event call, String valueBefore) {}

  /** A search state already explored: which operations are linearized, and the value. */
  private record State(BitSet linearized, String value) {}

  private static final class KeySearch {
    private final List<History.Operation> operations;
    private final long maxSteps;
    private final Event head = new Event(-1, false, Long.MIN_VALUE); // sentinel before the list
    long steps = 0;

    // For the explanation: the deepest point the search reached and what blocked it there.
    private int deepest = -1;
    private int blockedOperation = -1;
    private String valueAtDeepest;

    KeySearch(List<History.Operation> operations, long maxSteps) {
      this.operations = operations;
      this.maxSteps = maxSteps;
      buildEventList();
    }

    private void buildEventList() {
      List<Event> events = new ArrayList<>();
      for (int i = 0; i < operations.size(); i++) {
        History.Operation operation = operations.get(i);
        Event call = new Event(i, true, operation.invokeOrder());
        // An operation that never returned "returns" after everything else.
        long returnOrder = operation.returned() ? operation.returnOrder() : Long.MAX_VALUE;
        Event ret = new Event(i, false, returnOrder);
        call.match = ret;
        ret.match = call;
        events.add(call);
        events.add(ret);
      }
      // Ties only happen between operations that never returned; break them by index.
      events.sort(
          Comparator.comparingLong((Event e) -> e.order).thenComparingInt(e -> e.operation));
      Event last = head;
      for (Event event : events) {
        last.next = event;
        event.prev = last;
        last = event;
      }
    }

    Verdict run() {
      BitSet linearized = new BitSet(operations.size());
      LinkedHashSet<State> explored = new LinkedHashSet<>();
      Deque<Choice> choices = new ArrayDeque<>();
      String value = null; // every key starts absent
      Event event = head.next;
      while (head.next != null) {
        steps++;
        if (steps > maxSteps) {
          return Verdict.GAVE_UP;
        }
        if (event.isCall) {
          History.Operation operation = operations.get(event.operation);
          if (allowed(operation, value)) {
            String after = apply(operation, value);
            BitSet withThis = (BitSet) linearized.clone();
            withThis.set(event.operation);
            if (explored.add(new State(withThis, after))) {
              choices.push(new Choice(event, value));
              linearized = withThis;
              value = after;
              lift(event);
              event = head.next;
              continue;
            }
          }
          event = event.next;
        } else {
          // A return whose operation is not linearized yet: the last choice was wrong.
          noteBlocked(choices.size(), event.operation, value);
          if (choices.isEmpty()) {
            return Verdict.NOT_LINEARIZABLE;
          }
          Choice undo = choices.pop();
          linearized = (BitSet) linearized.clone();
          linearized.clear(undo.call().operation);
          value = undo.valueBefore();
          unlift(undo.call());
          event = undo.call().next;
        }
      }
      return Verdict.LINEARIZABLE;
    }

    /** Takes an operation's call and return out of the list. */
    private static void lift(Event call) {
      call.prev.next = call.next;
      call.next.prev = call.prev; // a call is always followed by at least its own return
      Event ret = call.match;
      ret.prev.next = ret.next;
      if (ret.next != null) {
        ret.next.prev = ret.prev;
      }
    }

    /** Puts them back, in the reverse order of {@link #lift}. */
    private static void unlift(Event call) {
      Event ret = call.match;
      ret.prev.next = ret;
      if (ret.next != null) {
        ret.next.prev = ret;
      }
      call.prev.next = call;
      call.next.prev = call;
    }

    private void noteBlocked(int depth, int operation, String value) {
      if (depth > deepest) {
        deepest = depth;
        blockedOperation = operation;
        valueAtDeepest = value;
      }
    }

    String explain() {
      if (blockedOperation < 0) {
        return "search budget of " + maxSteps + " steps exhausted";
      }
      History.Operation op = operations.get(blockedOperation);
      return "no valid order for "
          + operations.size()
          + " operations; at best "
          + deepest
          + " could be placed, then "
          + describe(op)
          + " had to come next but the value was "
          + quote(valueAtDeepest);
    }
  }

  /** A short readable form of an operation for failure messages. */
  public static String describe(History.Operation op) {
    StringBuilder text = new StringBuilder();
    text.append('#').append(op.id()).append(' ').append(op.clientId()).append(' ').append(op.op());
    if (op.input() != null) {
      text.append('(').append(quote(op.input())).append(')');
    }
    if (op.op() == Op.GET && op.returned()) {
      text.append(" -> ").append(quote(op.output()));
    }
    text.append(" [t=").append(op.invokeTime()).append("..");
    text.append(op.returned() ? String.valueOf(op.returnTime()) : "never").append(']');
    return text.toString();
  }

  private static String quote(String value) {
    return value == null ? "absent" : "\"" + value + "\"";
  }
}
