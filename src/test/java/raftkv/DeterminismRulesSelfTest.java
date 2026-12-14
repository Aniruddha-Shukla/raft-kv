package raftkv;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import org.junit.jupiter.api.Test;

/**
 * Proves every rule in {@link DeterminismRulesTest} fires on the deliberately bad examples in
 * {@code raftkv.core.ForbiddenInCoreExamples}. A rule that can never fail proves nothing.
 */
class DeterminismRulesSelfTest {

  private final JavaClasses badExamples =
      new ClassFileImporter().importPackages("raftkv.core").that(isForbiddenExample());

  private static DescribedPredicate<JavaClass> isForbiddenExample() {
    return DescribedPredicate.describe(
        "a forbidden example", c -> c.getName().contains("ForbiddenInCoreExamples"));
  }

  private void assertCatches(ArchRule rule, String expectedText) {
    EvaluationResult result = rule.evaluate(badExamples);
    assertThat(result.hasViolation()).as("rule should fire: " + rule.getDescription()).isTrue();
    assertThat(result.getFailureReport().getDetails()).anyMatch(d -> d.contains(expectedText));
  }

  @Test
  void catchesThreadSleep() {
    assertCatches(DeterminismRulesTest.NO_THREADS, "Thread.sleep");
  }

  @Test
  void catchesJavaUtilConcurrent() {
    assertCatches(DeterminismRulesTest.NO_CONCURRENCY_PACKAGE, "AtomicLong");
  }

  @Test
  void catchesWallClockReads() {
    assertCatches(DeterminismRulesTest.NO_WALL_CLOCK, "System.currentTimeMillis");
    assertCatches(DeterminismRulesTest.NO_WALL_CLOCK, "Instant.now");
  }

  @Test
  void catchesUnseededRandomness() {
    assertCatches(DeterminismRulesTest.NO_UNSEEDED_RANDOMNESS, "Random.<init>()");
    assertCatches(DeterminismRulesTest.NO_UNSEEDED_RANDOMNESS, "Math.random");
  }

  @Test
  void catchesHashOrderedCollections() {
    assertCatches(DeterminismRulesTest.NO_UNORDERED_COLLECTIONS, "HashMap");
    assertCatches(DeterminismRulesTest.NO_UNORDERED_COLLECTIONS, "Set.of");
  }
}
