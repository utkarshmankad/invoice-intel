package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.IndianStates;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Questions about a value's words that redaction and its reports answer the same way
 * (architecture.md §6.3). Values are compared in {@link LeakChecker}'s canonical form and are never
 * kept or logged (PII-8).
 */
public final class PiiWords {

  private static final Set<String> STATES =
      IndianStates.NAMES.stream().map(LeakChecker::canonical).collect(Collectors.toSet());

  private static final Set<String> COUNTRY = Set.of("in", "india");

  private PiiWords() {}

  /** Whether {@code value} is only the name of a state, which stays readable (specs.md §6.1). */
  public static boolean isStateName(String value) {
    return STATES.contains(LeakChecker.canonical(value));
  }

  /**
   * Whether {@code value} is only the country, which stays readable like the state: it identifies
   * nobody, and "IN" is also an ordinary word (ADR-38).
   */
  public static boolean isCountry(String value) {
    return COUNTRY.contains(LeakChecker.canonical(value));
  }

  /**
   * Whether {@code value} is too short to search for: a single character, or a number shorter than
   * {@link LeakChecker#MIN_DIGITS} digits, which can equal any quantity or amount.
   */
  public static boolean isTooShort(String value) {
    String words = LeakChecker.canonical(value);
    return words.length() < 2
        || (words.length() < LeakChecker.MIN_DIGITS && words.chars().allMatch(Character::isDigit));
  }

  /** Whether {@code value} holds the words of {@code part}, whole and in order. */
  public static boolean contains(String value, String part) {
    String words = LeakChecker.canonical(part);
    return !words.isEmpty()
        && (" " + LeakChecker.canonical(value) + " ").contains(" " + words + " ");
  }

  /** Number of words in {@code value}. */
  public static int count(String value) {
    String words = LeakChecker.canonical(value);
    return words.isEmpty() ? 0 : words.split(" ").length;
  }
}
