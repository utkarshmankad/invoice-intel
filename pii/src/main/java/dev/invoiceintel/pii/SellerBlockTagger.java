package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.Labels;
import dev.invoiceintel.pii.internal.PageLayout;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Tags the seller block as seller data before detection runs (architecture.md §6.3): the lines
 * after a "Sold By", "Seller", "Supplier" or "Ship From" anchor in the anchor's column, up to the
 * next known label or a vertical gap, plus seller ID lines (PAN, GSTIN, VAT/TIN...) right below it
 * even after a gap. Also tagged (ADR-39): the centred company footer under "Registered Office" with
 * its contact lines, and the "For &lt;company&gt;" line above "Authorized Signatory". Seller name,
 * address and IDs are not PII (specs.md §6.1).
 *
 * <p>The three ADR-39 kinds are skipped when they hold {@link BuyerDetails}, and a "Sold By" block
 * ends there.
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

  /** Ranges of each page's {@link PageText} that hold seller data. */
  public List<TextRange> tag(TextLayer layer) {
    BuyerDetails buyer = BuyerDetails.of(layer, STOPS);
    var ranges = new ArrayList<TextRange>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      var words = new ArrayList<Integer>();
      // Left edge only: a buyer line taken for seller data would stay readable.
      layout
          .blocks(Labels.SELLER_ANCHORS, STOPS, Labels.SELLER_ID_LABELS, PageLayout.Alignment.LEFT)
          .forEach(block -> words.addAll(wordsUpToBuyer(layout, block, buyer)));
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
          .filter(block -> !buyer.in(layout.text(block)))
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

  /** A "Sold By" block is the seller's, but it ends where the buyer's details start. */
  private static List<Integer> wordsUpToBuyer(
      PageLayout layout, PageLayout.Block block, BuyerDetails buyer) {
    var words = new ArrayList<Integer>(block.anchorWords());
    for (List<Integer> line : block.lines()) {
      if (buyer.in(layout.text(line))) {
        break;
      }
      words.addAll(line);
    }
    return words;
  }
}
