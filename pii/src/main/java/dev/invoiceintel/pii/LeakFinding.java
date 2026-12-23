package dev.invoiceintel.pii;

import java.util.Objects;

/**
 * One hidden value of a document that is still readable outside its token (PII-6, ADR-35). It says
 * what kind of value it is and where it shows, never the value, its token or its length (PII-8).
 *
 * @param type the vault entry's type
 * @param detectors the {@code detector} of the spans that hid it, distinct ones joined by a comma
 * @param shape a rough form of the value, to tell a name from a stray word or number
 * @param inSellerData occurrences in the redacted text inside the seller block, which is not PII
 *     (specs.md §6.1)
 * @param elsewhere occurrences in the rest of the redacted text: what redaction may have missed
 * @param joinedOnly whether the text only matches the leak check's looser forms (words run
 *     together, digits split by separators), so it has no position
 * @param answerFormat whether the value is part of the answer's own format (a field name, an enum
 *     constant or a token prefix), so every answer matches it
 */
public record LeakFinding(
    PiiType type,
    String detectors,
    Shape shape,
    int inSellerData,
    int elsewhere,
    boolean joinedOnly,
    boolean answerFormat) {

  /** Rough form of a value in the leak check's canonical text. */
  public enum Shape {
    /** Digits only, fewer than {@value LeakChecker#MIN_DIGITS}. */
    SHORT_NUMBER,
    /** Digits only, {@value LeakChecker#MIN_DIGITS} or more. */
    LONG_NUMBER,
    /** One word of at most three characters. */
    SHORT_WORD,
    ONE_WORD,
    SEVERAL_WORDS
  }

  public LeakFinding {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(detectors, "detectors");
    Objects.requireNonNull(shape, "shape");
  }
}
