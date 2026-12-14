package raftkv.kv;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import raftkv.core.LogEntry;

/** Unit tests of the key-value state machine and its client sessions (ADR 0007). */
class KvStateMachineTest {
  private final KvStateMachine machine = new KvStateMachine();
  private long index = 0;

  private String apply(String client, long seq, Op op, String key, String value) {
    index++;
    return machine.apply(
        new LogEntry(1, index, KvCodec.encode(new KvCommand(client, seq, op, key, value))));
  }

  @Test
  void putGetAppendDelete() {
    assertThat(apply("a", 1, Op.GET, "k", null)).isNull();
    apply("a", 2, Op.PUT, "k", "x");
    assertThat(apply("a", 3, Op.GET, "k", null)).isEqualTo("x");
    apply("a", 4, Op.APPEND, "k", "y");
    apply("a", 5, Op.APPEND, "other", "z"); // append to an absent key starts from ""
    assertThat(machine.data()).containsEntry("k", "xy").containsEntry("other", "z");
    apply("a", 6, Op.DELETE, "k", null);
    assertThat(apply("a", 7, Op.GET, "k", null)).isNull();
  }

  @Test
  void aRetriedRequestIsNotAppliedTwiceAndGetsTheSavedResult() {
    apply("a", 1, Op.APPEND, "k", "x,");
    apply("a", 1, Op.APPEND, "k", "x,"); // the same request again (retry or duplicate)
    assertThat(machine.get("k")).isEqualTo("x,");
    assertThat(machine.duplicatesSkipped()).isEqualTo(1);

    apply("a", 2, Op.GET, "k", null);
    apply("b", 1, Op.PUT, "k", "changed");
    // A retry of the GET answers what the GET saw when it ran, not today's value.
    assertThat(apply("a", 2, Op.GET, "k", null)).isEqualTo("x,");
  }

  @Test
  void aVeryLateCopyOfAnOlderRequestIsIgnored() {
    apply("a", 1, Op.APPEND, "k", "1,");
    apply("a", 2, Op.APPEND, "k", "2,");
    assertThat(apply("a", 1, Op.APPEND, "k", "1,")).isNull();
    assertThat(machine.get("k")).isEqualTo("1,2,");
  }

  @Test
  void sessionsAreIndependentPerClient() {
    apply("a", 1, Op.APPEND, "k", "a1,");
    apply("b", 1, Op.APPEND, "k", "b1,");
    assertThat(machine.get("k")).isEqualTo("a1,b1,");
  }

  @Test
  void withoutDuplicateDetectionARetryIsAppliedTwice() {
    KvStateMachine broken = new KvStateMachine(false, true);
    String command = KvCodec.encode(new KvCommand("a", 1, Op.APPEND, "k", "x,"));
    broken.apply(new LogEntry(1, 1, command));
    broken.apply(new LogEntry(1, 2, command));
    assertThat(broken.get("k")).isEqualTo("x,x,");
  }

  @Test
  void aSnapshotCarriesTheDataAndTheSessions() {
    apply("a", 1, Op.APPEND, "k", "x,");
    apply("b", 1, Op.PUT, "j", "y");
    KvStateMachine restored = new KvStateMachine();
    restored.restoreSnapshot(machine.takeSnapshot());
    assertThat(restored.data()).isEqualTo(machine.data());
    // The retry arrives after the snapshot: the restored server still knows it was applied.
    String retry = KvCodec.encode(new KvCommand("a", 1, Op.APPEND, "k", "x,"));
    restored.apply(new LogEntry(1, 3, retry));
    assertThat(restored.get("k")).isEqualTo("x,");
    assertThat(restored.takeSnapshot()).isEqualTo(machine.takeSnapshot());
  }

  /** ADR 0010: why the session table must be inside the snapshot. */
  @Test
  void aSnapshotWithoutSessionsLetsARetryApplyTwice() {
    KvStateMachine broken = new KvStateMachine(true, false);
    String append = KvCodec.encode(new KvCommand("a", 1, Op.APPEND, "k", "x,"));
    broken.apply(new LogEntry(1, 1, append));
    KvStateMachine restored = new KvStateMachine();
    restored.restoreSnapshot(broken.takeSnapshot());
    restored.apply(new LogEntry(1, 2, append)); // the client's retry, later in the log
    assertThat(restored.get("k")).isEqualTo("x,x,");
  }
}
