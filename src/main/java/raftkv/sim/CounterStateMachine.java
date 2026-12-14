package raftkv.sim;

import raftkv.core.LogEntry;
import raftkv.core.StateMachine;

/**
 * The simplest useful state machine: counts the entries applied to it and returns the new count.
 * Used by the Phase 3 tests, before the key-value store exists.
 */
public final class CounterStateMachine implements StateMachine {
  private long count = 0;

  @Override
  public String apply(LogEntry entry) {
    count++;
    return Long.toString(count);
  }

  @Override
  public String takeSnapshot() {
    return Long.toString(count);
  }

  @Override
  public void restoreSnapshot(String data) {
    count = Long.parseLong(data);
  }

  public long count() {
    return count;
  }
}
