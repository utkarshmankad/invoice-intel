package dev.invoiceintel.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.invoiceintel.app.config.InvoiceIntelProperties;
import dev.invoiceintel.app.sample.SampleExportRun;
import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.common.fixtures.InvoiceType;
import dev.invoiceintel.common.fixtures.Seller;
import dev.invoiceintel.common.fixtures.SyntheticInvoice;
import dev.invoiceintel.common.fixtures.SyntheticInvoiceGenerator;
import dev.invoiceintel.ingest.IngestService;
import dev.invoiceintel.pipeline.PipelineService;
import dev.invoiceintel.text.PageRenderer;
import dev.invoiceintel.text.PdfTextExtractor;
import dev.invoiceintel.text.TesseractOcr;
import dev.invoiceintel.text.Word;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sample export on synthetic invoices that went through the real Text and PII stages (UC6,
 * architecture.md §6.10, ADR-42), with the job server off as in the owner's command.
 */
@SpringBootTest(properties = "jobrunr.background-job-server.enabled=false")
@ActiveProfiles("test")
@Import({
  TestcontainersConfiguration.class,
  TestAdminConfiguration.class,
  TestPiiKeysConfiguration.class
})
class SampleExportIT {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired SampleExportRun export;
  @Autowired IngestService ingest;
  @Autowired PipelineService pipeline;
  @Autowired InvoiceIntelProperties properties;
  @Autowired JdbcClient jdbc;
  @Autowired HikariDataSource connections;

  @TempDir Path labels;
  @TempDir Path parent;

  @Test
  void export_syntheticInvoices_writesSamplesWithoutPiiAndRefusesUnsafeOnes() throws IOException {
    SyntheticInvoice safe = SyntheticInvoiceGenerator.generate(InvoiceType.GST_TAX_INVOICE, 8101);
    SyntheticInvoice leaking = SyntheticInvoiceGenerator.generate(InvoiceType.CREDIT_NOTE, 8102);
    SyntheticInvoice typo = SyntheticInvoiceGenerator.generate(InvoiceType.PRE_GST_INVOICE, 8103);
    SyntheticInvoice unknown =
        SyntheticInvoiceGenerator.generate(InvoiceType.GST_TAX_INVOICE, 8104);
    String safeSha = process(safe);
    label(safeSha, safe, safe.lineItems().getFirst().description(), safe.buyer().name());
    String leakingSha = process(leaking);
    label(leakingSha, leaking, "Gift for " + leaking.buyer().name(), leaking.buyer().name());
    label(process(typo), typo, "Widget", "Not Printed Anywhere");
    label(sha256(SyntheticInvoiceGenerator.toPdf(unknown)), unknown, "Widget", "Nobody");
    int spans = spanCount();
    Path output = parent.resolve("review");

    SampleExportRun.Summary summary = export.run(labels, output);

    assertThat(summary).isEqualTo(new SampleExportRun.Summary(2, 2));
    String report = Files.readString(output.resolve(SampleExportRun.REPORT));
    assertThat(report)
        .contains(
            leakingSha + "\twritten, masked [lineItems[0].description: PERSON]",
            "refused: LABELLED_PII_NOT_FOUND [PERSON]",
            "refused: NOT_IN_DATABASE")
        .doesNotContain(leaking.piiValues());
    String masked = sampleOf(report, leakingSha);
    assertThat(Files.readString(output.resolve(masked + ".json")))
        .contains("Gift for [REDACTED]")
        .doesNotContain(leaking.piiValues());
    String name = sampleOf(report, safeSha);
    assertThat(Files.readString(output.resolve(name + ".json")))
        .doesNotContain(safe.piiValues())
        .doesNotContain(safeSha);

    byte[] pdf = Files.readAllBytes(output.resolve(name + ".pdf"));
    assertThat(new PdfTextExtractor().extract(pdf).pages())
        .allSatisfy(page -> assertThat(page.words()).isEmpty());
    String seen = ocr(pdf);
    // OCR still reads the kept words, so an empty page can't pass by accident.
    assertThat(seen).contains(safe.grandTotal().toPlainString(), safe.seller().name());
    assertThat(seen).doesNotContain(safe.piiValues());
    // The export stores nothing.
    assertThat(spanCount()).isEqualTo(spans);
    // A connection kept per document would use up the pool in a run of 20 documents.
    assertThat(connections.getHikariPoolMXBean().getActiveConnections()).isZero();
  }

  /** ADR-45: a company's tax IDs stay readable, a person's don't. */
  @Test
  void export_individualSeller_hidesTheTaxIdsInPdfAndJson() throws IOException {
    SyntheticInvoice company =
        SyntheticInvoiceGenerator.generate(InvoiceType.GST_TAX_INVOICE, 8105);
    SyntheticInvoice person =
        withSellerIds(
            SyntheticInvoiceGenerator.generate(InvoiceType.GST_TAX_INVOICE, 8106),
            "ABCPX" + "1234F",
            "27ABCPX1234F1Z5");
    for (SyntheticInvoice invoice : List.of(company, person)) {
      label(process(invoice), invoice, "Widget", invoice.buyer().name());
    }
    Path output = parent.resolve("review");

    assertThat(export.run(labels, output)).isEqualTo(new SampleExportRun.Summary(2, 0));

    String report = Files.readString(output.resolve(SampleExportRun.REPORT));
    String hidden = sampleOf(report, sha256(SyntheticInvoiceGenerator.toPdf(person)));
    assertThat(JSON.readTree(output.resolve(hidden + ".json")).at("/fields/sellerPan").asString())
        .isEqualTo("[REDACTED]");
    assertThat(Files.readString(output.resolve(hidden + ".json")))
        .doesNotContain("ABCPX" + "1234F");
    assertThat(ocr(Files.readAllBytes(output.resolve(hidden + ".pdf"))))
        .contains(person.seller().name())
        .doesNotContain("ABCPX", "1234F");
    String shown = sampleOf(report, sha256(SyntheticInvoiceGenerator.toPdf(company)));
    assertThat(Files.readString(output.resolve(shown + ".json")))
        .contains(company.seller().pan(), company.seller().taxId());
  }

  private static SyntheticInvoice withSellerIds(SyntheticInvoice i, String pan, String gstin) {
    var s = i.seller();
    return new SyntheticInvoice(
        i.type(),
        i.invoiceNumber(),
        i.invoiceDate(),
        i.orderNumber(),
        i.orderDate(),
        i.originalInvoiceNumber(),
        new Seller(s.name(), s.street(), s.pinCode(), s.state(), pan, gstin),
        i.buyer(),
        i.taxType(),
        i.lineItems(),
        i.netTotal(),
        i.taxTotal(),
        i.grandTotal(),
        i.amountInWords());
  }

  private String process(SyntheticInvoice invoice) {
    byte[] pdf = SyntheticInvoiceGenerator.toPdf(invoice);
    DocumentId id = ingest.ingest(List.of(pdf)).getFirst().documentId();
    pipeline.runNow(id);
    return sha256(pdf);
  }

  private static String sampleOf(String report, String sha256) {
    return report
        .lines()
        .filter(line -> line.contains(sha256))
        .map(line -> line.split("\t")[0])
        .findFirst()
        .orElseThrow();
  }

  private int spanCount() {
    return jdbc.sql("SELECT count(*) FROM pii_span").query(Integer.class).single();
  }

  private String ocr(byte[] pdf) {
    var ocr = new TesseractOcr(properties.text().tessdataPath(), List.of("eng"));
    var words = new ArrayList<Word>();
    new PageRenderer(properties.text().dpi())
        .render(pdf, (png, pageNo) -> words.addAll(ocr.ocr(pageNo, png).words()));
    return words.stream().map(Word::text).collect(Collectors.joining(" "));
  }

  private void label(String sha256, SyntheticInvoice invoice, String description, String person)
      throws IOException {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("invoiceNumber", invoice.invoiceNumber());
    fields.put("orderNumber", invoice.orderNumber());
    fields.put("originalInvoiceRef", invoice.creditedInvoiceNumber().orElse(null));
    fields.put("sellerName", invoice.seller().name());
    fields.put("sellerPan", invoice.seller().pan());
    fields.put("sellerGstin", invoice.seller().taxId());
    fields.put("lineItems", List.of(Map.of("lineNo", 1, "description", description)));
    Files.writeString(
        labels.resolve(sha256 + ".json"),
        JSON.writeValueAsString(
            Map.of(
                "version",
                1,
                "sha256",
                sha256,
                "synthetic",
                true,
                "fields",
                fields,
                "piiSpans",
                List.of(
                    Map.of("type", "INVOICE_NUMBER", "page", 1, "text", invoice.invoiceNumber()),
                    Map.of("type", "PERSON", "page", 1, "text", person)))));
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
