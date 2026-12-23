package dev.invoiceintel.pipeline.piiscore;

import static dev.invoiceintel.pipeline.piiscore.PiiSpanType.ADDRESS;
import static dev.invoiceintel.pipeline.piiscore.PiiSpanType.PERSON;
import static org.assertj.core.api.Assertions.assertThat;

import dev.invoiceintel.pii.TextRange;
import dev.invoiceintel.pipeline.piiscore.PiiMiss.Reason;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Synthetic page text and spans only (testing.md). */
class MissClassifierTest {

  private static final String SELLER = "Sold By Example Traders Pune ";

  private static List<PiiMiss> classify(String page, LabelSpan label, PageSpan... detected) {
    return MissClassifier.classify(Map.of(1, page), List.of(label), List.of(detected), List.of());
  }

  private static LabelSpan label(PiiSpanType type, String text) {
    return new LabelSpan(type, 1, text);
  }

  /** The last occurrence of {@code text} on the page. */
  private static PageSpan last(PiiSpanType type, String page, String text) {
    int start = page.lastIndexOf(text);
    return new PageSpan(type, 1, start, start + text.length());
  }

  @Test
  void classify_hiddenOccurrence_isNoMiss() {
    String page = "Bill To Asha Fakename";

    assertThat(classify(page, label(PERSON, "Asha Fakename"), last(PERSON, page, "Asha Fakename")))
        .isEmpty();
  }

  @Test
  void classify_textNotOnPageOrPageMissing_isNotOnPage() {
    assertThat(classify("Bill To", label(PERSON, "Asha Fakename")))
        .containsExactly(new PiiMiss(PERSON, Reason.NOT_ON_PAGE, true));
    assertThat(classify("Bill To", new LabelSpan(PERSON, 2, "Asha")))
        .containsExactly(new PiiMiss(PERSON, Reason.NOT_ON_PAGE, false));
  }

  @Test
  void classify_onlyStateStillReadable_isStateName() {
    String page = "Bill To Pune, MAHARASHTRA";

    assertThat(classify(page, label(ADDRESS, "Pune, Maharashtra"), last(ADDRESS, page, "Pune,")))
        .containsExactly(new PiiMiss(ADDRESS, Reason.STATE_NAME, true));
    assertThat(classify(page, label(ADDRESS, "Maharashtra")))
        .containsExactly(new PiiMiss(ADDRESS, Reason.STATE_NAME, false));
  }

  @Test
  void classify_lessThanHalfHidden_isPartlyHidden() {
    String page = "Bill To 12 Test Lane Pune";

    assertThat(classify(page, label(ADDRESS, "12 Test Lane Pune"), last(ADDRESS, page, "Pune")))
        .containsExactly(new PiiMiss(ADDRESS, Reason.PARTLY_HIDDEN, true));
  }

  @Test
  void classify_shortNumberThatIsAlsoAQuantity_isTooShort() {
    String page = "Qty 12 Bill To 12";

    assertThat(classify(page, label(ADDRESS, "12"), last(ADDRESS, page, "12")))
        .containsExactly(new PiiMiss(ADDRESS, Reason.TOO_SHORT, false));
  }

  @Test
  void classify_inSellerDataAndHiddenForBuyer_isSellerShared() {
    String page = SELLER + "Bill To Pune";

    assertThat(
            MissClassifier.classify(
                Map.of(1, page),
                List.of(label(ADDRESS, "Pune")),
                List.of(last(ADDRESS, page, "Pune")),
                List.of(new TextRange(1, 0, SELLER.length() - 1))))
        .containsExactly(new PiiMiss(ADDRESS, Reason.SELLER_SHARED, false));
  }

  @Test
  void classify_buyerBlockTaggedAsSeller_isSellerOnly() {
    String page = "Sold By Example Traders Asha Fakename";

    assertThat(
            MissClassifier.classify(
                Map.of(1, page),
                List.of(label(PERSON, "Asha Fakename")),
                List.of(),
                List.of(new TextRange(1, 0, page.length()))))
        .containsExactly(new PiiMiss(PERSON, Reason.SELLER_ONLY, true));
  }

  @Test
  void classify_partlyInSellerRangeOrOnOtherPage_isNotSellerData() {
    String page = "Sold By Asha Fakename";

    assertThat(
            MissClassifier.classify(
                Map.of(1, page),
                List.of(label(PERSON, "Asha Fakename")),
                List.of(),
                List.of(new TextRange(1, 0, 12), new TextRange(2, 0, 99))))
        .containsExactly(new PiiMiss(PERSON, Reason.NEVER_DETECTED, true));
  }

  @Test
  void classify_shorterFormOfHiddenValue_isHiddenElsewhere() {
    String page = "Dear Asha Fakename Bill To Mr Asha Fakename";

    assertThat(
            classify(page, label(PERSON, "Asha Fakename"), last(PERSON, page, "Mr Asha Fakename")))
        .containsExactly(new PiiMiss(PERSON, Reason.HIDDEN_ELSEWHERE, true));
  }

  @Test
  void classify_copyOfOccurrenceHiddenByTwoSpans_isHiddenElsewhere() {
    String page = "Dear Asha Fakename Bill To Asha Fakename";

    assertThat(
            classify(
                page,
                label(PERSON, "Asha Fakename"),
                last(PERSON, page, "Asha"),
                last(ADDRESS, page, "Fakename")))
        .containsExactly(new PiiMiss(PERSON, Reason.HIDDEN_ELSEWHERE, true));
  }

  @Test
  void classify_neverHidden_isNeverDetected() {
    assertThat(classify("Bill To Asha Fakename", label(PERSON, "Asha")))
        .containsExactly(new PiiMiss(PERSON, Reason.NEVER_DETECTED, false));
  }

  @Test
  void classify_anyDocument_explainsEveryMissTheMetricCounts() {
    String page = "Qty 12 Dear Asha Bill To Asha Fakename 12 Test Lane Pune Goa";
    List<LabelSpan> labels =
        List.of(
            label(PERSON, "Asha"),
            label(PERSON, "Asha Fakename"),
            label(ADDRESS, "12"),
            label(ADDRESS, "Test Lane Pune"),
            label(ADDRESS, "Goa"),
            label(ADDRESS, "Not Printed"));
    List<PageSpan> detected = List.of(last(PERSON, page, "Asha Fakename"));

    PiiCounts counts = PiiSpanMetric.score(Map.of(1, page), labels, detected).total();

    assertThat(MissClassifier.classify(Map.of(1, page), labels, detected, List.of()))
        .hasSize((int) (counts.expected() - counts.found()))
        .extracting(PiiMiss::reason)
        .containsExactlyInAnyOrder(
            Reason.HIDDEN_ELSEWHERE,
            Reason.TOO_SHORT,
            Reason.TOO_SHORT,
            Reason.NEVER_DETECTED,
            Reason.STATE_NAME,
            Reason.NOT_ON_PAGE);
  }
}
