package dev.invoiceintel.eval.run;

import dev.invoiceintel.eval.metrics.fields.HeaderField;
import dev.invoiceintel.eval.metrics.fields.LabelTokenizer;
import dev.invoiceintel.pipeline.DocumentNumberTokens;
import java.util.Map;

/**
 * Tokenizes label numbers with the {@code TOKEN_KEYSET} the documents were run with (ADR-33). With
 * another keyset every token differs, so all invoice and order numbers would count as wrong.
 */
public final class KeysetLabelTokenizer implements LabelTokenizer {

  private final DocumentNumberTokens tokens;

  private KeysetLabelTokenizer(DocumentNumberTokens tokens) {
    this.tokens = tokens;
  }

  /**
   * Reads {@code TOKEN_KEYSET} from {@code env}.
   *
   * @throws IllegalStateException if it is missing or unusable; the message names the variable only
   */
  public static KeysetLabelTokenizer fromEnvironment(Map<String, String> env) {
    return new KeysetLabelTokenizer(DocumentNumberTokens.fromEnvironment(env));
  }

  @Override
  public String token(HeaderField field, String printed) {
    return switch (field) {
      case ORDER_NUMBER -> tokens.orderNumber(printed);
      // A credit note's reference is the original invoice's number (spec §6.1).
      case INVOICE_NUMBER, ORIGINAL_INVOICE_REF -> tokens.invoiceNumber(printed);
      default -> throw new IllegalArgumentException(field + " holds no token");
    };
  }
}
