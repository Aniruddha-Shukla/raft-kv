package raftkv.check;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import raftkv.check.LinearizabilityChecker.Result;
import raftkv.check.LinearizabilityChecker.Verdict;
import raftkv.kv.History;
import raftkv.kv.Op;

/**
 * Hand-made histories, linearizable and not, for {@link LinearizabilityChecker}. Times are small
 * integers; each invocation and return gets its own time, which is also its order.
 */
class LinearizabilityCheckerTest {

  private final List<History.Operation> history = new ArrayList<>();

  /** Adds an operation invoked at {@code from} that returned at {@code to}. */
  private void op(
      String client, Op op, String key, String input, String output, long from, long to) {
    history.add(
        new History.Operation(
            history.size(), client, op, key, input, from, from, true, to, to, output));
  }

  /** Adds an operation invoked at {@code from} that never returned. */
  private void pending(String client, Op op, String key, String input, long from) {
    history.add(
        new History.Operation(
            history.size(), client, op, key, input, from, from, false, 0, 0, null));
  }

  private Result check() {
    return LinearizabilityChecker.check(history);
  }

  @Test
  void anEmptyHistoryIsLinearizable() {
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void aSequentialHistoryOfACorrectMapIsLinearizable() {
    op("a", Op.GET, "x", null, null, 1, 2);
    op("a", Op.PUT, "x", "1", null, 3, 4);
    op("a", Op.APPEND, "x", "2", null, 5, 6);
    op("a", Op.GET, "x", null, "12", 7, 8);
    op("a", Op.DELETE, "x", null, null, 9, 10);
    op("a", Op.GET, "x", null, null, 11, 12);
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void aStaleReadAfterACompletedWriteIsNotLinearizable() {
    op("a", Op.PUT, "x", "1", null, 1, 2);
    op("a", Op.PUT, "x", "2", null, 3, 4);
    op("b", Op.GET, "x", null, "1", 5, 6); // the write of "2" had already finished
    Result result = check();
    assertThat(result.verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
    assertThat(result.key()).isEqualTo("x");
    assertThat(result.explanation()).contains("#2 b GET -> \"1\"");
  }

  /** The four-operation example of ADR 0009: concurrent writes, and reads that fix their order. */
  @Test
  void theAdrExampleIsLinearizableBecauseTheWritesOverlap() {
    op("a", Op.PUT, "x", "1", null, 1, 4); // A
    op("b", Op.PUT, "x", "2", null, 2, 5); // B
    op("c", Op.GET, "x", null, "2", 3, 6); // C
    op("d", Op.GET, "x", null, "1", 7, 8); // D
    // B, C, A, D works: C sees "2" before A's write lands; D sees "1" afterwards.
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void theAdrExampleBreaksWhenTheFirstReadStartsAfterBothWritesEnd() {
    op("a", Op.PUT, "x", "1", null, 1, 4); // A
    op("b", Op.PUT, "x", "2", null, 2, 5); // B
    op("c", Op.GET, "x", null, "2", 6, 7); // C: both writes done, "2" won, so B came last
    op("d", Op.GET, "x", null, "1", 8, 9); // D: but now "1" is back, with no write in between
    assertThat(check().verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
  }

  @Test
  void aReadMayReturnEitherValueOfAConcurrentWrite() {
    op("a", Op.PUT, "x", "1", null, 1, 2);
    op("a", Op.PUT, "x", "2", null, 3, 8);
    op("b", Op.GET, "x", null, "1", 4, 5); // before the write takes effect
    op("c", Op.GET, "x", null, "2", 6, 7); // after
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void readsCannotSeeAConcurrentWriteAndThenNotSeeIt() {
    op("a", Op.PUT, "x", "1", null, 1, 2);
    op("a", Op.PUT, "x", "2", null, 3, 10);
    op("b", Op.GET, "x", null, "2", 4, 5);
    op("c", Op.GET, "x", null, "1", 6, 7); // starts after b saw "2" finish
    assertThat(check().verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
  }

  @Test
  void aWriteThatNeverReturnedMayHaveHappened() {
    pending("a", Op.PUT, "x", "1", 1);
    op("b", Op.GET, "x", null, "1", 2, 3);
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void aWriteThatNeverReturnedMayNotHaveHappened() {
    pending("a", Op.PUT, "x", "1", 1);
    op("b", Op.GET, "x", null, null, 2, 3);
    op("b", Op.GET, "x", null, null, 4, 5);
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void aWriteThatNeverReturnedCannotBeSeenBeforeItWasInvoked() {
    op("b", Op.GET, "x", null, "1", 1, 2);
    pending("a", Op.PUT, "x", "1", 3);
    assertThat(check().verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
  }

  @Test
  void aWriteThatNeverReturnedCannotBeUndone() {
    pending("a", Op.PUT, "x", "1", 1);
    op("b", Op.GET, "x", null, "1", 2, 3);
    op("b", Op.GET, "x", null, null, 4, 5); // once seen, it stays
    assertThat(check().verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
  }

  @Test
  void concurrentAppendsMayLandInEitherOrderButOnlyOnce() {
    op("a", Op.APPEND, "x", "a,", null, 1, 4);
    op("b", Op.APPEND, "x", "b,", null, 2, 3);
    op("c", Op.GET, "x", null, "b,a,", 5, 6);
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);

    op("c", Op.GET, "x", null, "b,a,a,", 7, 8); // an append applied twice
    assertThat(check().verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
  }

  @Test
  void keysAreCheckedSeparately() {
    op("a", Op.PUT, "x", "1", null, 1, 2);
    op("a", Op.PUT, "y", "1", null, 3, 4);
    op("b", Op.GET, "x", null, "1", 5, 6);
    op("b", Op.GET, "y", null, null, 7, 8); // y was written before this read started
    Result result = check();
    assertThat(result.verdict()).isEqualTo(Verdict.NOT_LINEARIZABLE);
    assertThat(result.key()).isEqualTo("y");
    assertThat(result.largestKeyHistory()).isEqualTo(2);
  }

  @Test
  void aReadThatNeverReturnedIsIgnored() {
    op("a", Op.PUT, "x", "1", null, 1, 2);
    pending("b", Op.GET, "x", null, 3);
    assertThat(check().verdict()).isEqualTo(Verdict.LINEARIZABLE);
  }

  @Test
  void theSearchBudgetIsReportedAsGivingUpNotAsAPass() {
    for (int i = 0; i < 20; i++) {
      op("c" + i, Op.APPEND, "x", i + ",", null, i + 1, 100 + i); // 20 concurrent appends
    }
    op("r", Op.GET, "x", null, "impossible", 200, 201);
    Result result = LinearizabilityChecker.check(history, 1_000);
    assertThat(result.verdict()).isEqualTo(Verdict.GAVE_UP);
    assertThat(result.isLinearizable()).isFalse();
  }

  /**
   * Generated histories: run random operations against a plain map in some order, give each one an
   * interval around its instant, and record what the map returned. Such a history is linearizable
   * by construction. Changing one read's result to a value never written must break it.
   */
  @Test
  void generatedHistoriesFromACorrectMapPassAndACorruptedReadFails() {
    Random random = new Random(42);
    for (int round = 0; round < 300; round++) {
      history.clear();
      int count = 5 + random.nextInt(60);
      String value = null;
      int lastRead = -1;
      for (int i = 0; i < count; i++) {
        Op op = Op.values()[random.nextInt(Op.values().length)];
        String input = op == Op.PUT || op == Op.APPEND ? "v" + i + "," : null;
        long instant = 10L * (i + 1);
        // Intervals of up to 35 time units around the instant overlap the neighbours'.
        long from = instant - random.nextInt(18) - 1;
        long to = instant + random.nextInt(18) + 1;
        History.Operation probe =
            new History.Operation(i, "c", op, "x", input, 0, 0, true, 0, 0, null);
        String output = op == Op.GET ? value : null;
        value = LinearizabilityChecker.apply(probe, value);
        // Orders must be unique: scale times and add the index to break ties.
        history.add(
            new History.Operation(
                i,
                "c" + (i % 4),
                op,
                "x",
                input,
                from * 1000 + i,
                from,
                true,
                to * 1000 + i,
                to,
                output));
        if (op == Op.GET) {
          lastRead = i;
        }
      }
      assertThat(check().verdict()).as("round %d", round).isEqualTo(Verdict.LINEARIZABLE);

      if (lastRead >= 0) {
        History.Operation read = history.get(lastRead);
        history.set(
            lastRead,
            new History.Operation(
                read.id(),
                read.clientId(),
                read.op(),
                read.key(),
                null,
                read.invokeOrder(),
                read.invokeTime(),
                true,
                read.returnOrder(),
                read.returnTime(),
                "never-written"));
        assertThat(check().verdict())
            .as("round %d corrupted", round)
            .isEqualTo(Verdict.NOT_LINEARIZABLE);
      }
    }
  }
}
