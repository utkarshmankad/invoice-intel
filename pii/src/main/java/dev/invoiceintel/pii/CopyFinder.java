package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.IndianStates;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Hides every copy of a detected value (PII-1, ADR-36): a detector may find the buyer's name in the
 * address block and miss it in a greeting or a signature. Each value found outside seller data is
 * searched in all pages with the {@link LeakChecker}'s matching, and every copy that isn't covered
 * yet becomes a span of the same type.
 *
 * <p>Left readable on purpose:
 *
 * <ul>
 *   <li>copies wholly inside seller data, which is not PII (specs.md §6.1);
 *   <li>values that are a state name, because the buyer state is kept (§6.1);
 *   <li>values that are a single character or a number shorter than {@link LeakChecker#MIN_DIGITS}
 *       digits: hiding every "2" would destroy quantities and amounts.
 * </ul>
 *
 * <p>Values stay in local variables; spans hold positions only (PII-8).
 */
public final class CopyFinder {

  /** Detector name of the added spans. */
  static final String DETECTOR = "copy";

  // Shorter values run together ("no 12") would match inside unrelated words.
  private static final int MIN_JOINED = 6;

  private static final Set<String> STATES =
      IndianStates.NAMES.stream().map(LeakChecker::canonical).collect(Collectors.toSet());

  /**
   * {@code merged} plus the spans of all copies, by page and start.
   *
   * @param merged the document's spans from {@link SpanMerger#merge}
   * @return non-overlapping spans on whole words, as {@link TextRedactor} needs them
   */
  public List<PiiSpan> addCopies(TextLayer layer, Collection<PiiSpan> merged, DocumentContext ctx) {
    Objects.requireNonNull(layer, "layer");
    Objects.requireNonNull(ctx, "ctx");
    List<PageIndex> pages = layer.pages().stream().map(PageIndex::new).toList();
    var result = new ArrayList<>(merged);
    pages.forEach(page -> merged.forEach(page::cover));

    // A copy can be a new form of the value, or only the uncovered rest of one, so copies are
    // searched for too. Each search covers more words, so this ends.
    Deque<PiiSpan> sources = new ArrayDeque<>(merged);
    Set<String> searched = new HashSet<>();
    while (!sources.isEmpty()) {
      PiiSpan source = sources.remove();
      if (ctx.isSellerData(source)) {
        continue;
      }
      String value = pages.stream().map(p -> p.textOf(source)).collect(Collectors.joining());
      String needle = LeakChecker.canonical(value);
      if (tooCommon(needle) || !searched.add(needle)) {
        continue;
      }
      for (PageIndex page : pages) {
        for (PiiSpan copy : page.copies(needle, source.type(), ctx)) {
          result.add(copy);
          sources.add(copy);
        }
      }
    }
    result.sort(Comparator.comparingInt(PiiSpan::pageNo).thenComparingInt(PiiSpan::start));
    return List.copyOf(result);
  }

  private static boolean tooCommon(String needle) {
    return needle.length() < 2
        || STATES.contains(needle)
        || (needle.length() < LeakChecker.MIN_DIGITS
            && needle.chars().allMatch(Character::isDigit));
  }

  /**
   * One page in the forms values are searched in, each with the page word every character came
   * from. Never printed: it holds the page text (PII-8).
   */
  private static final class PageIndex {

    private final PageText text;
    private final boolean[] covered;
    // Canonical words with a space around each; letters and digits only; runs of digit-only words.
    private final Indexed words = new Indexed();
    private final Indexed joined = new Indexed();
    private final Indexed digits = new Indexed();

    PageIndex(TextPage page) {
      this.text = PageText.of(page);
      this.covered = new boolean[text.wordCount()];
      words.append(" ", 0);
      for (int i = 0; i < covered.length; i++) {
        String canonical = LeakChecker.canonical(page.words().get(i).text());
        if (canonical.isEmpty()) {
          continue;
        }
        for (String word : canonical.split(" ")) {
          words.append(word + " ", i);
          joined.append(word, i);
          // Any other word ends a run of digits.
          digits.append(word.chars().allMatch(Character::isDigit) ? word : " ", i);
        }
      }
    }

    void cover(PiiSpan span) {
      if (span.pageNo() != text.pageNo()) {
        return;
      }
      for (int i = 0; i < covered.length; i++) {
        covered[i] |= text.wordStart(i) < span.end() && text.wordEnd(i) > span.start();
      }
    }

    String textOf(PiiSpan span) {
      return span.pageNo() == text.pageNo() ? text.text().substring(span.start(), span.end()) : "";
    }

    /** Covers the uncovered copies of {@code needle} outside seller data and returns them. */
    List<PiiSpan> copies(String needle, PiiType type, DocumentContext ctx) {
      var matches = new ArrayList<int[]>();
      for (int[] match : words.find(" " + needle + " ")) {
        // The match starts at the space that belongs to the word before.
        matches.add(new int[] {words.wordAt(match[0] + 1), words.wordAt(match[1] - 1)});
      }
      String compact = needle.replace(" ", "");
      if (compact.length() < needle.length() && compact.length() >= MIN_JOINED) {
        joined.find(compact).forEach(m -> matches.add(joined.wordsOf(m)));
      }
      String number = LeakChecker.Haystack.digitsOf(needle);
      if (number.length() >= LeakChecker.MIN_DIGITS) {
        digits.find(number).forEach(m -> matches.add(digits.wordsOf(m)));
      }
      var copies = new ArrayList<PiiSpan>();
      for (int[] match : matches) {
        if (!ctx.isSellerData(span(match[0], match[1], type))) {
          coverRest(match[0], match[1], type, copies);
        }
      }
      return copies;
    }

    /** One span per run of words in {@code first..last} that no span covers yet. */
    private void coverRest(int first, int last, PiiType type, List<PiiSpan> copies) {
      int i = first;
      while (i <= last) {
        if (covered[i]) {
          i++;
          continue;
        }
        int start = i;
        while (i <= last && !covered[i]) {
          covered[i++] = true;
        }
        copies.add(span(start, i - 1, type));
      }
    }

    private PiiSpan span(int first, int last, PiiType type) {
      return new PiiSpan(text.pageNo(), text.wordStart(first), text.wordEnd(last), type, DETECTOR);
    }
  }

  /** Text with the index of the page word each character came from. */
  private static final class Indexed {

    private final StringBuilder text = new StringBuilder();
    private final List<Integer> wordOf = new ArrayList<>();

    void append(String part, int word) {
      text.append(part);
      for (int i = 0; i < part.length(); i++) {
        wordOf.add(word);
      }
    }

    int wordAt(int index) {
      return wordOf.get(index);
    }

    /** First and last page word of a match. */
    int[] wordsOf(int[] match) {
      return new int[] {wordAt(match[0]), wordAt(match[1])};
    }

    /** First and last character of every occurrence, overlapping ones included. */
    List<int[]> find(String needle) {
      var found = new ArrayList<int[]>();
      for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
        found.add(new int[] {at, at + needle.length() - 1});
      }
      return found;
    }
  }
}
