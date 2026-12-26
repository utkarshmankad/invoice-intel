package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.Labels;
import dev.invoiceintel.pii.internal.PageLayout;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Tags the seller block as seller data before detection runs (architecture.md §6.3): the lines
 * after a "Sold By", "Seller", "Supplier" or "Ship From" anchor in the anchor's column, up to the
 * next known label or a vertical gap, plus seller ID lines (PAN, GSTIN, VAT/TIN...) right below it
 * even after a gap. Also tagged (ADR-39): the centred company footer under "Registered Office" with
 * its contact lines, and the "For &lt;company&gt;" line above "Authorized Signatory". So is a block
 * without a label beside a buyer heading, if its first line is a company name. Seller name, address
 * and IDs are not PII (specs.md §6.1).
 *
 * <p>A "Sold By" block ends where {@link BuyerDetails} start. The other kinds are weaker evidence,
 * so they count only when the document shows the buyer's name and the part doesn't hold any of
 * them. A footer or signature line must also start with the seller's name or a company name, and
 * lines of a "Ship From" or unlabelled block with a phone number or email address never count.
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

  private static final Pattern COMPANY = Pattern.compile("(?i)\\b(?:limited|ltd|llp)\\b");

  /** Ranges of each page's {@link PageText} that hold seller data. */
  public List<TextRange> tag(TextLayer layer) {
    BuyerDetails buyer = BuyerDetails.of(layer, STOPS);
    var ranges = new ArrayList<TextRange>();
    List<String> sellers = sellerNames(layer, buyer);
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      var words = new ArrayList<Integer>();
      soldBy(layout).forEach(block -> words.addAll(wordsUpToBuyer(layout, block, buyer)));
      if (!buyer.isUnknown()) {
        weakParts(layout, sellers).stream()
            .filter(part -> !buyer.mayBeIn(layout.text(part.words())))
            .forEach(part -> words.addAll(part.sellerWords()));
      }
      ranges.addAll(WordRuns.ranges(PageText.of(page), words));
    }
    return List.copyOf(ranges);
  }

  /**
   * A part of the page that is probably the seller's.
   *
   * @param words all its words, to look for the buyer in
   * @param sellerWords the words to tag
   */
  private record Part(List<Integer> words, List<Integer> sellerWords) {}

  private static List<Part> weakParts(PageLayout layout, List<String> sellers) {
    var parts = new ArrayList<Part>();
    for (PageLayout.Block block :
        layout.blocks(Labels.SHIP_FROM_ANCHORS, STOPS, List.of(), PageLayout.Alignment.LEFT)) {
      parts.add(new Part(words(block), wordsWithoutContacts(layout, block)));
    }
    for (PageLayout.Block block :
        layout.blocks(
            Labels.COMPANY_FOOTER_ANCHORS,
            STOPS,
            Labels.COMPANY_CONTACT_LABELS,
            PageLayout.Alignment.CENTRE)) {
      if (!block.lines().isEmpty() && namesSeller(layout.text(block.lines().getFirst()), sellers)) {
        parts.add(new Part(words(block), words(block)));
      }
    }
    for (PageLayout.Block block :
        layout.blocksLeftOf(Labels.BUYER_ANCHORS, STOPS, Labels.SELLER_ID_LABELS)) {
      if (COMPANY.matcher(layout.text(block.lines().getFirst())).find()) {
        parts.add(new Part(words(block), wordsWithoutContacts(layout, block)));
      }
    }
    for (List<Integer> line : layout.linesCaptioned("For", Labels.SIGNATURE_LABELS)) {
      if (namesSeller(layout.text(line), sellers)) {
        parts.add(new Part(line, line));
      }
    }
    return parts;
  }

  /** The block without its lines that hold a phone number or email address. */
  private static List<Integer> wordsWithoutContacts(PageLayout layout, PageLayout.Block block) {
    var words = new ArrayList<Integer>(block.anchorWords());
    block.lines().stream()
        .filter(line -> !BuyerDetails.hasContact(layout.text(line)))
        .forEach(words::addAll);
    return words;
  }

  private static boolean namesSeller(String line, List<String> sellers) {
    return COMPANY.matcher(line).find()
        || sellers.stream().anyMatch(LeakChecker.Haystack.of(line)::contains);
  }

  /** The first line of each "Sold By" block, up to a comma. */
  private static List<String> sellerNames(TextLayer layer, BuyerDetails buyer) {
    var names = new ArrayList<String>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      for (PageLayout.Block block : soldBy(layout)) {
        if (!block.lines().isEmpty()) {
          String line = layout.text(block.lines().getFirst());
          String name = line.split(",", 2)[0];
          if (!buyer.in(line) && !PiiWords.isTooShort(name)) {
            names.add(name);
          }
        }
      }
    }
    return names;
  }

  // Left edge only: a buyer line taken for seller data would stay readable.
  private static List<PageLayout.Block> soldBy(PageLayout layout) {
    return layout.blocks(
        Labels.SELLER_ANCHORS, STOPS, Labels.SELLER_ID_LABELS, PageLayout.Alignment.LEFT);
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
