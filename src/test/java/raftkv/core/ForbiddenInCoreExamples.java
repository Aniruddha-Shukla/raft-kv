package raftkv.core;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deliberately non-deterministic code, one class per forbidden thing. It lives in the test tree
 * under {@code raftkv.core} so {@code DeterminismRulesSelfTest} can prove each rule catches it. It
 * is never part of the main code.
 */
final class ForbiddenInCoreExamples {
  private ForbiddenInCoreExamples() {}

  static final class SleepsOnAThread {
    void pause() throws InterruptedException {
      Thread.sleep(10);
    }
  }

  static final class UsesConcurrency {
    final AtomicLong counter = new AtomicLong();
  }

  static final class ReadsTheWallClock {
    long millis() {
      return System.currentTimeMillis();
    }

    Instant instant() {
      return Instant.now();
    }
  }

  static final class UsesUnseededRandom {
    int roll() {
      return new Random().nextInt(6);
    }

    double alsoRoll() {
      return Math.random();
    }
  }

  static final class IteratesAHashMap {
    final Map<String, Integer> counts = new HashMap<>();
    final Set<String> names = Set.of("a", "b");
  }
}
