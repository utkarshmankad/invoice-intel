package dev.invoiceintel.pipeline.piiscore;

import java.util.Objects;

/**
 * Why one expected occurrence wasn't hidden (ADR-37). Holds no text and no position (PII-8).
 *
 * @param type the label's type
 * @param severalWords whether the labelled text has two or more words: a full name or an address
 *     line rather than one word that other text can share
 */
public record PiiMiss(PiiSpanType type, Reason reason, boolean severalWords) {

  /** The first reason that applies, in this order. */
  public enum Reason {
    /** The label text isn't on its page: a label typo or garbled OCR. */
    NOT_ON_PAGE,
    /** What is still readable is only a state name, which is kept on purpose (specs §6.1). */
    STATE_NAME,
    /** Hidden in part, but by less than half. */
    PARTLY_HIDDEN,
    /** A single character or a short number, which matches unrelated text such as a quantity. */
    TOO_SHORT,
    /** In text tagged as seller data; the same words are hidden elsewhere in the document. */
    SELLER_SHARED,
    /** In text tagged as seller data and hidden nowhere: the buyer's block may be mis-tagged. */
    SELLER_ONLY,
    /** The same words are hidden elsewhere, alone or in a longer value; this copy isn't. */
    HIDDEN_ELSEWHERE,
    /** No detector found the words anywhere in the document. */
    NEVER_DETECTED
  }

  public PiiMiss {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(reason, "reason");
  }
}
