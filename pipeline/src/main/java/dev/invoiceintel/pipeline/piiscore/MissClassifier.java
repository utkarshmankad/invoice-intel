package dev.invoiceintel.pipeline.piiscore;

import dev.invoiceintel.pii.PiiWords;
import dev.invoiceintel.pii.TextRange;
import dev.invoiceintel.pipeline.piiscore.PiiMiss.Reason;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Explains the occurrences {@link PiiSpanMetric} counts as missed (ADR-37): one {@link PiiMiss} for
 * each, so there are exactly {@code expected - found} of them. The text stays in local variables
 * (PII-8).
 */
final class MissClassifier {

  private final Map<Integer, String> pageTexts;
  private final List<TextRange> sellerRanges;
  private final Map<Integer, BitSet> hidden = new HashMap<>();
  // Texts that are hidden somewhere: every detected span, and every label occurrence that was
  // found.
  private final List<String> hiddenTexts = new ArrayList<>();

  private MissClassifier(
      Map<Integer, String> pageTexts, List<PageSpan> detected, List<TextRange> sellerRanges) {
    this.pageTexts = pageTexts;
    this.sellerRanges = sellerRanges;
    for (PageSpan span : detected) {
      hidden.computeIfAbsent(span.page(), _ -> new BitSet()).set(span.start(), span.end());
      hiddenTexts.add(textOf(span));
    }
  }

  /**
   * One entry per missed occurrence. The first three parameters are those of {@link
   * PiiSpanMetric#score}.
   *
   * @param sellerRanges the text the PII stage left readable as seller data
   */
  static List<PiiMiss> classify(
      Map<Integer, String> pageTexts,
      List<LabelSpan> labels,
      List<PageSpan> detected,
      List<TextRange> sellerRanges) {
    return new MissClassifier(pageTexts, detected, sellerRanges).misses(labels);
  }

  private List<PiiMiss> misses(List<LabelSpan> labels) {
    var misses = new ArrayList<PiiMiss>();
    var missed = new ArrayList<PageSpan>();
    for (LabelSpan label : labels) {
      String page = pageTexts.get(label.page());
      List<PageSpan> occurrences = page == null ? List.of() : SpanLocator.locate(label, page);
      if (occurrences.isEmpty()) {
        misses.add(miss(label.type(), Reason.NOT_ON_PAGE, label.text()));
      }
      for (PageSpan occurrence : occurrences) {
        if (PiiSpanMetric.halfCovered(occurrence, hidden.get(occurrence.page()))) {
          hiddenTexts.add(textOf(occurrence));
        } else {
          missed.add(occurrence);
        }
      }
    }
    for (PageSpan occurrence : missed) {
      misses.add(miss(occurrence.type(), reason(occurrence), textOf(occurrence)));
    }
    return List.copyOf(misses);
  }

  private static PiiMiss miss(PiiSpanType type, Reason reason, String text) {
    return new PiiMiss(type, reason, PiiWords.count(text) > 1);
  }

  private Reason reason(PageSpan occurrence) {
    String text = textOf(occurrence);
    String readable = readablePart(occurrence);
    if (PiiWords.isStateName(readable)) {
      return Reason.STATE_NAME;
    }
    if (!readable.equals(text)) {
      return Reason.PARTLY_HIDDEN;
    }
    if (PiiWords.isTooShort(text)) {
      return Reason.TOO_SHORT;
    }
    boolean hiddenElsewhere = hiddenTexts.stream().anyMatch(h -> PiiWords.contains(h, text));
    if (inSellerData(occurrence)) {
      return hiddenElsewhere ? Reason.SELLER_SHARED : Reason.SELLER_ONLY;
    }
    return hiddenElsewhere ? Reason.HIDDEN_ELSEWHERE : Reason.NEVER_DETECTED;
  }

  private String textOf(PageSpan span) {
    return pageTexts.get(span.page()).substring(span.start(), span.end());
  }

  /** The occurrence's text with its hidden characters blanked. */
  private String readablePart(PageSpan occurrence) {
    BitSet cover = hidden.getOrDefault(occurrence.page(), new BitSet());
    var readable = new StringBuilder(textOf(occurrence));
    for (int i = 0; i < readable.length(); i++) {
      if (cover.get(occurrence.start() + i)) {
        readable.setCharAt(i, ' ');
      }
    }
    return readable.toString();
  }

  private boolean inSellerData(PageSpan occurrence) {
    return sellerRanges.stream()
        .anyMatch(
            range ->
                range.pageNo() == occurrence.page()
                    && range.start() <= occurrence.start()
                    && range.end() >= occurrence.end());
  }
}
