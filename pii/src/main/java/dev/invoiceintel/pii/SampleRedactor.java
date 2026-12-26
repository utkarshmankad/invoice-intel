package dev.invoiceintel.pii;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import dev.invoiceintel.text.Word;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Redacts a document for the public sample set (UC6, architecture.md §6.10, ADR-42). It is stricter
 * than the PII stage, because a published file can't be taken back:
 *
 * <ul>
 *   <li>Hand-labelled PII is hidden as well as detected PII, also inside seller data.
 *   <li>Long identifiers (invoice reference numbers, payment and tracking IDs) are hidden unless
 *       the seller's details hold them too, whatever their type.
 *   <li>The PAN and GSTIN of a seller who is a person are hidden (ADR-45).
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

  /** A person's PAN has P as its fourth letter; a GSTIN is two digits, the PAN and three more. */
  private static final Pattern PERSONAL_TAX_ID =
      Pattern.compile("(?i)(\\d{2}(?=[A-Z0-9]{11}Z[A-Z0-9]))?([A-Z]{3}P[A-Z]\\d{4}[A-Z])");

  private static final int GSTIN_SUFFIX = 3;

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

    texts.values().forEach(text -> addPersonalTaxIds(text, hidden, values));

    var seller = SellerText.of(sellerText(texts, ctx));
    var pages = new ArrayList<byte[]>();
    for (TextPage page : layer.pages()) {
      byte[] image = pageImages.get(page.pageNo());
      if (image == null) {
        throw new IllegalArgumentException("no image for page " + page.pageNo());
      }
      var spans = new ArrayList<PiiSpan>(longIdentifiers(texts.get(page.pageNo()), page, seller));
      hidden.stream().filter(span -> span.pageNo() == page.pageNo()).forEach(spans::add);
      pages.add(imageRedactor.keepWords(page, spans, image));
    }
    return new Sample(redactedPdf.build(pages), values, seller);
  }

  private static void addPersonalTaxIds(PageText text, List<PiiSpan> hidden, Set<Value> values) {
    for (TaxId id : TaxId.in(text.text())) {
      // The PAN counts on its own too: digits before it may belong to the word in front.
      values.add(new Value(PiiType.PAN, id.pan()));
      if (id.type() == PiiType.GSTIN) {
        values.add(new Value(PiiType.GSTIN, id.value()));
      }
      hidden.add(
          new PiiSpan(text.pageNo(), id.start(), id.end(), id.type(), "sample:personal-tax-id"));
    }
  }

  /**
   * A person's PAN or GSTIN at {@code [start, end)} of a text, found without the text's spaces and
   * punctuation, which can split it.
   */
  private record TaxId(PiiType type, String pan, String value, int start, int end) {

    static List<TaxId> in(String text) {
      var compact = new StringBuilder();
      var offsets = new ArrayList<Integer>();
      for (int i = 0; i < text.length(); i++) {
        if (Character.isLetterOrDigit(text.charAt(i))) {
          compact.append(text.charAt(i));
          offsets.add(i);
        }
      }
      var ids = new ArrayList<TaxId>();
      Matcher id = PERSONAL_TAX_ID.matcher(compact);
      while (id.find()) {
        boolean gstin = id.group(1) != null;
        int end = gstin ? id.end() + GSTIN_SUFFIX : id.end();
        ids.add(
            new TaxId(
                gstin ? PiiType.GSTIN : PiiType.PAN,
                id.group(2),
                compact.substring(id.start(), end),
                offsets.get(id.start()),
                offsets.get(end - 1) + 1));
      }
      return ids;
    }

    @Override
    public String toString() {
      return "TaxId[type=" + type + "]";
    }
  }

  private static List<PiiSpan> longIdentifiers(PageText text, TextPage page, SellerText seller) {
    var spans = new ArrayList<PiiSpan>();
    List<Word> words = page.words();
    for (int i = 0; i < words.size(); i++) {
      if (hasLongIdentifier(words.get(i).text(), seller)) {
        spans.add(
            new PiiSpan(
                page.pageNo(), text.wordStart(i), text.wordEnd(i), ID_TYPE, "sample:long-id"));
      }
    }
    return spans;
  }

  /** Whether {@code text} holds a long identifier that isn't one of the seller's (its GSTIN). */
  private static boolean hasLongIdentifier(String text, SellerText seller) {
    return LONG_RUN
        .matcher(text)
        .results()
        .map(MatchResult::group)
        .anyMatch(run -> isLongIdentifier(run) && !seller.hasRun(run));
  }

  /** Whether {@code text} holds the PAN of a person, alone or in a GSTIN. */
  public static boolean isPersonalTaxId(String text) {
    return !TaxId.in(text).isEmpty();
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

  /**
   * What the seller's details hold, matched exactly: this decides what may stay readable, so the
   * leak check's looser matching (digits only, words run together) would let buyer data through.
   *
   * @param words the canonical words with a space on both sides
   * @param runs every long run, as printed
   */
  private record SellerText(String words, Set<String> runs) {

    static SellerText of(String text) {
      return new SellerText(
          " " + LeakChecker.canonical(text) + " ",
          LONG_RUN.matcher(text).results().map(MatchResult::group).collect(Collectors.toSet()));
    }

    boolean hasWords(String value) {
      return words.contains(" " + LeakChecker.canonical(value) + " ");
    }

    boolean hasRun(String run) {
      return runs.contains(run);
    }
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

    static final String MASK = "[REDACTED]";

    private final byte[] pdf;
    private final Set<Value> hidden;
    private final SellerText seller;

    private Sample(byte[] pdf, Set<Value> hidden, SellerText seller) {
      this.pdf = pdf;
      this.hidden = Set.copyOf(hidden);
      this.seller = seller;
    }

    public byte[] pdf() {
      return pdf.clone();
    }

    /**
     * The types of hidden values that {@code text} contains, compared as in the leak check (PII-6).
     * As there, a name or place that is also in the seller's details doesn't count (ADR-36). A long
     * identifier counts whether or not it is on a page.
     */
    public Set<PiiType> hiddenValuesIn(String text) {
      var haystack = LeakChecker.Haystack.of(text);
      Set<PiiType> types = EnumSet.noneOf(PiiType.class);
      for (Value value : hidden) {
        if (haystack.contains(value.text()) && !isSellers(value)) {
          types.add(value.type());
        }
      }
      if (hasLongIdentifier(text, seller)) {
        types.add(ID_TYPE);
      }
      if (types.isEmpty() && isPersonalTaxId(text)) {
        types.add(PiiType.PAN);
      }
      return types;
    }

    /**
     * {@code text} with {@value #MASK} in place of the words that hold hidden values, as they are
     * blacked out in the PDF; unchanged if there are none. Empty if a value is still found
     * afterwards, so the text can't be published.
     */
    public Optional<String> masked(String text) {
      if (hiddenValuesIn(text).isEmpty()) {
        return Optional.of(text);
      }
      List<String> words = List.of(text.strip().split("\\s+"));
      var masked = new BitSet(words.size());
      int offset = 0;
      List<TaxId> taxIds = TaxId.in(String.join(" ", words));
      for (int i = 0; i < words.size(); i++) {
        int start = offset;
        int end = start + words.get(i).length();
        if (hasLongIdentifier(words.get(i), seller)
            || taxIds.stream().anyMatch(id -> id.start() < end && id.end() > start)) {
          masked.set(i);
        }
        offset = end + 1;
      }
      // Value by value: a short value inside a longer one must not end the search for the longer.
      for (Value value : hidden) {
        if (!isSellers(value)) {
          mark(words, value.text(), masked);
        }
      }
      var out = new ArrayList<String>();
      for (int i = 0; i < words.size(); i++) {
        if (!masked.get(i)) {
          out.add(words.get(i));
        } else if (i == 0 || !masked.get(i - 1)) {
          out.add(MASK);
        }
      }
      String result = String.join(" ", out);
      return hiddenValuesIn(result).isEmpty() ? Optional.of(result) : Optional.empty();
    }

    /** Whether exactly this value was found on a page, and so is blacked out in the PDF. */
    public boolean hid(String value) {
      String wanted = LeakChecker.canonical(value);
      return hidden.stream().anyMatch(v -> LeakChecker.canonical(v.text()).equals(wanted));
    }

    /** Marks the shortest runs of words in which {@code value} is found. */
    private static void mark(List<String> words, String value, BitSet masked) {
      for (int start = 0; start < words.size(); start++) {
        for (int end = start + 1; end <= words.size(); end++) {
          if (holds(words, start, end, value)) {
            // Without its first word the run no longer holds the value: it starts here.
            if (!holds(words, start + 1, end, value)) {
              masked.set(start, end);
            }
            break;
          }
        }
      }
    }

    private static boolean holds(List<String> words, int start, int end, String value) {
      return start < end
          && LeakChecker.Haystack.of(String.join(" ", words.subList(start, end))).contains(value);
    }

    private boolean isSellers(Value value) {
      return SHAREABLE.contains(value.type()) && seller.hasWords(value.text());
    }

    @Override
    public String toString() {
      return "Sample[bytes=" + pdf.length + ", hidden=" + hidden.size() + "]";
    }
  }
}
