package dev.invoiceintel.pii;

import static dev.invoiceintel.pii.Layouts.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.text.PageRenderer;
import dev.invoiceintel.text.PdfTextExtractor;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import dev.invoiceintel.text.Word;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SampleRedactorTest {

  private static final int DPI = 72;
  private static final int GREY = new Color(120, 120, 120).getRGB();
  private static final int BLACK = Color.BLACK.getRGB();
  private static final int WHITE = Color.WHITE.getRGB();

  private final TextLayer layer =
      Layouts.page(
          line(40, 60, "Sold By: Example Traders Pune"),
          line(40, 200, "Meera Samplewala Pune"),
          line(40, 240, "Reference 1a2b3c4d5e6f7a8b9c0d Widget"));

  /** Finds nothing, so only labels and the sample's own rules hide anything. */
  private final SampleRedactor redactor = new SampleRedactor((l, ctx) -> List.of(), DPI);

  @Test
  void redact_labelledValue_isBlackAndOtherWordsKeepTheirPixels() throws IOException {
    BufferedImage page = render(redactor.redact(id(), layer, List.of(label("Meera")), grey()));

    assertThat(pixel(page, "Meera")).isEqualTo(BLACK);
    assertThat(pixel(page, "Widget")).isEqualTo(GREY);
  }

  @Test
  void redact_areaWithoutWords_isBlank() throws IOException {
    // The whole source page is grey, as if a QR code or signature filled it.
    BufferedImage page = render(redactor.redact(id(), layer, List.of(label("Meera")), grey()));

    assertThat(page.getRGB(400, 500)).isEqualTo(WHITE);
    assertThat(page.getRGB(10, 10)).isEqualTo(WHITE);
  }

  @Test
  void redact_longIdentifier_isBlackWithoutALabel() throws IOException {
    BufferedImage page = render(redactor.redact(id(), layer, List.of(), grey()));

    assertThat(pixel(page, "1a2b3c4d5e6f7a8b9c0d")).isEqualTo(BLACK);
    assertThat(pixel(page, "Meera")).isEqualTo(GREY);
  }

  @Test
  void redact_detectedValue_isBlack() throws IOException {
    var detecting = new SampleRedactor((l, ctx) -> List.of(label("Samplewala")), DPI);

    BufferedImage page = render(detecting.redact(id(), layer, List.of(), grey()));

    assertThat(pixel(page, "Samplewala")).isEqualTo(BLACK);
  }

  @Test
  void redact_labelInsideSellerData_isStillBlack() throws IOException {
    assertThat(DocumentContext.of(id(), layer).isSellerData(label("Traders"))).isTrue();

    BufferedImage page = render(redactor.redact(id(), layer, List.of(label("Traders")), grey()));

    assertThat(pixel(page, "Traders")).isEqualTo(BLACK);
  }

  @Test
  void redact_pdf_hasNoTextLayer() {
    byte[] pdf = redactor.redact(id(), layer, List.of(), grey()).pdf();

    assertThat(new PdfTextExtractor().extract(pdf).pages())
        .singleElement()
        .satisfies(page -> assertThat(page.words()).isEmpty());
  }

  @Test
  void hiddenValuesIn_hiddenNameInText_isReportedByType() {
    var sample = redactor.redact(id(), layer, List.of(label("Meera"), label("Samplewala")), grey());

    assertThat(sample.hiddenValuesIn("Gift for MEERA")).containsExactly(PiiType.PERSON);
    assertThat(sample.hiddenValuesIn("Widget")).isEmpty();
    assertThat(sample.toString()).doesNotContain("Meera");
  }

  @Test
  void hiddenValuesIn_placeAlsoInSellerData_isNoLeak() {
    PageText text = PageText.of(layer.pages().getFirst());
    int at = text.text().lastIndexOf("Pune");
    var place = new PiiSpan(1, at, at + 4, PiiType.ADDRESS, "label");

    var sample = redactor.redact(id(), layer, List.of(place), grey());

    assertThat(sample.hiddenValuesIn("Example Traders, Pune")).isEmpty();
  }

  @Test
  void hiddenValuesIn_longIdentifier_isReportedEvenInsideAWord() {
    var sample = redactor.redact(id(), layer, List.of(), grey());

    assertThat(sample.hiddenValuesIn("Widget (1a2b3c4d5e6f7a8b9c0d)"))
        .containsExactly(PiiType.INVOICE_NUMBER);
    // Hidden wherever it is printed, so it isn't published from the label alone either.
    assertThat(sample.hiddenValuesIn("Ref:998877665544")).containsExactly(PiiType.INVOICE_NUMBER);
    assertThat(sample.hiddenValuesIn("INVOICE_NUMBER_ABCD2345")).isEmpty();
  }

  @Test
  void longIdentifier_alsoInSellerData_staysReadable() throws IOException {
    TextLayer repeated =
        Layouts.page(
            line(40, 60, "Sold By: Example Traders"),
            line(40, 72, "GSTIN: 27ABCDE1234F1Z5"),
            line(40, 300, "Repeated 27ABCDE1234F1Z5"));
    var sample = redactor.redact(id(), repeated, List.of(), grey());

    Word last = repeated.pages().getFirst().words().getLast();
    assertThat(
            render(sample).getRGB((int) (last.x() + last.w() / 2), (int) (last.y() + last.h() / 2)))
        .isEqualTo(GREY);
    assertThat(sample.hiddenValuesIn("27ABCDE1234F1Z5")).isEmpty();
  }

  @Test
  void longIdentifier_sharingOnlyDigitsWithTheSeller_isHidden() throws IOException {
    TextLayer similar =
        Layouts.page(
            line(40, 60, "Sold By: Example Traders 411001"),
            line(40, 300, "Reference abcd411001efgh"));
    var sample = redactor.redact(id(), similar, List.of(), grey());

    Word last = similar.pages().getFirst().words().getLast();
    assertThat(
            render(sample).getRGB((int) (last.x() + last.w() / 2), (int) (last.y() + last.h() / 2)))
        .isEqualTo(BLACK);
    assertThat(sample.hiddenValuesIn("abcd411001efgh")).containsExactly(PiiType.INVOICE_NUMBER);
  }

  @Test
  void hiddenValuesIn_addressSharingOnlyDigitsWithTheSeller_isReported() {
    TextLayer similar =
        Layouts.page(
            line(40, 60, "Sold By: Example Traders 411001"), line(40, 300, "Plot-411001 Widget"));
    int at = PageText.of(similar.pages().getFirst()).text().indexOf("Plot");
    var address = new PiiSpan(1, at, at + "Plot-411001".length(), PiiType.ADDRESS, "label");

    var sample = redactor.redact(id(), similar, List.of(address), grey());

    assertThat(sample.hiddenValuesIn("Plot 411001")).containsExactly(PiiType.ADDRESS);
  }

  @Test
  void masked_hiddenValues_areReplacedAndTheRestIsKept() {
    var sample = redactor.redact(id(), layer, List.of(label("Meera Samplewala")), grey());

    assertThat(sample.masked("Gift for MEERA, Samplewala with card"))
        .contains("Gift for [REDACTED] with card");
    assertThat(sample.masked("Ref:998877665544 Widget")).contains("[REDACTED] Widget");
    assertThat(sample.masked("Blue  Widget")).contains("Blue  Widget");
  }

  /** One hidden value inside another must not leave the rest of the longer one readable. */
  @Test
  void masked_overlappingValues_hidesTheLongestOne() {
    var sample =
        redactor.redact(id(), layer, List.of(label("Meera"), label("Meera Samplewala")), grey());

    assertThat(sample.masked("For Meera Samplewala only")).contains("For [REDACTED] only");
    assertThat(sample.masked("MeeraSamplewala")).contains("[REDACTED]");
  }

  // Made-up PANs are split, so the secret scan (.gitleaks.toml) doesn't take them for real ones.

  /** The fourth letter of a PAN is P for a person, and a GSTIN holds the PAN. */
  @Test
  void redact_taxIdsOfAnIndividualSeller_areHidden() throws IOException {
    TextLayer seller = sellerWithIds("ABCPX" + "1234F", "27ABCPX1234F1Z5");
    var sample = redactor.redact(id(), seller, List.of(), grey());

    assertThat(colourOf(sample, seller, "ABCPX" + "1234F")).isEqualTo(BLACK);
    assertThat(colourOf(sample, seller, "GSTIN:27ABCPX1234F1Z5")).isEqualTo(BLACK);
    assertThat(colourOf(sample, seller, "Traders")).isEqualTo(GREY);
    assertThat(sample.hiddenValuesIn("ABCPX" + "1234F")).containsExactly(PiiType.PAN);
    assertThat(sample.masked("27ABCPX1234F1Z5")).contains("[REDACTED]");
    assertThat(sample.hid("ABCPX" + "1234F")).isTrue();
    assertThat(sample.hid("27ABCPX1234F1Z5")).isTrue();
    // Not on the page, so nothing shows that it is hidden there.
    assertThat(sample.hid("QRSPX" + "9876K")).isFalse();
    assertThat(sample.hiddenValuesIn("QRSPX" + "9876K")).containsExactly(PiiType.PAN);
  }

  @Test
  void redact_individualsTaxIdSplitAcrossWords_isHidden() throws IOException {
    TextLayer seller = sellerWithIds("ABCPX 1234F", "27 ABCPX 1234F 1Z5");
    var sample = redactor.redact(id(), seller, List.of(), grey());

    assertThat(colourOf(sample, seller, "ABCPX")).isEqualTo(BLACK);
    assertThat(colourOf(sample, seller, "1234F")).isEqualTo(BLACK);
    assertThat(colourOf(sample, seller, "1Z5")).isEqualTo(BLACK);
    assertThat(colourOf(sample, seller, "Traders")).isEqualTo(GREY);
    assertThat(sample.hid("ABCPX" + "1234F")).isTrue();
  }

  @Test
  void masked_individualsTaxIdSplitAcrossWords_isReplacedWhole() {
    var sample = redactor.redact(id(), layer, List.of(), grey());

    assertThat(sample.hiddenValuesIn("Fee ABCPX 1234F")).containsExactly(PiiType.PAN);
    assertThat(sample.masked("Fee ABCPX 1234F paid")).contains("Fee [REDACTED] paid");
    assertThat(sample.masked("Fee 27 ABCPX-1234F 1Z5 paid")).contains("Fee [REDACTED] paid");
    assertThat(sample.hiddenValuesIn("Fee ABCCX 1234F")).isEmpty();
  }

  @Test
  void redact_taxIdsOfACompanySeller_stayReadable() throws IOException {
    TextLayer seller = sellerWithIds("ABCCX" + "1234F", "27ABCCX1234F1Z5");
    var sample = redactor.redact(id(), seller, List.of(), grey());

    assertThat(colourOf(sample, seller, "ABCCX" + "1234F")).isEqualTo(GREY);
    assertThat(colourOf(sample, seller, "GSTIN:27ABCCX1234F1Z5")).isEqualTo(GREY);
    assertThat(sample.hiddenValuesIn("ABCCX" + "1234F 27ABCCX1234F1Z5")).isEmpty();
  }

  private static TextLayer sellerWithIds(String pan, String gstin) {
    return Layouts.page(
        line(40, 60, "Sold By: Example Traders"),
        line(40, 72, "PAN No: " + pan),
        line(40, 84, "GSTIN:" + gstin));
  }

  private static int colourOf(SampleRedactor.Sample sample, TextLayer layer, String word)
      throws IOException {
    Word at =
        layer.pages().getFirst().words().stream()
            .filter(w -> w.text().equals(word))
            .findFirst()
            .orElseThrow();
    return render(sample).getRGB((int) (at.x() + at.w() / 2), (int) (at.y() + at.h() / 2));
  }

  @Test
  void redact_missingPageImage_throws() {
    DocumentId id = id();
    assertThatThrownBy(() -> redactor.redact(id, layer, List.of(), Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("no image for page 1");
  }

  @ParameterizedTest
  @CsvSource({
    "1a2b3c4d5e6f7a8b9c0d, true",
    "ID:123456789012, true",
    "B07XYZ1234, false",
    "Uncharacteristically, false",
    "85176290, false",
    "'1,23,456.00', false"
  })
  void isLongIdentifier_byLengthAndDigits(String word, boolean expected) {
    assertThat(SampleRedactor.isLongIdentifier(word)).isEqualTo(expected);
  }

  private PiiSpan label(String value) {
    int at = PageText.of(layer.pages().getFirst()).text().indexOf(value);
    return new PiiSpan(1, at, at + value.length(), PiiType.PERSON, "label");
  }

  private static DocumentId id() {
    return DocumentId.random();
  }

  private Map<Integer, byte[]> grey() {
    TextPage page = layer.pages().getFirst();
    var image =
        new BufferedImage((int) page.width(), (int) page.height(), BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    graphics.setColor(new Color(GREY));
    graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
    graphics.dispose();
    var out = new ByteArrayOutputStream();
    try {
      ImageIO.write(image, "png", out);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return Map.of(1, out.toByteArray());
  }

  private static BufferedImage render(SampleRedactor.Sample sample) throws IOException {
    var png = new AtomicReference<byte[]>();
    new PageRenderer(DPI).render(sample.pdf(), (bytes, pageNo) -> png.set(bytes));
    return ImageIO.read(new ByteArrayInputStream(png.get()));
  }

  /** The colour in the middle of the first word that is {@code text}. */
  private int pixel(BufferedImage image, String text) {
    Word word =
        layer.pages().getFirst().words().stream()
            .filter(w -> w.text().equals(text))
            .findFirst()
            .orElseThrow();
    return image.getRGB((int) (word.x() + word.w() / 2), (int) (word.y() + word.h() / 2));
  }
}
