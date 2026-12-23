package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.IndianStates;
import dev.invoiceintel.pii.internal.Labels;
import dev.invoiceintel.pii.internal.PageLayout;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Tags the seller block as seller data before detection runs (architecture.md §6.3): the lines
 * after a "Sold By", "Seller", "Supplier" or "Ship From" anchor in the anchor's column, up to the
 * next known label or a vertical gap, plus seller ID lines (PAN, GSTIN, VAT/TIN...) right below it
 * even after a gap. Also tagged (ADR-39): the centred company footer under "Registered Office" with
 * its contact lines, and the "For &lt;company&gt;" line above "Authorized Signatory". Seller name,
 * address and IDs are not PII (specs.md §6.1).
 *
 * <p>The three ADR-39 kinds are skipped when they hold the buyer's name or street line.
 */
public final class SellerBlockTagger {

  private static final List<String> STOPS =
      Stream.of(
              Labels.SECTION_LABELS,
              Labels.BUYER_ANCHORS,
              Labels.SELLER_ANCHORS,
              Labels.SHIP_FROM_ANCHORS)
          .flatMap(List::stream)
          .toList();

  private static final Pattern STATE =
      Pattern.compile("(?i)\\b(?:" + IndianStates.alternation() + ")\\b");

  /** Ranges of each page's {@link PageText} that hold seller data. */
  public List<TextRange> tag(TextLayer layer) {
    Set<String> buyer = buyerLines(layer);
    var ranges = new ArrayList<TextRange>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      var words = new ArrayList<Integer>();
      // Left edge only: a buyer line taken for seller data would stay readable.
      layout
          .blocks(Labels.SELLER_ANCHORS, STOPS, Labels.SELLER_ID_LABELS, PageLayout.Alignment.LEFT)
          .forEach(block -> words.addAll(words(block)));
      // These headings are weaker evidence, so the buyer's own details overrule them (ADR-39).
      Stream.of(
              layout
                  .blocks(Labels.SHIP_FROM_ANCHORS, STOPS, List.of(), PageLayout.Alignment.LEFT)
                  .stream()
                  .map(SellerBlockTagger::words),
              layout
                  .blocks(
                      Labels.COMPANY_FOOTER_ANCHORS,
                      STOPS,
                      Labels.COMPANY_CONTACT_LABELS,
                      PageLayout.Alignment.CENTRE)
                  .stream()
                  .map(SellerBlockTagger::words),
              layout.linesCaptioned("For", Labels.SIGNATURE_LABELS).stream())
          .flatMap(blocks -> blocks)
          .filter(block -> !holdsAny(layout.text(block), buyer))
          .forEach(words::addAll);
      ranges.addAll(WordRuns.ranges(PageText.of(page), words));
    }
    return List.copyOf(ranges);
  }

  private static List<Integer> words(PageLayout.Block block) {
    return Stream.concat(Stream.of(block.anchorWords()), block.lines().stream())
        .flatMap(List::stream)
        .toList();
  }

  private static boolean holdsAny(String text, Set<String> lines) {
    return lines.stream().anyMatch(line -> PiiWords.contains(text, line));
  }

  /**
   * The lines that identify the buyer in every buyer block: the name, and lines with a number
   * (house, street) unless they name a state, because city, state and PIN can equal the seller's.
   */
  private static Set<String> buyerLines(TextLayer layer) {
    var lines = new HashSet<String>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      for (PageLayout.Block block :
          layout.blocks(
              Labels.BUYER_ANCHORS, STOPS, List.of(), PageLayout.Alignment.LEFT_OR_RIGHT)) {
        for (int i = 0; i < block.lines().size(); i++) {
          String text = layout.text(block.lines().get(i));
          boolean street = text.chars().anyMatch(Character::isDigit) && !STATE.matcher(text).find();
          if ((i == 0 || street) && !PiiWords.isTooShort(text)) {
            lines.add(text);
          }
        }
      }
    }
    return lines;
  }
}
