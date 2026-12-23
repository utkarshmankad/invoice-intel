package dev.invoiceintel.eval.metrics.fields;

/**
 * Turns a printed invoice or order number from a hand label into the token the PII stage gives it
 * (architecture.md §9.2). The field matters because a token starts with its type, e.g. {@code
 * ORDER_NUMBER_…}.
 */
@FunctionalInterface
public interface LabelTokenizer {

  /** Leaves values as they are: for labels or extractions that already agree. */
  LabelTokenizer AS_IS = (field, value) -> value;

  /**
   * The value to compare with the extraction.
   *
   * @param field a field of kind {@link HeaderField.Kind#TOKEN}
   * @param printed the label's value, never null
   */
  String token(HeaderField field, String printed);
}
