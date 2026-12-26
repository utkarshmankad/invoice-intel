package dev.invoiceintel.pipeline;

import dev.invoiceintel.pii.PiiKeys;
import dev.invoiceintel.pii.PiiType;
import dev.invoiceintel.pii.TokenGenerator;
import java.util.Map;
import java.util.Objects;

/**
 * The tokens the PII stage gives printed invoice and order numbers, for callers outside the
 * pipeline that hold printed numbers and may not depend on {@code pii} (architecture.md §4.1): the
 * eval compares hand labels with pseudonymized extractions (§9.2, ADR-33).
 */
public final class DocumentNumberTokens {

  private final TokenGenerator tokens;

  private DocumentNumberTokens(TokenGenerator tokens) {
    this.tokens = Objects.requireNonNull(tokens, "tokens");
  }

  /**
   * Keyed by {@code TOKEN_KEYSET} in {@code env}; the vault key isn't read.
   *
   * @throws IllegalStateException if the keyset is missing or unusable; the message names the
   *     variable only (PII-7)
   */
  public static DocumentNumberTokens fromEnvironment(Map<String, String> env) {
    return new DocumentNumberTokens(PiiKeys.tokenGenerator(env));
  }

  /** The tokens of a generator the application already built. */
  public static DocumentNumberTokens of(TokenGenerator tokens) {
    return new DocumentNumberTokens(tokens);
  }

  /** The token of an invoice or credit note number. */
  public String invoiceNumber(String printed) {
    return tokens.token(PiiType.INVOICE_NUMBER, printed);
  }

  /** The token of an order number. */
  public String orderNumber(String printed) {
    return tokens.token(PiiType.ORDER_NUMBER, printed);
  }
}
