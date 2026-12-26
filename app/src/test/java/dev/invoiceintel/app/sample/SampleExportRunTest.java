package dev.invoiceintel.app.sample;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.crypto.tink.InsecureSecretKeyAccess;
import com.google.crypto.tink.KeysetHandle;
import com.google.crypto.tink.RegistryConfiguration;
import com.google.crypto.tink.TinkJsonProtoKeysetFormat;
import com.google.crypto.tink.mac.HmacParameters;
import com.google.crypto.tink.mac.MacConfig;
import dev.invoiceintel.app.eval.EvalBatchProperties;
import dev.invoiceintel.app.eval.LeakDiagnosisProperties;
import dev.invoiceintel.app.eval.PiiScoreProperties;
import dev.invoiceintel.pipeline.DocumentNumberTokens;
import dev.invoiceintel.pipeline.SampleExporter;
import dev.invoiceintel.pipeline.piiscore.LabelSpan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SampleExportRunTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String FIRST = "a".repeat(64);
  private static final String SECOND = "b".repeat(64);
  private static final byte[] PDF = "%PDF-synthetic".getBytes(StandardCharsets.US_ASCII);

  private static DocumentNumberTokens tokens;

  @TempDir Path labels;
  @TempDir Path parent;
  private Path output;

  private final List<Map<String, String>> published = new ArrayList<>();
  private final List<List<LabelSpan>> labelled = new ArrayList<>();

  @BeforeAll
  static void keys() throws GeneralSecurityException {
    MacConfig.register();
    var parameters =
        HmacParameters.builder()
            .setKeySizeBytes(32)
            .setTagSizeBytes(32)
            .setHashType(HmacParameters.HashType.SHA256)
            .setVariant(HmacParameters.Variant.NO_PREFIX)
            .build();
    var keyset =
        KeysetHandle.newBuilder()
            .addEntry(
                KeysetHandle.generateEntryFromParameters(parameters).withRandomId().makePrimary())
            .build();
    tokens =
        DocumentNumberTokens.fromEnvironment(
            Map.of(
                "TOKEN_KEYSET",
                TinkJsonProtoKeysetFormat.serializeKeyset(
                    keyset, RegistryConfiguration.get(), InsecureSecretKeyAccess.get())));
  }

  @BeforeEach
  void output() {
    output = parent.resolve("review");
  }

  @Test
  void run_label_writesPdfAndJsonWithTokensAndNoOriginalValues() throws IOException {
    label(FIRST, false, "\"notes\": \"private note\",");

    assertThat(run().run(labels, output)).isEqualTo(new SampleExportRun.Summary(1, 0));

    assertThat(output.resolve("sample-01.pdf")).hasBinaryContent(PDF);
    String written = Files.readString(output.resolve("sample-01.json"));
    assertThat(written).doesNotContain("SYN-INV-1", "SYN-ORD-1", "Meera", "private note", FIRST);
    JsonNode json = JSON.readTree(written);
    assertThat(json.path("pseudonymized").asBoolean()).isTrue();
    assertThat(json.path("piiSpans")).isEmpty();
    JsonNode fields = json.path("fields");
    assertThat(fields.path("invoiceNumber").asString())
        .isEqualTo(tokens.invoiceNumber("SYN-INV-1"));
    assertThat(fields.path("orderNumber").asString()).isEqualTo(tokens.orderNumber("SYN-ORD-1"));
    assertThat(fields.path("originalInvoiceRef").isNull()).isTrue();
    assertThat(fields.path("grandTotal").asString()).isEqualTo("118.00");
  }

  @Test
  void run_exporter_getsLabelSpansAndEveryPublishedText() throws IOException {
    label(FIRST, false, "");

    run().run(labels, output);

    assertThat(labelled.getFirst())
        .singleElement()
        .satisfies(s -> assertThat(s.page()).isEqualTo(1));
    assertThat(published.getFirst())
        .containsEntry("lineItems[0].description", "Synthetic Widget")
        .containsEntry("grandTotal", "118.00")
        .containsKey("invoiceNumber");
  }

  @Test
  void run_pseudonymizedLabel_keepsItsTokens() throws IOException {
    label(FIRST, true, "\"pseudonymized\": true,");

    run().run(labels, output);

    assertThat(
            JSON.readTree(output.resolve("sample-01.json")).at("/fields/invoiceNumber").asString())
        .isEqualTo("SYN-INV-1");
  }

  @Test
  void run_refusedDocument_isReportedAndGetsNoFiles() throws IOException {
    label(FIRST, false, "");
    label(SECOND, false, "");
    var refusing =
        new SampleExportRun(
            (sha256, spans, fields) ->
                sha256.equals(FIRST)
                    ? new SampleExporter.Result(
                        null,
                        SampleExporter.Refusal.PII_IN_FIELDS,
                        List.of("sellerName: PERSON"),
                        Map.of())
                    : new SampleExporter.Result(PDF, null, List.of(), Map.of()),
            tokens);

    assertThat(refusing.run(labels, output)).isEqualTo(new SampleExportRun.Summary(1, 1));

    assertThat(output)
        .isDirectoryContaining("glob:**/sample-01.pdf")
        .isDirectoryNotContaining("glob:**/sample-02.*");
    assertThat(Files.readString(output.resolve(SampleExportRun.REPORT)))
        .contains("-\t" + FIRST + "\trefused: PII_IN_FIELDS [sellerName: PERSON]")
        .contains("sample-01\t" + SECOND + "\twritten");
  }

  @Test
  void run_maskedDescription_replacesOnlyThatTextAndIsReported() throws IOException {
    label(FIRST, false, "");
    var masking =
        new SampleExportRun(
            (sha256, spans, fields) ->
                new SampleExporter.Result(
                    PDF,
                    null,
                    List.of("lineItems[0].description: PERSON"),
                    Map.of(
                        "lineItems[0].description",
                        "[REDACTED] Widget",
                        "sellerPan",
                        "[REDACTED]")),
            tokens);

    assertThat(masking.run(labels, output)).isEqualTo(new SampleExportRun.Summary(1, 0));

    JsonNode fields = JSON.readTree(output.resolve("sample-01.json")).path("fields");
    assertThat(fields.at("/lineItems/0/description").asString()).isEqualTo("[REDACTED] Widget");
    assertThat(fields.at("/lineItems/0/lineNo").asInt()).isEqualTo(1);
    assertThat(fields.path("sellerPan").asString()).isEqualTo("[REDACTED]");
    assertThat(fields.path("grandTotal").asString()).isEqualTo("118.00");
    assertThat(Files.readString(output.resolve(SampleExportRun.REPORT)))
        .contains("written, masked [lineItems[0].description: PERSON]");
  }

  @Test
  void run_outputNotEmpty_isRefused() throws IOException {
    label(FIRST, false, "");
    Files.createDirectories(output);
    Files.writeString(output.resolve("sample-01.json"), "old");
    SampleExportRun run = run();

    assertThatThrownBy(() -> run.run(labels, output))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be empty");
  }

  @Test
  void run_malformedLabel_namesTheFileOnlyAndWritesNothing() throws IOException {
    label(FIRST, false, "");
    Files.writeString(labels.resolve(SECOND + ".json"), "{\"version\": 1, \"secret value\"");
    SampleExportRun run = run();

    assertThatThrownBy(() -> run.run(labels, output))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("malformed label " + SECOND + ".json")
        .hasNoCause();
    assertThat(output).doesNotExist();
  }

  @Test
  void run_handLabelWithoutPiiSpans_isMalformed() throws IOException {
    label(FIRST, true, "");
    SampleExportRun run = run();

    assertThatThrownBy(() -> run.run(labels, output)).hasMessageContaining("malformed label");
  }

  @Test
  void run_noLabels_isRefused() {
    SampleExportRun run = run();

    assertThatThrownBy(() -> run.run(labels, output)).hasMessageContaining("no labels");
  }

  @Test
  void runner_labelsSet_exportsAndClosesTheApp() throws Exception {
    label(FIRST, false, "");
    try (var context = new GenericApplicationContext()) {
      context.refresh();

      new SampleExportConfiguration()
          .sampleExportRunner(
              run(),
              new SampleExportProperties(labels, output),
              new EvalBatchProperties(null, null),
              new PiiScoreProperties(null, null),
              new LeakDiagnosisProperties(null),
              context)
          .run(new DefaultApplicationArguments());

      assertThat(output.resolve("sample-01.pdf")).exists();
      assertThat(context.isActive()).isFalse();
    }
  }

  @Test
  void runner_withoutOutputOrWithAnEvalStep_isRefused() {
    try (var context = new GenericApplicationContext()) {
      var configuration = new SampleExportConfiguration();
      SampleExportRun run = run();
      var noBatch = new EvalBatchProperties(null, null);
      var noScore = new PiiScoreProperties(null, null);

      assertThatThrownBy(
              () ->
                  configuration.sampleExportRunner(
                      run,
                      new SampleExportProperties(labels, null),
                      noBatch,
                      noScore,
                      new LeakDiagnosisProperties(null),
                      context))
          .hasMessageContaining("sample-export.output");
      assertThatThrownBy(
              () ->
                  configuration.sampleExportRunner(
                      run,
                      new SampleExportProperties(labels, output),
                      noBatch,
                      noScore,
                      new LeakDiagnosisProperties(output),
                      context))
          .hasMessageContaining("on its own");
    }
  }

  private SampleExportRun run() {
    return new SampleExportRun(
        (sha256, spans, fields) -> {
          labelled.add(spans);
          published.add(fields);
          return new SampleExporter.Result(PDF, null, List.of(), Map.of());
        },
        tokens);
  }

  private void label(String sha256, boolean noSpans, String extra) throws IOException {
    String spans =
        noSpans ? "" : "{\"type\": \"PERSON\", \"page\": 1, \"text\": \"Meera Samplewala\"}";
    Files.writeString(
        labels.resolve(sha256 + ".json"),
        """
        {"version": 1, "sha256": "%s", "synthetic": true, %s
         "fields": {"invoiceNumber": "SYN-INV-1", "orderNumber": "SYN-ORD-1",
           "originalInvoiceRef": null, "grandTotal": "118.00",
           "lineItems": [{"lineNo": 1, "description": "Synthetic Widget"}]},
         "piiSpans": [%s]}
        """
            .formatted(sha256, extra, spans));
  }
}
