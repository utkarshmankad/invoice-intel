package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.PiiSpanRepository;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.List;

/**
 * One canonical word ({@link LeakChecker#canonical}) of the redacted text a model was sent.
 *
 * @param seller whether it lies in seller data, which is not PII (specs.md §6.1)
 */
record VisibleWord(String word, boolean seller) {

  /** A letter no invoice uses: stands for a replaced word, so its neighbours don't join. */
  static final String REPLACED = "\u2D63";

  // Never printed: it may hold PII (PII-8).
  @Override
  public String toString() {
    return "VisibleWord";
  }

  /** The words of all pages in order; each replaced word and page end is {@link #REPLACED}. */
  static List<VisibleWord> of(
      TextLayer layer, List<PiiSpanRepository.Row> rows, DocumentContext ctx) {
    var out = new ArrayList<VisibleWord>();
    for (TextPage page : layer.pages()) {
      PageText text = PageText.of(page);
      for (int i = 0; i < page.words().size(); i++) {
        int start = text.wordStart(i);
        int end = text.wordEnd(i);
        // As TextRedactor: a span touching part of a word replaces the whole word.
        boolean replaced =
            rows.stream()
                .anyMatch(r -> r.pageNo() == page.pageNo() && start < r.end() && end > r.start());
        if (replaced) {
          out.add(new VisibleWord(REPLACED, false));
          continue;
        }
        String canonical = LeakChecker.canonical(page.words().get(i).text());
        if (canonical.isEmpty()) {
          continue;
        }
        boolean seller =
            ctx.sellerRanges().stream()
                .anyMatch(r -> r.pageNo() == page.pageNo() && start >= r.start() && end <= r.end());
        for (String word : canonical.split(" ")) {
          out.add(new VisibleWord(word, seller));
        }
      }
      out.add(new VisibleWord(REPLACED, false));
    }
    return out;
  }

  static boolean matches(List<VisibleWord> window, String[] needle) {
    for (int i = 0; i < needle.length; i++) {
      if (!window.get(i).word().equals(needle[i])) {
        return false;
      }
    }
    return true;
  }

  /** Whether the whole of {@code value} is readable, word for word, in seller data. */
  static boolean inSellerData(List<VisibleWord> text, String value) {
    String[] needle = LeakChecker.canonical(value).split(" ");
    for (int i = 0; i + needle.length <= text.size(); i++) {
      List<VisibleWord> window = text.subList(i, i + needle.length);
      if (matches(window, needle) && window.stream().allMatch(VisibleWord::seller)) {
        return true;
      }
    }
    return false;
  }
}
