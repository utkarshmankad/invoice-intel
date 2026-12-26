package dev.invoiceintel.app.sample;

import dev.invoiceintel.pipeline.DocumentNumberTokens;
import dev.invoiceintel.pipeline.SampleExporter;
import dev.invoiceintel.pipeline.piiscore.LabelSpan;
import dev.invoiceintel.pipeline.piiscore.PiiSpanType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes a redacted PDF and its expected JSON for every labelled document (UC6, architecture.md
 * §6.10, ADR-42) into a folder the owner reviews; nothing is published from here. The expected JSON
 * is the label with the invoice and order numbers as PII-stage tokens, without PII spans and notes,
 * and with the SHA-256 of the redacted PDF instead of the original's.
 *
 * <p>{@value #REPORT} says which original each sample came from and why documents were refused. It
 * is for the owner and isn't published. Files, logs and exception messages never hold a hidden
 * value (PII-8).
 */
public final class SampleExportRun {

  /** For the owner only; the name doesn't match the {@code sample-*} files that are published. */
  public static final String REPORT = "REPORT.txt";

  /** Written into every sample. */
  static final String NOTES =
      "Irreversibly redacted from a real invoice; invoiceNumber, orderNumber and"
          + " originalInvoiceRef are tokens and are blacked out in the PDF. [REDACTED] in a"
          + " description or a seller's tax ID stands for words blacked out there.";

  private static final Logger log = LoggerFactory.getLogger(SampleExportRun.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** {@link SampleExporter#export}. */
  @FunctionalInterface
  interface Exporter {
    SampleExporter.Result export(String sha256, List<LabelSpan> labels, Map<String, String> fields);
  }

  /** Samples written, and labelled documents that got none. */
  public record Summary(int written, int refused) {}

  private final Exporter exporter;
  private final DocumentNumberTokens tokens;

  SampleExportRun(Exporter exporter, DocumentNumberTokens tokens) {
    this.exporter = Objects.requireNonNull(exporter, "exporter");
    this.tokens = Objects.requireNonNull(tokens, "tokens");
  }

  /**
   * Exports a sample per {@code *.json} label.
   *
   * @param output a new or empty folder, so samples of an earlier run can't be mistaken for new
   *     ones
   * @throws IllegalArgumentException if there are no labels, a label is malformed (the message
   *     names the file only) or {@code output} isn't empty
   */
  public Summary run(Path labels, Path output) {
    List<Path> files =
        files(labels, "sample export labels").stream()
            .filter(file -> file.toString().endsWith(".json"))
            .toList();
    if (files.isEmpty()) {
      throw new IllegalArgumentException("no labels to export in the labels folder");
    }
    if (Files.exists(output) && !files(output, "sample export output").isEmpty()) {
      throw new IllegalArgumentException("the sample export output folder must be empty");
    }
    // Every label is read before anything is written, so a malformed one leaves no partial set.
    List<Label> read = files.stream().map(this::read).toList();
    try {
      Files.createDirectories(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var report = new StringBuilder("sample\toriginal SHA-256\tresult\n");
    int written = 0;
    int refused = 0;
    for (Label label : read) {
      SampleExporter.Result result =
          exporter.export(label.sha256(), label.spans(), texts(label.fields()));
      if (result.refusal() == null) {
        written++;
        String name = "sample-%02d".formatted(written);
        write(output.resolve(name + ".pdf"), result.pdf());
        write(output.resolve(name + ".json"), expected(label, result));
        report
            .append(name)
            .append('\t')
            .append(label.sha256())
            .append("\twritten")
            .append(result.masked().isEmpty() ? "" : ", masked " + result.detail())
            .append('\n');
      } else {
        refused++;
        report
            .append("-\t")
            .append(label.sha256())
            .append("\trefused: ")
            .append(result.refusal())
            .append(result.detail().isEmpty() ? "" : " " + result.detail())
            .append('\n');
      }
    }
    write(output.resolve(REPORT), report.toString().getBytes(StandardCharsets.UTF_8));
    log.info("sample export: {} written, {} refused", written, refused);
    return new Summary(written, refused);
  }

  private static byte[] expected(Label label, SampleExporter.Result result) {
    ObjectNode json = JSON.createObjectNode();
    json.put("version", 1);
    json.put("sha256", sha256(result.pdf()));
    json.put("synthetic", label.synthetic());
    json.put("pseudonymized", true);
    json.put("notes", NOTES);
    JsonNode items = label.fields().path("lineItems");
    for (int i = 0; i < items.size(); i++) {
      String text = result.masked().get("lineItems[" + i + "].description");
      if (text != null && items.get(i) instanceof ObjectNode item) {
        item.put("description", text);
      }
    }
    for (String name : List.of("sellerPan", "sellerGstin")) {
      String text = result.masked().get(name);
      if (text != null) {
        label.fields().put(name, text);
      }
    }
    json.set("fields", label.fields());
    json.putArray("piiSpans");
    return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(json);
  }

  private record Label(
      String sha256, boolean synthetic, ObjectNode fields, List<LabelSpan> spans) {}

  /** The label with its document numbers as tokens. */
  private Label read(Path file) {
    try {
      JsonNode json = JSON.readTree(Files.readAllBytes(file));
      if (json.path("version").asInt(0) != 1
          || !(json.get("fields") instanceof ObjectNode fields)) {
        throw new IllegalArgumentException("not a version 1 label");
      }
      boolean pseudonymized = json.path("pseudonymized").asBoolean(false);
      if (!pseudonymized) {
        tokenize(fields, "invoiceNumber", tokens::invoiceNumber);
        tokenize(fields, "originalInvoiceRef", tokens::invoiceNumber);
        tokenize(fields, "orderNumber", tokens::orderNumber);
      }
      var spans = new ArrayList<LabelSpan>();
      for (JsonNode span : json.path("piiSpans")) {
        spans.add(
            new LabelSpan(
                PiiSpanType.valueOf(span.path("type").asString()),
                span.path("page").asInt(),
                span.path("text").asString()));
      }
      if (!pseudonymized && spans.isEmpty()) {
        throw new IllegalArgumentException("no piiSpans");
      }
      String sha256 = json.path("sha256").asString();
      if (!sha256.matches("[0-9a-f]{64}")) {
        throw new IllegalArgumentException("no sha256");
      }
      return new Label(sha256, json.path("synthetic").asBoolean(false), fields, spans);
    } catch (JacksonException | IllegalArgumentException e) {
      // The cause may quote the label's content, so it isn't chained (PII-8).
      throw new IllegalArgumentException("malformed label " + file.getFileName());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void tokenize(ObjectNode fields, String name, UnaryOperator<String> token) {
    JsonNode value = fields.get(name);
    if (value != null && !value.isNull()) {
      fields.put(name, token.apply(value.asString()));
    }
  }

  /** Every text value by its path. */
  private static Map<String, String> texts(JsonNode fields) {
    var texts = new LinkedHashMap<String, String>();
    collect("", fields, texts);
    return texts;
  }

  private static void collect(String path, JsonNode node, Map<String, String> texts) {
    if (node.isObject()) {
      node.properties()
          .forEach(
              e ->
                  collect(
                      path.isEmpty() ? e.getKey() : path + "." + e.getKey(), e.getValue(), texts));
    } else if (node.isArray()) {
      for (int i = 0; i < node.size(); i++) {
        collect(path + "[" + i + "]", node.get(i), texts);
      }
    } else if (node.isString()) {
      texts.put(path, node.asString());
    }
  }

  private static List<Path> files(Path folder, String what) {
    if (!Files.isDirectory(folder)) {
      throw new IllegalArgumentException(what + " is not a folder");
    }
    try (Stream<Path> listing = Files.list(folder)) {
      // Finder's folder settings file doesn't count.
      return listing.filter(file -> !file.endsWith(".DS_Store")).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void write(Path file, byte[] content) {
    try {
      Files.write(file, content);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
