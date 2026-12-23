package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.IndianStates;
import dev.invoiceintel.pii.internal.Labels;
import dev.invoiceintel.pii.internal.PageLayout;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The name and street parts printed under the document's buyer headings, to recognise the buyer in
 * text that looks like seller data (ADR-39). City, state and PIN are left out, because the seller
 * can share them, and so are short parts such as "8th Floor". Text is compared as in {@link
 * LeakChecker}. It holds PII, so {@link #toString()} shows nothing.
 */
final class BuyerDetails {

  /** A numbered part of an address line needs this many words to identify the buyer. */
  private static final int MIN_PART_WORDS = 3;

  private static final Pattern STATE =
      Pattern.compile("(?i)\\b(?:" + IndianStates.alternation() + ")\\b");

  private final Set<String> values;

  private BuyerDetails(Set<String> values) {
    this.values = Set.copyOf(values);
  }

  /**
   * @param stops labels that end a buyer block
   */
  static BuyerDetails of(TextLayer layer, List<String> stops) {
    var values = new HashSet<String>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      for (PageLayout.Block block :
          layout.blocks(
              Labels.BUYER_ANCHORS, stops, List.of(), PageLayout.Alignment.LEFT_OR_RIGHT)) {
        for (int i = 0; i < block.lines().size(); i++) {
          addLine(layout.text(block.lines().get(i)), i == 0, values);
        }
      }
    }
    values.removeIf(PiiWords::isTooShort);
    return new BuyerDetails(values);
  }

  private static void addLine(String line, boolean first, Set<String> values) {
    String[] parts = line.split(",");
    if (first && parts.length > 0) {
      values.add(parts[0]); // the name
    }
    if (isStreet(line)) {
      values.add(line);
    }
    for (String part : parts) {
      if (isStreet(part) && PiiWords.count(part) >= MIN_PART_WORDS) {
        values.add(part);
      }
    }
  }

  private static boolean isStreet(String text) {
    return text.chars().anyMatch(Character::isDigit)
        && text.chars().anyMatch(Character::isLetter)
        && !STATE.matcher(text).find();
  }

  /** Whether {@code text} holds the buyer's name or a part of their street address. */
  boolean in(String text) {
    LeakChecker.Haystack haystack = LeakChecker.Haystack.of(text);
    return values.stream().anyMatch(haystack::contains);
  }

  @Override
  public String toString() {
    return "BuyerDetails";
  }
}
