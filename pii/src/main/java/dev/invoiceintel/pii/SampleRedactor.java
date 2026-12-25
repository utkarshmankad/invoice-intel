package dev.invoiceintel.pii;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import dev.invoiceintel.text.Word;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Redacts a document for the public sample set (UC6, architecture.md §6.10, ADR-42). It is stricter
 * than the PII stage, because a published file can't be taken back:
 *
 * <ul>
 *   <li>Hand-labelled PII is hidden as well as detected PII, also inside seller data.
 *   <li>Long identifiers (invoice reference numbers, payment and tracking IDs) are hidden outside
 *       seller data, whatever their type.
 *   <li>Pages keep recognized words only ({@link ImageRedactor#keepWords}): QR codes, barcodes,
 *       signatures and text the text layer doesn't know are left out.
 * </ul>
 *
 * <p>Nothing is stored and no vault entry is made, so the result can't be reversed.
 */
public final class SampleRedactor {

  /** An unbroken run of letters and digits this long, with enough digits, is an identifier. */
  private static final Pattern LONG_RUN = Pattern.compile("[A-Za-z0-9]{12,}");

  private static final int MIN_ID_DIGITS = 6;

  /** The type given to long identifiers; it only names the rule, nothing is replaced by it. */
  private static final PiiType ID_TYPE = PiiType.INVOICE_NUMBER;

  /** A word no document has, so a value can't match across two seller ranges. */
  private static final String RANGE_BREAK = " zqxzq ";

  private static final Set<PiiType> SHAREABLE = Set.of(PiiType.PERSON, PiiType.ADDRESS);

  private final BiFunction<TextLayer, DocumentContext, List<PiiSpan>> detector;
  private final SpanMerger merger = new SpanMerger();
  private final CopyFinder copyFinder = new CopyFinder();
  private final ImageRedactor imageRedactor = new ImageRedactor();
  private final RedactedPdf redactedPdf;

  /**
   * @param dpi resolution of the page images, which sets the PDF page size
   */
  public SampleRedactor(PiiDetectors detectors, int dpi) {
    this(Objects.requireNonNull(detectors, "detectors")::detect, dpi);
  }

  SampleRedactor(BiFunction<TextLayer, DocumentContext, List<PiiSpan>> detector, int dpi) {
    this.detector = detector;
    this.redactedPdf = new RedactedPdf(dpi);
  }

  /**
   * The irreversibly redacted document.
   *
   * @param labelled hand-labelled PII, located in the layer's {@link PageText}
   * @param pageImages the images the word boxes were measured on, by page number
   * @throws IllegalArgumentException if a page has no readable image or a span doesn't fit its page
   */
  public Sample redact(
      DocumentId documentId,
      TextLayer layer,
      Collection<PiiSpan> labelled,
      Map<Integer, byte[]> pageImages) {
    DocumentContext ctx = DocumentContext.of(documentId, layer);
    var found = new ArrayList<PiiSpan>(detector.apply(layer, ctx));
    found.addAll(labelled);
    List<PiiSpan> merged = merger.merge(layer, found, ctx.sellerRanges());
    var hidden = new ArrayList<PiiSpan>(labelled);
    copyFinder.addCopies(layer, merged, ctx).stream()
        .filter(span -> !ctx.isSellerData(span))
        .forEach(hidden::add);

    Map<Integer, PageText> texts = new HashMap<>();
    layer.pages().forEach(page -> texts.put(page.pageNo(), PageText.of(page)));
    var values = new HashSet<Value>();
    for (PiiSpan span : hidden) {
      PageText text = texts.get(span.pageNo());
      if (text == null || span.end() > text.text().length()) {
        throw new IllegalArgumentException("span doesn't fit page " + span.pageNo());
      }
      var words = new ArrayList<String>();
      text.wordsIn(span.start(), span.end()).forEach(word -> words.add(word.text()));
      values.add(new Value(span.type(), String.join(" ", words)));
    }

    var pages = new ArrayList<byte[]>();
    for (TextPage page : layer.pages()) {
      byte[] image = pageImages.get(page.pageNo());
      if (image == null) {
        throw new IllegalArgumentException("no image for page " + page.pageNo());
      }
      var spans = new ArrayList<PiiSpan>(longIdentifiers(texts.get(page.pageNo()), page, ctx));
      hidden.stream().filter(span -> span.pageNo() == page.pageNo()).forEach(spans::add);
      pages.add(imageRedactor.keepWords(page, spans, image));
    }
    return new Sample(redactedPdf.build(pages), values, sellerText(texts, ctx));
  }

  private static List<PiiSpan> longIdentifiers(PageText text, TextPage page, DocumentContext ctx) {
    var spans = new ArrayList<PiiSpan>();
    List<Word> words = page.words();
    for (int i = 0; i < words.size(); i++) {
      if (!isLongIdentifier(words.get(i).text())) {
        continue;
      }
      var span =
          new PiiSpan(page.pageNo(), text.wordStart(i), text.wordEnd(i), ID_TYPE, "sample:long-id");
      if (!ctx.isSellerData(span)) {
        spans.add(span);
      }
    }
    return spans;
  }

  static boolean isLongIdentifier(String word) {
    return LONG_RUN
        .matcher(word)
        .results()
        .anyMatch(run -> run.group().chars().filter(Character::isDigit).count() >= MIN_ID_DIGITS);
  }

  private static String sellerText(Map<Integer, PageText> texts, DocumentContext ctx) {
    var seller = new StringBuilder();
    for (TextRange range : ctx.sellerRanges()) {
      seller
          .append(texts.get(range.pageNo()).text(), range.start(), range.end())
          .append(RANGE_BREAK);
    }
    return seller.toString();
  }

  /** A hidden value; {@link #toString()} leaves it out (PII-8). */
  private record Value(PiiType type, String text) {
    @Override
    public String toString() {
      return "Value[type=" + type + "]";
    }
  }

  /** The redacted PDF, and a check of the text published beside it against what was hidden. */
  public static final class Sample {

    private final byte[] pdf;
    private final Set<Value> hidden;
    private final LeakChecker.Haystack seller;

    private Sample(byte[] pdf, Set<Value> hidden, String sellerText) {
      this.pdf = pdf;
      this.hidden = Set.copyOf(hidden);
      this.seller = LeakChecker.Haystack.of(sellerText);
    }

    public byte[] pdf() {
      return pdf.clone();
    }

    /**
     * The types of hidden values that {@code text} contains, compared as in the leak check (PII-6).
     * As there, a name or place that is also in the seller's details doesn't count (ADR-36).
     */
    public Set<PiiType> hiddenValuesIn(String text) {
      var haystack = LeakChecker.Haystack.of(text);
      Set<PiiType> types = EnumSet.noneOf(PiiType.class);
      for (Value value : hidden) {
        if (haystack.contains(value.text())
            && !(SHAREABLE.contains(value.type()) && seller.contains(value.text()))) {
          types.add(value.type());
        }
      }
      return types;
    }

    @Override
    public String toString() {
      return "Sample[bytes=" + pdf.length + ", hidden=" + hidden.size() + "]";
    }
  }
}
