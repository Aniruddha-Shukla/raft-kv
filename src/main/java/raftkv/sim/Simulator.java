package raftkv.sim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs a whole cluster of {@link Node}s in one thread, in simulated time, reproducibly from a seed.
 *
 * <p>How time advances: everything that will happen (a message arriving, a node's next tick, a
 * scheduled fault) is an event in a priority queue ordered by (time, sequence number). {@link
 * #step()} takes the earliest event, moves the {@link SimClock} to its time and handles it. The
 * sequence number breaks ties in the order events were created, so two events at the same
 * millisecond are always handled in the same order. There are no threads and no real clock, so a
 * seed fully determines the run.
 *
 * <p>Used by the simulator tests, the Raft cluster tests and the chaos runner. After every step it
 * calls the registered {@link StepListener}s, which is where the safety invariants are checked.
 */
public final class Simulator {

  private sealed interface Event permits Delivery, Tick, Action {
    long time();

    long seq();
  }

  private record Delivery(long time, long seq, int from, int to, Object message) implements Event {}

  private record Tick(long time, long seq, int nodeId, int incarnation) implements Event {}

  private record Action(long time, long seq, String description, Runnable action)
      implements Event {}

  /** A node id's current process (null while crashed) and how to build a new one. */
  private static final class Slot {
    final NodeFactory factory;
    Node node;
    int incarnation = 0;
    Object lastTraceState;

    Slot(NodeFactory factory) {
      this.factory = factory;
    }
  }

  private final SimClock clock = new SimClock();
  private final SimRandom random;
  private final SimNetwork network;
  private final Trace trace;
  private final long tickIntervalMillis;
  private final PriorityQueue<Event> queue =
      new PriorityQueue<>(Comparator.comparingLong(Event::time).thenComparingLong(Event::seq));
  private final TreeMap<Integer, Slot> slots = new TreeMap<>();
  private final List<StepListener> listeners = new ArrayList<>();
  private long nextSeq = 0;
  private long steps = 0;

  /**
   * @param seed the seed for the run's one random number generator
   * @param networkConfig how the network behaves at the start
   * @param trace where events are recorded ({@link Trace#off()} to record nothing)
   * @param tickIntervalMillis how often every live node gets {@link Node#onTick}
   */
  public Simulator(long seed, NetworkConfig networkConfig, Trace trace, long tickIntervalMillis) {
    this.random = new SimRandom(seed);
    this.network = new SimNetwork(random, networkConfig);
    this.trace = trace;
    this.tickIntervalMillis = tickIntervalMillis;
  }

  public SimRandom random() {
    return random;
  }

  public SimNetwork network() {
    return network;
  }

  public Trace trace() {
    return trace;
  }

  /** Current simulated time in milliseconds. */
  public long now() {
    return clock.now();
  }

  /** How many events have been processed so far; a total order of everything that happened. */
  public long steps() {
    return steps;
  }

  public void addStepListener(StepListener listener) {
    listeners.add(listener);
  }

  /** Adds a node and starts it. Its first tick comes at a random offset within one interval. */
  public void addNode(int nodeId, NodeFactory factory) {
    if (slots.containsKey(nodeId)) {
      throw new IllegalArgumentException("node " + nodeId + " already exists");
    }
    Slot slot = new Slot(factory);
    slots.put(nodeId, slot);
    start(nodeId, slot);
  }

  /** All node ids, in increasing order. */
  public List<Integer> nodeIds() {
    return new ArrayList<>(slots.keySet());
  }

  /** The running node with this id, or null if it is crashed. */
  public Node node(int nodeId) {
    return slot(nodeId).node;
  }

  public boolean isUp(int nodeId) {
    return slot(nodeId).node != null;
  }

  /**
   * Crashes a node: its object is thrown away, its pending ticks are ignored and messages that
   * arrive while it is down are lost. Whatever it saved to durable storage survives.
   */
  public void crash(int nodeId) {
    Slot slot = slot(nodeId);
    if (slot.node == null) {
      return;
    }
    slot.node = null;
    slot.lastTraceState = null;
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "crash");
      event.put("node", nodeId);
      trace.write(event);
    }
  }

  /** Restarts a crashed node as a brand-new object built by its factory. */
  public void restart(int nodeId) {
    Slot slot = slot(nodeId);
    if (slot.node != null) {
      return;
    }
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "restart");
      event.put("node", nodeId);
      trace.write(event);
    }
    start(nodeId, slot);
  }

  /** Runs {@code action} after {@code delayMillis} of simulated time, as its own step. */
  public void schedule(long delayMillis, String description, Runnable action) {
    queue.add(new Action(now() + delayMillis, nextSeq++, description, action));
  }

  /** Sends a message from {@code from} through the simulated network, as if the node sent it. */
  public void send(int from, int to, Object message) {
    dispatch(from, List.of(new Outgoing(to, message)));
  }

  /** Processes the next event. Returns false if there is nothing left to do. */
  public boolean step() {
    Event event = queue.poll();
    if (event == null) {
      return false;
    }
    clock.advanceTo(event.time());
    switch (event) {
      case Delivery delivery -> handleDelivery(delivery);
      case Tick tick -> handleTick(tick);
      case Action action -> handleAction(action);
    }
    steps++;
    for (StepListener listener : listeners) {
      listener.afterStep(this);
    }
    return true;
  }

  /** Runs every event up to and including time {@code now() + durationMillis}. */
  public void runFor(long durationMillis) {
    long end = now() + durationMillis;
    while (!queue.isEmpty() && queue.peek().time() <= end) {
      step();
    }
    clock.advanceTo(end);
  }

  /**
   * Runs until {@code condition} is true (checked after every step) or {@code maxDurationMillis} of
   * simulated time has passed. Returns whether the condition became true.
   */
  public boolean runUntil(BooleanSupplier condition, long maxDurationMillis) {
    long end = now() + maxDurationMillis;
    if (condition.getAsBoolean()) {
      return true;
    }
    while (!queue.isEmpty() && queue.peek().time() <= end) {
      step();
      if (condition.getAsBoolean()) {
        return true;
      }
    }
    clock.advanceTo(end);
    return false;
  }

  /** Writes a free-form note into the trace (used by tests and the chaos runner). */
  public void note(String text) {
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "note");
      event.put("text", text);
      trace.write(event);
    }
  }

  // ---------------------------------------------------------------------------------------------

  private Slot slot(int nodeId) {
    Slot slot = slots.get(nodeId);
    if (slot == null) {
      throw new IllegalArgumentException("unknown node " + nodeId);
    }
    return slot;
  }

  private void start(int nodeId, Slot slot) {
    slot.node = slot.factory.create(nodeId);
    slot.incarnation++;
    long firstTick = now() + random.between(1, tickIntervalMillis + 1);
    queue.add(new Tick(firstTick, nextSeq++, nodeId, slot.incarnation));
    recordStateIfChanged(nodeId, slot);
  }

  private void handleTick(Tick tick) {
    Slot slot = slot(tick.nodeId());
    if (slot.node == null || slot.incarnation != tick.incarnation()) {
      return; // the node crashed after this tick was scheduled
    }
    queue.add(new Tick(now() + tickIntervalMillis, nextSeq++, tick.nodeId(), tick.incarnation()));
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "tick");
      event.put("node", tick.nodeId());
      trace.write(event);
    }
    List<Outgoing> out = slot.node.onTick(now());
    recordStateIfChanged(tick.nodeId(), slot);
    dispatch(tick.nodeId(), out);
  }

  private void handleDelivery(Delivery delivery) {
    Slot slot = slot(delivery.to());
    if (slot.node == null) {
      recordDrop(delivery.from(), delivery.to(), delivery.message(), "crashed");
      return;
    }
    if (!network.canReach(delivery.from(), delivery.to())) {
      // A partition started while the message was in flight.
      recordDrop(delivery.from(), delivery.to(), delivery.message(), "partition");
      return;
    }
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "deliver");
      event.put("from", delivery.from());
      event.put("to", delivery.to());
      event.set("msg", trace.toJson(delivery.message()));
      trace.write(event);
    }
    List<Outgoing> out = slot.node.onMessage(delivery.from(), delivery.message(), now());
    recordStateIfChanged(delivery.to(), slot);
    dispatch(delivery.to(), out);
  }

  private void handleAction(Action action) {
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "action");
      event.put("what", action.description());
      trace.write(event);
    }
    action.action().run();
  }

  private void dispatch(int from, List<Outgoing> messages) {
    for (Outgoing outgoing : messages) {
      int to = outgoing.to();
      slot(to); // fail fast on a message to a node that does not exist
      if (!network.canReach(from, to)) {
        recordDrop(from, to, outgoing.message(), "partition");
        continue;
      }
      List<Long> delays = network.decideDelays();
      if (delays.isEmpty()) {
        recordDrop(from, to, outgoing.message(), "loss");
        continue;
      }
      for (int copy = 0; copy < delays.size(); copy++) {
        long arrival = now() + delays.get(copy);
        queue.add(new Delivery(arrival, nextSeq++, from, to, outgoing.message()));
        if (trace.isEnabled()) {
          ObjectNode event = trace.newEvent(now(), "send");
          event.put("from", from);
          event.put("to", to);
          event.put("arrive", arrival);
          if (copy > 0) {
            event.put("duplicate", true);
          }
          event.set("msg", trace.toJson(outgoing.message()));
          trace.write(event);
        }
      }
    }
  }

  private void recordDrop(int from, int to, Object message, String reason) {
    if (trace.isEnabled()) {
      ObjectNode event = trace.newEvent(now(), "drop");
      event.put("from", from);
      event.put("to", to);
      event.put("reason", reason);
      event.set("msg", trace.toJson(message));
      trace.write(event);
    }
  }

  private void recordStateIfChanged(int nodeId, Slot slot) {
    if (!trace.isEnabled() || slot.node == null) {
      return;
    }
    Object state = slot.node.traceState();
    if (state != null && !Objects.equals(state, slot.lastTraceState)) {
      slot.lastTraceState = state;
      ObjectNode event = trace.newEvent(now(), "state");
      event.put("node", nodeId);
      event.set("state", trace.toJson(state));
      trace.write(event);
    }
  }
}
