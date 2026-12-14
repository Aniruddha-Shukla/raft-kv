package raftkv;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

/**
 * Enforces the determinism rule from CLAUDE.md: code in {@code core}, {@code kv}, {@code sim} and
 * {@code check} must behave exactly the same every time it runs from the same seed.
 *
 * <p>Run by {@code ./gradlew build} on every commit. {@link DeterminismRulesSelfTest} proves that
 * each rule really catches the thing it forbids. Never weaken a rule to make code pass.
 */
@AnalyzeClasses(packages = "raftkv", importOptions = ImportOption.DoNotIncludeTests.class)
public class DeterminismRulesTest {

  /**
   * The packages are still empty in Phase 0, and ArchUnit refuses by default to check rules that
   * match no classes. Set to false as soon as every package has code, so that renaming a package
   * can never make these rules silently check nothing.
   */
  static final boolean ALLOW_EMPTY_PACKAGES = false;

  /** The packages that must be deterministic. Threads are allowed only in net and bench. */
  static final String[] DETERMINISTIC_PACKAGES = {
    "raftkv.core..", "raftkv.kv..", "raftkv.sim..", "raftkv.check.."
  };

  @ArchTest
  public static final ArchRule NO_THREADS =
      noClasses()
          .that()
          .resideInAnyPackage(DETERMINISTIC_PACKAGES)
          .should()
          .dependOnClassesThat()
          .areAssignableTo(Thread.class)
          .allowEmptyShould(ALLOW_EMPTY_PACKAGES)
          .because(
              "the simulator runs a whole cluster in one thread; threads make runs unrepeatable");

  @ArchTest
  public static final ArchRule NO_CONCURRENCY_PACKAGE =
      noClasses()
          .that()
          .resideInAnyPackage(DETERMINISTIC_PACKAGES)
          .should()
          .dependOnClassesThat()
          .resideInAPackage("java.util.concurrent..")
          .allowEmptyShould(ALLOW_EMPTY_PACKAGES)
          .because(
              "executors, locks and ThreadLocalRandom bring scheduling or randomness we cannot replay");

  @ArchTest
  public static final ArchRule NO_WALL_CLOCK =
      noClasses()
          .that()
          .resideInAnyPackage(DETERMINISTIC_PACKAGES)
          .should()
          .callMethodWhere(
              callTo("java.lang.System", "currentTimeMillis", "nanoTime")
                  .or(callToAnyMethodNamed("java.time.", "now")))
          .orShould()
          .dependOnClassesThat()
          .belongToAnyOf(Clock.class)
          .allowEmptyShould(ALLOW_EMPTY_PACKAGES)
          .because("time must come from the simulated clock that is passed in");

  @ArchTest
  public static final ArchRule NO_UNSEEDED_RANDOMNESS =
      noClasses()
          .that()
          .resideInAnyPackage(DETERMINISTIC_PACKAGES)
          .should()
          .callMethodWhere(
              callTo("java.lang.Math", "random")
                  .or(callTo("java.lang.StrictMath", "random"))
                  .or(callTo("java.util.UUID", "randomUUID")))
          .orShould()
          .callConstructor(Random.class) // the no-argument constructor seeds from the clock
          .orShould()
          .dependOnClassesThat()
          .belongToAnyOf(SecureRandom.class)
          .allowEmptyShould(ALLOW_EMPTY_PACKAGES)
          .because("all randomness must come from the one seeded RNG of the run");

  @ArchTest
  public static final ArchRule NO_UNORDERED_COLLECTIONS =
      noClasses()
          .that()
          .resideInAnyPackage(DETERMINISTIC_PACKAGES)
          .should()
          .dependOnClassesThat()
          .belongToAnyOf(HashMap.class, HashSet.class)
          .orShould()
          .callMethodWhere(
              callTo("java.util.Set", "of", "copyOf")
                  .or(callTo("java.util.Map", "of", "copyOf", "ofEntries"))
                  .or(
                      callTo(
                          "java.util.stream.Collectors",
                          "toSet",
                          "toUnmodifiableSet",
                          "toMap",
                          "toUnmodifiableMap",
                          "groupingBy")))
          .allowEmptyShould(ALLOW_EMPTY_PACKAGES)
          .because(
              "their iteration order can change between runs; use TreeMap, TreeSet or LinkedHashMap");

  /** Matches a call to one of the named methods on exactly this class. */
  static DescribedPredicate<JavaMethodCall> callTo(String owner, String... methodNames) {
    List<String> names = List.of(methodNames);
    return DescribedPredicate.describe(
        "a call to " + owner + "." + names,
        call -> call.getTargetOwner().getName().equals(owner) && names.contains(call.getName()));
  }

  /** Matches a call to a method with this name on any class whose name starts with the prefix. */
  static DescribedPredicate<JavaMethodCall> callToAnyMethodNamed(
      String ownerPrefix, String methodName) {
    return DescribedPredicate.describe(
        "a call to " + ownerPrefix + "*." + methodName,
        call ->
            call.getTargetOwner().getName().startsWith(ownerPrefix)
                && call.getName().equals(methodName));
  }
}
