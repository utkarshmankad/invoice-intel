package dev.invoiceintel.app;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.common.fixtures.InvoiceType;
import dev.invoiceintel.common.fixtures.SyntheticInvoiceGenerator;
import dev.invoiceintel.ingest.IngestService;
import dev.invoiceintel.pii.RedactedPageReader;
import dev.invoiceintel.pipeline.PipelineService;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What an image strategy sends to the model (EXT-2, PII-1, PII-5, ADR-43): the page's readable
 * words, and nothing the PII stage can't read, such as a QR code.
 */
@SpringBootTest(
    properties = {
      "jobrunr.background-job-server.enabled=false",
      "invoice-intel.llm.extraction.model=local",
      "invoice-intel.llm.extraction.strategy=hybrid"
    })
@ActiveProfiles("test")
@Import({
  TestcontainersConfiguration.class,
  TestAdminConfiguration.class,
  TestPiiKeysConfiguration.class
})
class HybridExtractIT {

  /** A square in the empty bottom right corner, in PDF points from the bottom left. */
  private static final int CODE_X = 540;

  private static final int CODE_Y = 15;
  private static final int CODE_SIZE = 30;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final WireMockServer WIREMOCK = new WireMockServer(wireMockConfig().dynamicPort());

  @Autowired IngestService ingest;
  @Autowired PipelineService pipeline;
  @Autowired RedactedPageReader redactedPages;

  @DynamicPropertySource
  static void modelServer(DynamicPropertyRegistry registry) {
    WIREMOCK.start();
    registry.add("invoice-intel.llm.ollama.base-url", WIREMOCK::baseUrl);
  }

  @AfterAll
  static void stopModelServer() {
    WIREMOCK.stop();
  }

  @Test
  void codeOnThePage_isNotInTheImageSentToTheModel() throws IOException {
    WIREMOCK.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        JSON.writeValueAsString(
                            Map.of(
                                "model",
                                "stub",
                                "message",
                                Map.of("role", "assistant", "content", "{}"),
                                "done",
                                true)))));
    byte[] pdf =
        withCode(
            SyntheticInvoiceGenerator.toPdf(
                SyntheticInvoiceGenerator.generate(InvoiceType.GST_TAX_INVOICE, 4301)));

    DocumentId id = ingest.ingest(List.of(pdf)).getFirst().documentId();
    pipeline.runNow(id);

    BufferedImage stored = decode(redactedPages.image(id, 1).orElseThrow());
    assertThat(codePixel(stored)).as("the review UI's page keeps it").isEqualTo(Color.BLACK);
    BufferedImage sent = decode(sentImage());
    assertThat(sent.getWidth()).isEqualTo(stored.getWidth());
    assertThat(codePixel(sent)).as("the model's page doesn't").isEqualTo(Color.WHITE);
    assertThat(darkPixels(sent)).as("words are still there").isGreaterThan(1000);
  }

  private static byte[] sentImage() {
    var request = WIREMOCK.findAll(postRequestedFor(urlEqualTo("/api/chat"))).getFirst();
    for (JsonNode message : JSON.readTree(request.getBodyAsString()).get("messages")) {
      JsonNode images = message.get("images");
      if (images != null && !images.isEmpty()) {
        return Base64.getDecoder().decode(images.get(0).asString());
      }
    }
    throw new AssertionError("no image was sent");
  }

  private static byte[] withCode(byte[] pdf) throws IOException {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      try (var page =
          new PDPageContentStream(
              document, document.getPage(0), PDPageContentStream.AppendMode.APPEND, true, true)) {
        page.setNonStrokingColor(Color.BLACK);
        page.addRect(CODE_X, CODE_Y, CODE_SIZE, CODE_SIZE);
        page.fill();
      }
      var out = new ByteArrayOutputStream();
      document.save(out);
      return out.toByteArray();
    }
  }

  /** The middle of the code; pages are rendered at 300 DPI. */
  private static Color codePixel(BufferedImage image) {
    double scale = 300 / 72.0;
    int x = (int) ((CODE_X + CODE_SIZE / 2.0) * scale);
    int y = image.getHeight() - (int) ((CODE_Y + CODE_SIZE / 2.0) * scale);
    return new Color(image.getRGB(x, y));
  }

  private static long darkPixels(BufferedImage image) {
    long dark = 0;
    for (int y = 0; y < image.getHeight(); y++) {
      for (int x = 0; x < image.getWidth(); x++) {
        if ((image.getRGB(x, y) & 0xFF) < 100) {
          dark++;
        }
      }
    }
    return dark;
  }

  private static BufferedImage decode(byte[] png) throws IOException {
    return ImageIO.read(new ByteArrayInputStream(png));
  }
}
