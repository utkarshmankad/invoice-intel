package dev.invoiceintel.pii;

import static org.assertj.core.api.Assertions.assertThat;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** PII-1, ADR-36: synthetic values only. */
class CopyFinderTest {

  private static final DocumentId DOC = DocumentId.random();

  private final CopyFinder finder = new CopyFinder();

  /** Texts of the spans added when only the first occurrence of {@code value} was detected. */
  private List<String> copies(TextLayer layer, PiiType type, String value) {
    String text = PageText.of(layer.pages().getFirst()).text();
    int start = text.indexOf(value);
    assertThat(start).isNotNegative();
    return copies(layer, List.of(new PiiSpan(1, start, start + value.length(), type, "rule")));
  }

  private List<String> copies(TextLayer layer, List<PiiSpan> found) {
    List<PiiSpan> all = finder.addCopies(layer, found, DocumentContext.of(DOC, layer));
    assertThat(all).containsAll(found);
    return all.stream()
        .filter(span -> !found.contains(span))
        .map(
            span -> {
              assertThat(span.detector()).isEqualTo(CopyFinder.DETECTOR);
              return PageText.of(layer.pages().get(span.pageNo() - 1))
                  .text()
                  .substring(span.start(), span.end());
            })
        .toList();
  }

  private static TextLayer twoLines(String first, String second) {
    return Layouts.page(Layouts.line(10, 10, first), Layouts.line(10, 60, second));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          Signed MEERA IYER       | MEERA IYER
          Signed: Meera-Iyer,     | Meera-Iyer,
          For MeeraIyer only      | MeeraIyer
          Attn:Meera Iyer today   | Attn:Meera Iyer
          """)
  void addCopies_nameInOtherForm_isHiddenAsWholeWords(String line, String copy) {
    assertThat(copies(twoLines("Deliver to Meera Iyer now", line), PiiType.PERSON, "Meera Iyer"))
        .containsExactly(copy);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          call 90000 00001 now    | 90000 00001
          call +91-90000-00001    | +91-90000-00001
          """)
  void addCopies_phoneGroupedDifferently_isHidden(String line, String copy) {
    assertThat(copies(twoLines("Phone 9000000001 or", line), PiiType.PHONE, "9000000001"))
        .containsExactly(copy);
  }

  @Test
  void addCopies_keepsTypeAndCoversOtherPages() {
    TextPage first = Layouts.page(Layouts.line(10, 10, "Meera Iyer")).pages().getFirst();
    TextPage other = Layouts.page(Layouts.line(10, 10, "Dear Meera Iyer")).pages().getFirst();
    var layer =
        new TextLayer(
            List.of(
                first,
                new TextPage(2, other.width(), other.height(), other.source(), other.words())));

    assertThat(
            finder.addCopies(
                layer,
                List.of(new PiiSpan(1, 0, 10, PiiType.PERSON, "rule")),
                new DocumentContext(DOC)))
        .containsExactly(
            new PiiSpan(1, 0, 10, PiiType.PERSON, "rule"),
            new PiiSpan(2, 5, 15, PiiType.PERSON, CopyFinder.DETECTOR));
  }

  @Test
  void addCopies_valueInSellerBlock_staysReadable() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(300, 10, "Zedville"),
            Layouts.line(10, 100, "Sold By :"),
            Layouts.line(10, 110, "Quux Traders"),
            Layouts.line(10, 120, "Plot 9, Zedville"));

    assertThat(copies(layer, PiiType.ADDRESS, "Zedville")).isEmpty();
  }

  @Test
  void addCopies_spanOfSellerData_isNoSource() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(10, 100, "Sold By :"),
            Layouts.line(10, 110, "Quux Traders"),
            Layouts.line(10, 200, "Quux Traders cable"));

    assertThat(copies(layer, PiiType.PERSON, "Quux Traders")).isEmpty();
  }

  @Test
  void addCopies_partOfAName_isNoCopy() {
    assertThat(
            copies(twoLines("To Meera Iyer now", "Meera brand soap"), PiiType.PERSON, "Meera Iyer"))
        .isEmpty();
  }

  @Test
  void addCopies_oneWordInsideALongerWord_isNoCopy() {
    assertThat(copies(twoLines("To Omkar now", "Omkareshwar soap"), PiiType.PERSON, "Omkar"))
        .isEmpty();
  }

  /** Amounts, quantities and state names must survive: extraction and tax rules need them. */
  @ParameterizedTest
  @ValueSource(strings = {"42", "12345", "A", "Karnataka", "West Bengal", "IN", "India"})
  void addCopies_valueTooCommonOrAState_isNotSpread(String value) {
    assertThat(
            copies(
                twoLines("Flat " + value + " Road", "Qty " + value + " x"), PiiType.ADDRESS, value))
        .isEmpty();
  }

  @Test
  void addCopies_copyPartlyHiddenAlready_hidesTheRestAndItsCopies() {
    // "Lotus" of the copy is already a span, so "Residency" is hidden alone, and then everywhere.
    TextLayer layer =
        Layouts.page(
            Layouts.line(10, 10, "Lotus Residency x"),
            Layouts.line(10, 60, "Lotus Residency y"),
            Layouts.line(10, 90, "Residency z"));

    assertThat(
            copies(
                layer,
                List.of(
                    new PiiSpan(1, 0, 15, PiiType.ADDRESS, "a"),
                    new PiiSpan(1, 18, 23, PiiType.PERSON, "b"))))
        .containsExactly("Residency", "Residency");
  }

  @Test
  void addCopies_resultRedactsWithoutOverlap_andLeavesNothingToDiagnose() throws Exception {
    TextLayer layer = twoLines("Deliver to Meera Iyer now", "Signed Meera Iyer Meera Iyer");
    DocumentContext ctx = DocumentContext.of(DOC, layer);
    var redactor =
        new TextRedactor(
            TestKeysets.tokens(TestKeysets.newTokenKeyset()),
            TestKeysets.vault(TestKeysets.newVaultKeyset()));

    TextRedactor.Result result =
        redactor.redact(
            layer,
            finder.addCopies(layer, List.of(new PiiSpan(1, 11, 21, PiiType.PERSON, "rule")), ctx),
            ctx,
            RedactionMode.PSEUDONYMIZE);

    assertThat(result.spans()).hasSize(3);
    assertThat(result.content().pages().getFirst().words())
        .noneMatch(word -> word.text().contains("Meera") || word.text().contains("Iyer"));
  }
}
