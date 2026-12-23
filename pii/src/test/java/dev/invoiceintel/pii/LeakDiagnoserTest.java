package dev.invoiceintel.pii;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.LeakFinding.Shape;
import dev.invoiceintel.pii.internal.PiiSpanRepository;
import dev.invoiceintel.text.TextLayer;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PII-6, ADR-35: synthetic values only; the keysets are generated per run. */
class LeakDiagnoserTest {

  private static final DocumentId DOC = DocumentId.random();

  private PiiVault vault;
  private TokenGenerator tokens;

  @BeforeEach
  void setUp() throws GeneralSecurityException {
    vault = TestKeysets.vault(TestKeysets.newVaultKeyset());
    tokens = TestKeysets.tokens(TestKeysets.newTokenKeyset());
  }

  /** Redacts the first occurrence of {@code value} only and diagnoses what is left. */
  private List<LeakFinding> diagnose(TextLayer layer, PiiType type, String value) {
    String text = PageText.of(layer.pages().getFirst()).text();
    int start = text.indexOf(value);
    assertThat(start).isNotNegative();
    return diagnose(layer, List.of(new PiiSpan(1, start, start + value.length(), type, "rule")));
  }

  private List<LeakFinding> diagnose(TextLayer layer, List<PiiSpan> spans) {
    TextRedactor.Result result =
        new TextRedactor(tokens, vault)
            .redact(layer, spans, new DocumentContext(DOC), RedactionMode.PSEUDONYMIZE);
    var rows = new ArrayList<PiiSpanRepository.Row>();
    for (int i = 0; i < result.spans().size(); i++) {
      PiiSpan span = result.spans().get(i);
      rows.add(
          new PiiSpanRepository.Row(
              span.pageNo(),
              span.start(),
              span.end(),
              new PiiSpanRepository.Box(0, 0, 1, 1),
              span.type().name(),
              span.detector(),
              result.replacements().get(i)));
    }
    return LeakDiagnoser.diagnose(vault, layer, rows, result.vaultEntries(), DOC);
  }

  @Test
  void diagnose_valueHiddenEverywhere_hasNoFinding() {
    TextLayer layer = Layouts.page(Layouts.line(10, 10, "Deliver to Meera Iyer today"));

    assertThat(diagnose(layer, PiiType.PERSON, "Meera Iyer")).isEmpty();
  }

  @Test
  void diagnose_secondCopyMissed_isFoundElsewhere() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(10, 10, "Deliver to Meera Iyer today"),
            Layouts.line(10, 60, "Signed MEERA IYER"));

    assertThat(diagnose(layer, PiiType.PERSON, "Meera Iyer"))
        .containsExactly(
            new LeakFinding(PiiType.PERSON, "rule", Shape.SEVERAL_WORDS, 0, 1, false, false));
  }

  @Test
  void diagnose_cityAlsoInSellerBlock_isFoundInSellerData() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(300, 10, "Zedville"),
            Layouts.line(10, 100, "Sold By :"),
            Layouts.line(10, 110, "Quux Traders"),
            Layouts.line(10, 120, "Plot 9, Zedville"));

    assertThat(diagnose(layer, PiiType.ADDRESS, "Zedville"))
        .containsExactly(
            new LeakFinding(PiiType.ADDRESS, "rule", Shape.ONE_WORD, 1, 0, false, false));
  }

  @Test
  void diagnose_digitsSplitDifferently_isJoinedOnly() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(10, 10, "Phone 9000000001 or"),
            Layouts.line(10, 60, "call 90000 00001 now"));

    assertThat(diagnose(layer, PiiType.PHONE, "9000000001"))
        .containsExactly(
            new LeakFinding(PiiType.PHONE, "rule", Shape.LONG_NUMBER, 0, 0, true, false));
  }

  @Test
  void diagnose_wordOfTheAnswerFormat_isMarked() {
    // "Address" is in every ADDRESS_ token, "currency" is a schema field, "SHIPPING" an enum value.
    TextLayer layer = Layouts.page(Layouts.line(10, 10, "Address Currency Shipping Zedville"));

    assertThat(
            diagnose(
                layer,
                List.of(
                    new PiiSpan(1, 0, 7, PiiType.ADDRESS, "a"),
                    new PiiSpan(1, 8, 16, PiiType.ADDRESS, "b"),
                    new PiiSpan(1, 17, 25, PiiType.PERSON, "c"),
                    new PiiSpan(1, 26, 34, PiiType.ADDRESS, "d"))))
        .extracting(LeakFinding::detectors, LeakFinding::answerFormat, LeakFinding::elsewhere)
        .containsExactlyInAnyOrder(tuple("a", true, 0), tuple("b", true, 0), tuple("c", true, 0));
  }

  @Test
  void diagnose_wordsAroundAReplacedWord_dontJoin() {
    TextLayer layer =
        Layouts.page(Layouts.line(10, 10, "Meera Iyer x"), Layouts.line(10, 60, "Meera Q7 Iyer"));

    assertThat(
            diagnose(
                layer,
                List.of(
                    new PiiSpan(1, 0, 10, PiiType.PERSON, "name"),
                    new PiiSpan(1, 19, 21, PiiType.ADDRESS, "flat"))))
        .isEmpty();
  }

  @Test
  void diagnose_shortNumber_hasThatShape() {
    TextLayer layer =
        Layouts.page(Layouts.line(10, 10, "Flat 42 Road"), Layouts.line(10, 60, "Qty 42"));

    assertThat(diagnose(layer, PiiType.ADDRESS, "42"))
        .singleElement()
        .extracting(LeakFinding::shape, LeakFinding::elsewhere)
        .containsExactly(Shape.SHORT_NUMBER, 1);
  }
}
