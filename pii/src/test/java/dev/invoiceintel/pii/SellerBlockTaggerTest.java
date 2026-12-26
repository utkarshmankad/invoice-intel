package dev.invoiceintel.pii;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.text.TextLayer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Hand-made layouts with made-up values (testing.md); fixture invoices: AddressBlockDetectorTest.
 */
class SellerBlockTaggerTest {

  private final SellerBlockTagger tagger = new SellerBlockTagger();

  private static boolean tagged(TextLayer layer, String value) {
    String text = PageText.of(layer.pages().getFirst()).text();
    int at = text.indexOf(value);
    assertThat(at).as("value present").isNotNegative();
    DocumentContext ctx = DocumentContext.of(DocumentId.random(), layer);
    return ctx.isSellerData(new PiiSpan(1, at, at + value.length(), PiiType.ADDRESS, "t"));
  }

  /**
   * A page with a buyer block above the given lines, because without one weak blocks don't count.
   */
  private static TextLayer pageWithBuyer(Layouts.Line... lines) {
    var all = new ArrayList<Layouts.Line>();
    all.add(Layouts.lineEndingAt(550, 40, "Billing Address :"));
    all.add(Layouts.lineEndingAt(550, 52, "Aarav Testwala"));
    all.add(Layouts.lineEndingAt(550, 64, "77 Sample Street"));
    all.addAll(List.of(lines));
    return Layouts.page(all.toArray(Layouts.Line[]::new));
  }

  @Test
  void tag_sellerIdAfterGap_isBridged() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Sold By :"),
            Layouts.line(40, 112, "Fixture Traders LLP"),
            Layouts.line(40, 124, "Unit 4, Ring Road"),
            Layouts.line(40, 160, "GSTIN: 07FIXTURE01"),
            Layouts.line(40, 172, "PAN No: FIXTUREPAN"),
            Layouts.line(40, 220, "Rohan Fixturekar"));

    assertThat(tagged(layer, "Fixture Traders LLP")).isTrue();
    assertThat(tagged(layer, "Unit 4, Ring Road")).isTrue();
    assertThat(tagged(layer, "GSTIN: 07FIXTURE01")).isTrue();
    assertThat(tagged(layer, "PAN No: FIXTUREPAN")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
  }

  /** Some invoices print the seller without a "Sold By" label, next to the buyer. */
  @Test
  void tag_companyBesideTheBuyerHeading_isTaggedWithItsIds() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 40, "Fixture Seller Services Pvt Ltd"),
            Layouts.line(40, 52, "Unit 4, Ring Road"),
            Layouts.line(40, 64, "Mumbai 400001"),
            Layouts.line(40, 100, "PAN No: FIXTUREPAN"),
            Layouts.line(40, 180, "Order Number: 1"));

    assertThat(tagged(layer, "Unit 4, Ring Road")).isTrue();
    assertThat(tagged(layer, "Mumbai 400001")).isTrue();
    assertThat(tagged(layer, "PAN No: FIXTUREPAN")).isTrue();
    assertThat(tagged(layer, "Order Number: 1")).isFalse();
    assertThat(tagged(layer, "Aarav Testwala")).isFalse();
    assertThat(tagged(layer, "77 Sample Street")).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "Rohan Fixturekar, Unit 4 Ring Road", // no company name
    "Fixture Traders Ltd, 77 Sample Street", // the buyer's street
    "Fixture Traders Ltd, Aarav Testwala" // the buyer's name
  })
  void tag_otherTextBesideTheBuyerHeading_isNotTagged(String first, String second) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 40, first),
            Layouts.line(40, 52, second),
            Layouts.lineEndingAt(550, 40, "Billing Address :"),
            Layouts.lineEndingAt(550, 52, "Aarav Testwala"),
            Layouts.lineEndingAt(550, 64, "77 Sample Street"));

    assertThat(tagged(layer, first)).isFalse();
    assertThat(tagged(layer, second)).isFalse();
  }

  /** As in "Ship From" blocks: without a label the number could be the buyer's. */
  @Test
  void tag_contactLinesOfAnUnlabelledBlock_areNotTagged() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 40, "Fixture Traders Ltd"),
            Layouts.line(40, 52, "Phone: 9876543210"),
            Layouts.line(40, 64, "someone@example.test"),
            Layouts.line(40, 76, "Unit 4 Ring Road"));

    assertThat(tagged(layer, "9876543210")).isFalse();
    assertThat(tagged(layer, "someone@example.test")).isFalse();
    assertThat(tagged(layer, "Unit 4 Ring Road")).isTrue();
  }

  @Test
  void tag_companyBesideABuyerHeadingWithoutAName_isNotTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 40, "Fixture Traders Ltd"),
            Layouts.line(40, 52, "Unit 4 Ring Road"),
            Layouts.lineEndingAt(550, 40, "Billing Address :"));

    assertThat(tagged(layer, "Unit 4 Ring Road")).isFalse();
  }

  @Test
  void tag_nameOnAnchorLine_isTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Seller: Demotronics"), Layouts.line(40, 112, "Mumbai 400001"));

    assertThat(tagged(layer, "Seller: Demotronics")).isTrue();
    assertThat(tagged(layer, "Mumbai 400001")).isTrue();
  }

  @Test
  void tag_otherColumnAndNextSection_areNotTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Supplier"),
            Layouts.line(40, 112, "Fixture Traders"),
            Layouts.line(320, 100, "Billing Address"),
            Layouts.line(320, 112, "Rohan Fixturekar"),
            Layouts.line(40, 124, "Invoice Number: 42"));

    assertThat(tagged(layer, "Fixture Traders")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
    assertThat(tagged(layer, "Invoice Number: 42")).isFalse();
  }

  @Test
  void tag_lineSharingOnlyTheRightEdge_isNotTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Sold By"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar, 12 Test Lane"));

    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Ship From :", "Ships From :"})
  void tag_shipFromBlock_isTagged(String anchor) {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 100, anchor),
            Layouts.line(40, 112, "Fixture Warehouse, Jaipur 302001"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.line(40, 140, "Rohan Fixturekar, 12 Test Lane"));

    assertThat(tagged(layer, "Fixture Warehouse, Jaipur 302001")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
    assertThat(tagged(layer, "12 Test Lane")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Regd Office :", "Regd. Office:", "Registered Office :"})
  void tag_centredCompanyFooter_isTaggedUpToItsContactLines(String anchor) {
    TextLayer layer =
        pageWithBuyer(
            Layouts.lineCentredAt(297, 688, "Rohan Fixturekar"),
            Layouts.lineCentredAt(297, 700, anchor + " Fixture Services Private Limited"),
            Layouts.lineCentredAt(297, 716, "8th Floor, Test Center"),
            Layouts.lineCentredAt(297, 732, "Pune"),
            Layouts.lineCentredAt(297, 764, "Telephone : 020 5550 0100"),
            Layouts.lineCentredAt(297, 776, "Email : help@fixture.example"),
            Layouts.lineCentredAt(297, 808, "Rohan Kumar Fixturekar"));

    assertThat(tagged(layer, "Fixture Services Private Limited")).isTrue();
    assertThat(tagged(layer, "8th Floor, Test Center")).isTrue();
    assertThat(tagged(layer, "Pune")).isTrue();
    assertThat(tagged(layer, "020 5550 0100")).isTrue();
    assertThat(tagged(layer, "help@fixture.example")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
    assertThat(tagged(layer, "Rohan Kumar Fixturekar")).isFalse();
  }

  @Test
  void tag_footerInAnotherColumn_isNotTagged() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.lineCentredAt(200, 700, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(480, 712, "Rohan Fixturekar"));

    assertThat(tagged(layer, "Fixture Services")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Authorized Signatory", "Authorised Signatory"})
  void tag_companyAboveSignature_isTagged(String signature) {
    TextLayer rightAligned =
        pageWithBuyer(
            Layouts.lineEndingAt(550, 500, "For Demotronics Private Limited :"),
            Layouts.lineEndingAt(550, 550, signature));
    TextLayer leftAligned =
        pageWithBuyer(
            Layouts.line(40, 300, "Sold By : Demotronics"),
            Layouts.line(300, 500, "For Demotronics"),
            Layouts.line(40, 512, "Rohan Fixturekar"),
            Layouts.line(300, 560, signature));

    assertThat(tagged(rightAligned, "Demotronics Private Limited")).isTrue();
    assertThat(tagged(leftAligned, "For Demotronics")).isTrue();
    assertThat(tagged(leftAligned, "Rohan Fixturekar")).isFalse();
  }

  @Test
  void tag_forLineWithoutSignatureRightBelow_isNotTagged() {
    TextLayer nothingBelow = Layouts.page(Layouts.line(40, 500, "For Rohan Fixturekar"));
    TextLayer otherLineBetween =
        Layouts.page(
            Layouts.line(40, 500, "For Rohan Fixturekar"),
            Layouts.line(40, 512, "12 Test Lane"),
            Layouts.line(40, 560, "Authorized Signatory"));
    TextLayer farAbove =
        Layouts.page(
            Layouts.line(40, 100, "For Rohan Fixturekar"),
            Layouts.line(40, 560, "Authorized Signatory"));

    assertThat(tagger.tag(nothingBelow)).isEmpty();
    assertThat(tagger.tag(otherLineBetween)).isEmpty();
    assertThat(tagger.tag(farAbove)).isEmpty();
  }

  @ParameterizedTest(name = "{0} / {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        // The buyer's name, or only the street, marks a block as the buyer's.
        "Rohan Fixturekar             | 9 Other Road",
        "ROHAN FIXTUREKAR,            | 9 Other Road",
        "Someone Else                 | 12 Test Lane",
        // OCR joined or split the words.
        "RohanFixturekar              | 9 Other Road",
        "Someone Else                 | 12 TestLane",
      })
  void tag_blockWithBuyerDetails_isNeverSellerData(String first, String second) {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 124, "12 Test Lane"),
            Layouts.lineEndingAt(550, 136, "PUNE, MAHARASHTRA, 411001"),
            Layouts.line(40, 200, "Ships From :"),
            Layouts.line(40, 212, first),
            Layouts.line(40, 224, second),
            Layouts.lineEndingAt(550, 500, "For " + first + " " + second),
            Layouts.lineEndingAt(550, 550, "Authorized Signatory"),
            Layouts.lineCentredAt(297, 700, "Registered Office : " + first),
            Layouts.lineCentredAt(297, 712, second));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Rohan Fixturekar", "Flat 12 Test Lane"})
  void tag_buyerAddressOnOneLine_isComparedByItsParts(String shipFrom) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, "Rohan Fixturekar, Flat 12 Test Lane, Pune, Maharashtra 411001"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, shipFrom),
            Layouts.line(40, 224, "Pune, Maharashtra 411001"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_buyerLineBelowSellerIds_endsTheSellerBlock() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 124, "12 Test Lane"),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Fixture Traders LLP"),
            Layouts.line(40, 224, "PAN No: FIXTUREPAN"),
            Layouts.line(40, 236, "Rohan  Fixturekar"),
            Layouts.line(40, 248, "Somewhere Else"));

    assertThat(tagged(layer, "Fixture Traders LLP")).isTrue();
    assertThat(tagged(layer, "PAN No: FIXTUREPAN")).isTrue();
    assertThat(tagged(layer, "Somewhere Else")).isFalse();
    String text = PageText.of(layer.pages().getFirst()).text();
    int at = text.lastIndexOf("Rohan Fixturekar");
    assertThat(
            DocumentContext.of(DocumentId.random(), layer)
                .isSellerData(new PiiSpan(1, at, at + 16, PiiType.PERSON, "t")))
        .isFalse();
  }

  @Test
  void tag_sharedFloorOrCity_doesNotMakeABlockTheBuyers() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 124, "8th Floor, 12 Test Lane"),
            Layouts.lineEndingAt(550, 136, "Pune"),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(297, 712, "8th Floor, Test Center, Pune"));

    assertThat(tagged(layer, "8th Floor, Test Center, Pune")).isTrue();
  }

  @Test
  void tag_weakBlocksWithoutKnownBuyer_areNotTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 500, "For Fixture Services Ltd"),
            Layouts.lineEndingAt(550, 550, "Authorized Signatory"),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Services Ltd"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_footerOrSignatureWithoutSellerName_isNotTagged() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Demotronics"),
            Layouts.lineEndingAt(550, 500, "For Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 550, "Authorized Signatory"),
            Layouts.lineCentredAt(297, 700, "Registered Office : Rohan Fixturekar"),
            Layouts.lineCentredAt(297, 712, "care of Demotronics Ltd"));

    assertThat(tagged(layer, "Demotronics")).isTrue();
    assertThat(tagged(layer, "For Rohan Fixturekar")).isFalse();
    assertThat(tagged(layer, "Registered Office : Rohan Fixturekar")).isFalse();
  }

  @ParameterizedTest(name = "{0} / {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "Phone: +91 98765 43210      | Telephone : 9876543210",
        "Phone: 9876543210           | Contact : 98765-43210",
        "Email: rohan@buyer.example  | Email : ROHAN@buyer.example",
        // Two numbers, or a PIN next to the number.
        "9876543210/9123456780       | Telephone : 9876543210",
        "9876543210 / 9123456780     | Telephone : 9123456780",
        "Pune 411001 9876543210      | Telephone : 9876543210",
        "9876543210 411001           | Telephone : 9876543210",
        "9198765 43210                | Telephone : 98765 43210",
      })
  void tag_footerWithBuyersContact_isNotTagged(String buyerLine, String footerLine) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Ship To :"),
            Layouts.line(40, 112, "Rohan Fixturekar"),
            Layouts.line(40, 124, buyerLine),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(297, 712, footerLine));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Phone: 98765 43210", "rohan@buyer.example", "+91-98765 43210"})
  void tag_contactLineInShipFrom_isNotTagged(String contact) {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"),
            Layouts.line(40, 224, contact),
            Layouts.line(40, 236, "Jaipur 302001"));

    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
    assertThat(tagged(layer, contact)).isFalse();
    assertThat(tagged(layer, "Jaipur 302001")).isTrue();
  }

  @ParameterizedTest(name = "{0} / {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "Mr. Rohan Fixturekar       | Rohan Fixturekar",
        "Name: Rohan Fixturekar     | Fixturekar Rohan",
        "Rohan Kumar Fixturekar     | Rohan Fixturekar",
        "Rohan Fixturekar           | Rohan Kumar Fixturekar",
        "Smt Fixturekar             | Fixturekar",
        // OCR joined the words around a middle initial; a name in another script.
        "Rohan K Fixturekar         | RohanKFixturekar",
        "रोहन परीक्षणकर                 | रोहन परीक्षणकर",
      })
  void tag_buyerNameWrittenDifferently_isRecognised(String buyer, String shipFrom) {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, buyer),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, shipFrom));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_buyerAddressPartWithoutNumber_isRecognised() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 124, "Sample Residency, Test Nagar"),
            Layouts.lineEndingAt(550, 136, "NAVI MUMBAI, MAHARASHTRA, 400701"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Sample Residency"),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(297, 712, "Ground Floor, Navi Mumbai"));

    assertThat(tagged(layer, "Ground Floor, Navi Mumbai")).isTrue();
    String text = PageText.of(layer.pages().getFirst()).text();
    int at = text.lastIndexOf("Sample Residency");
    assertThat(
            DocumentContext.of(DocumentId.random(), layer)
                .isSellerData(new PiiSpan(1, at, at + 16, PiiType.ADDRESS, "t")))
        .isFalse();
  }

  @Test
  void tag_buildingOnTheBuyersNameLine_isRecognised() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(
                40, 112, "Rohan Fixturekar, Sample Residency, Navi Mumbai, Maharashtra 400701"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Sample Residency"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_nameAndAddressOnOneLineWithoutComma_nameIsStillRecognised() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, "Rohan Fixturekar Flat 12 Test Lane"),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Fixture Traders LLP"),
            Layouts.line(40, 224, "Rohan Fixturekar"),
            Layouts.line(40, 236, "Somewhere Else"),
            Layouts.line(320, 100, "Ship To :"),
            Layouts.line(320, 112, "Aarav Testwala"),
            Layouts.line(320, 200, "Ship From :"),
            Layouts.line(320, 212, "Fixturekar Rohan"));

    assertThat(tagged(layer, "Fixture Traders LLP")).isTrue();
    assertThat(tagged(layer, "Somewhere Else")).isFalse();
    assertThat(tagged(layer, "Fixturekar Rohan")).isFalse();
  }

  @Test
  void tag_labelAboveTheBuyersName_isSkipped() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, "Name:"),
            Layouts.line(40, 124, "Rohan Fixturekar"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"),
            Layouts.lineEndingAt(550, 500, "For Rohan Fixturekar Ltd"),
            Layouts.lineEndingAt(550, 550, "Authorized Signatory"));

    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
    assertThat(tagged(layer, "For Rohan Fixturekar Ltd")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"1", "1 ", "a.", "a@", "@"})
  void tag_veryLongLine_isHandled(String repeated) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, "Rohan Fixturekar"),
            Layouts.line(40, 124, repeated.repeat(100_000)),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"));

    assertTimeoutPreemptively(
        Duration.ofSeconds(20), () -> assertThat(tagged(layer, "Fixture Warehouse")).isTrue());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "12 Test Lane",
        "Flat 12 Test Lane",
        "Test Road",
        "Name:",
        "Mr.",
        "Phone: 9876543210",
        "Email: someone@buyer.example",
        "R K",
        "नं. 12 Test Lane"
      })
  void tag_buyerBlockWithoutName_leavesWeakBlocksUntagged(String firstLine) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, firstLine),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Rohan Fixturekar"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_oneBuyerBlockWithoutName_leavesWeakBlocksUntagged() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 40, "Ship To :"),
            Layouts.line(40, 52, "12 Test Lane"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Rohan Fixturekar"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_emptyBuyerBlockBesideANamedOne_doesNotCount() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.line(40, 40, "Ship To :"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"));

    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Customer:",
        "Customer Name",
        "Buyer",
        "Consignee",
        "Recipient",
        "Attn",
        "Kind Attn:",
        "To",
        "M/s",
        "GSTIN: 27FIXTURE01",
        "PAN No: FIXTUREPAN",
        "PAN",
        "Delivery Instructions:",
      })
  void tag_labelInsteadOfTheBuyersName_isNoName(String label) {
    TextLayer onlyLabel =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, label),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Rohan Fixturekar"));
    TextLayer labelAndStreet =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, label),
            Layouts.line(40, 124, "12 Test Lane"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Rohan Fixturekar"));

    assertThat(tagger.tag(onlyLabel)).isEmpty();
    assertThat(tagger.tag(labelAndStreet)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Customer:", "Buyer", "Consignee :", "Kind Attn:", "To"})
  void tag_nameBelowANameLabel_isTheBuyersName(String label) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, label),
            Layouts.line(40, 124, "Rohan Fixturekar"),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Fixture Traders LLP"),
            Layouts.line(40, 224, "Rohan Fixturekar"),
            Layouts.line(40, 236, "Somewhere Else"),
            Layouts.line(320, 200, "Ship From :"),
            Layouts.line(320, 212, "Fixture Warehouse"));

    assertThat(tagged(layer, "Fixture Traders LLP")).isTrue();
    assertThat(tagged(layer, "Somewhere Else")).isFalse();
    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"GSTIN: 27FIXTURE01", "Delivery Instructions:"})
  void tag_lineBelowAnotherLabel_isMatchedButNoSureName(String label) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, label),
            Layouts.line(40, 124, "Rohan Fixturekar"),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Fixture Traders LLP"),
            Layouts.line(40, 224, "GSTIN: 07FIXTURE01"),
            Layouts.line(40, 236, "Rohan Fixturekar"),
            Layouts.line(320, 200, "Ship From :"),
            Layouts.line(320, 212, "Fixture Warehouse"));

    assertThat(tagged(layer, "GSTIN: 07FIXTURE01")).isTrue();
    String text = PageText.of(layer.pages().getFirst()).text();
    int at = text.lastIndexOf("Rohan Fixturekar");
    assertThat(
            DocumentContext.of(DocumentId.random(), layer)
                .isSellerData(new PiiSpan(1, at, at + 16, PiiType.PERSON, "t")))
        .isFalse();
    assertThat(tagged(layer, "Fixture Warehouse")).isFalse();
  }

  @Test
  void tag_buyerWhoseNameStartsLikeAnIdLabel_isStillAName() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Bill To :"),
            Layouts.line(40, 112, "Pan Testwala"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"),
            Layouts.line(320, 200, "Ship From :"),
            Layouts.line(320, 212, "Pan Testwala"));

    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
    assertThat(tagged(layer, "Pan Testwala")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Fixturekar", "R. Fixturekar", "Rohan", "Fixturekar House"})
  void tag_oneSharedNameWord_isEnoughInWeakBlocks(String written) {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, written),
            Layouts.lineEndingAt(550, 500, "For " + written + " Ltd"),
            Layouts.lineEndingAt(550, 550, "Authorized Signatory"),
            Layouts.lineCentredAt(297, 700, "Registered Office : " + written + " Ltd"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void tag_oneSharedNameWordInSoldBy_doesNotEndTheBlock() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Kumar Fixturekar"),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "Kumar Traders"),
            Layouts.line(40, 224, "Unit 4, Ring Road"));

    assertThat(tagged(layer, "Kumar Traders")).isTrue();
    assertThat(tagged(layer, "Unit 4, Ring Road")).isTrue();
  }

  @ParameterizedTest(name = "{0} / {1}")
  @CsvSource(
      delimiterString = " / ",
      value = {
        "Email/rohan@buyer.example / Contact : rohan@buyer.example",
        "Email-rohan@buyer.example / Contact : rohan@buyer.example",
        "E-mail_rohan@buyer.example / Contact : rohan@buyer.example",
        "Ph 1|rohan@buyer.example|x / Contact : rohan@buyer.example",
        "(rohan@buyer.example) / Contact : rohan@buyer.example",
        "Contact rohan@buyer.example / Email/rohan@buyer.example",
        "Contact rohan@buyer.example / Email-rohan@buyer.example",
      })
  void tag_emailJoinedToOtherText_isRecognised(String buyerLine, String footerLine) {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Ship To :"),
            Layouts.line(40, 112, "Rohan Fixturekar"),
            Layouts.line(40, 124, buyerLine),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(297, 712, footerLine));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @ParameterizedTest(name = "{0} / {1}")
  @CsvSource(
      delimiterString = " / ",
      value = {
        "R K / R K",
        "R.K. / R K",
        "Mr. R K / R. K.",
        "R K / Mr R K",
        "RK / R.K.",
        "R K, 12 Test Lane / R K, Somewhere",
      })
  void tag_initialsOnlyName_endsASoldByBlock(String buyer, String line) {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, buyer),
            Layouts.line(40, 200, "Sold By :"),
            Layouts.line(40, 212, "R K Traders"),
            Layouts.line(40, 224, line),
            Layouts.line(40, 236, "Elsewhere Road"),
            Layouts.line(320, 200, "Ship From :"),
            Layouts.line(320, 212, "Fixture Warehouse"));

    assertThat(tagged(layer, "R K Traders")).isTrue();
    assertThat(tagged(layer, "Elsewhere Road")).isFalse();
    assertThat(tagged(layer, "Fixture Warehouse")).isFalse();
  }

  @Test
  void tag_companyAsBuyer_doesNotMatchEveryCompany() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Testwala Private Limited"),
            Layouts.lineCentredAt(297, 700, "Registered Office : Fixture Private Limited"));

    assertThat(tagged(layer, "Fixture Private Limited")).isTrue();
  }

  @Test
  void tag_shipFromInTheBuyersCity_isTagged() {
    TextLayer layer =
        Layouts.page(
            Layouts.lineEndingAt(550, 100, "Billing Address :"),
            Layouts.lineEndingAt(550, 112, "Rohan Fixturekar"),
            Layouts.lineEndingAt(550, 124, "PUNE, MAHARASHTRA, 411001"),
            Layouts.line(40, 200, "Ship From :"),
            Layouts.line(40, 212, "Fixture Warehouse"),
            Layouts.line(40, 224, "PUNE, MAHARASHTRA, 411001"));

    assertThat(tagged(layer, "Fixture Warehouse")).isTrue();
  }

  @Test
  void tag_contactLineFarBelowFooter_isNotTagged() {
    TextLayer layer =
        pageWithBuyer(
            Layouts.lineCentredAt(297, 600, "Registered Office : Fixture Services Ltd"),
            Layouts.lineCentredAt(297, 700, "Contact : Rohan Fixturekar"));

    assertThat(tagged(layer, "Fixture Services")).isTrue();
    assertThat(tagged(layer, "Rohan Fixturekar")).isFalse();
  }

  @Test
  void tag_noSellerAnchor_tagsNothing() {
    TextLayer layer =
        Layouts.page(
            Layouts.line(40, 100, "Sellers' market"), Layouts.line(40, 112, "Fixture Traders"));

    assertThat(tagger.tag(layer)).isEmpty();
  }

  @Test
  void isSellerData_spanCrossingRangeEnd_isNotSeller() {
    var ctx = new DocumentContext(DocumentId.random(), List.of(new TextRange(1, 10, 20)));

    assertThat(ctx.isSellerData(new PiiSpan(1, 10, 20, PiiType.PAN, "t"))).isTrue();
    assertThat(ctx.isSellerData(new PiiSpan(1, 12, 21, PiiType.PAN, "t"))).isFalse();
    assertThat(ctx.isSellerData(new PiiSpan(1, 9, 15, PiiType.PAN, "t"))).isFalse();
    assertThat(ctx.isSellerData(new PiiSpan(2, 12, 15, PiiType.PAN, "t"))).isFalse();
    assertThat(new DocumentContext(DocumentId.random()).sellerRanges()).isEmpty();
  }

  @Test
  void textRange_invalidBounds_areRejected() {
    assertThatThrownBy(() -> new TextRange(0, 0, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TextRange(1, -1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TextRange(1, 3, 3)).isInstanceOf(IllegalArgumentException.class);
  }
}
