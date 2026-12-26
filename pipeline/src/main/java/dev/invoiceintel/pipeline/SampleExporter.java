package dev.invoiceintel.pipeline;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.PageText;
import dev.invoiceintel.pii.PiiDetectors;
import dev.invoiceintel.pii.PiiSpan;
import dev.invoiceintel.pii.PiiType;
import dev.invoiceintel.pii.SampleRedactor;
import dev.invoiceintel.pipeline.piiscore.LabelSpan;
import dev.invoiceintel.pipeline.piiscore.PageSpan;
import dev.invoiceintel.pipeline.piiscore.SpanLocator;
import dev.invoiceintel.storage.BlobStore;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextLayerStore;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Makes the public sample of a document in the database (UC6, architecture.md §6.10, ADR-42). It
 * redacts the stored text layer and page images again with the current rules, so it doesn't matter
 * which rules the document's last PII run used. It writes nothing to the database and calls no
 * model. A document whose sample can't be shown to be safe gets no PDF, only a {@link Refusal}.
 */
public final class SampleExporter {

  /** Why a document gets no sample. */
  public enum Refusal {
    /** No document with this SHA-256 has a text layer. */
    NOT_IN_DATABASE,
    /** Labelled PII isn't in the page text, so nothing shows that it is hidden. */
    LABELLED_PII_NOT_FOUND,
    /** A page image is missing or unreadable, or a span doesn't fit. */
    REDACTION_FAILED,
    /** A published field other than a description contains a value that is hidden in the PDF. */
    PII_IN_FIELDS
  }

  /**
   * @param pdf the redacted PDF; null when refused
   * @param refusal null when published
   * @param detail field paths and PII types of {@link Refusal#PII_IN_FIELDS}, or of the masked
   *     texts; never a value
   * @param masked the text to publish instead, by field path, where a line item's description held
   *     a hidden value or a seller's tax ID is a person's
   */
  public record Result(
      byte[] pdf, Refusal refusal, List<String> detail, Map<String, String> masked) {

    public Result {
      pdf = pdf == null ? null : pdf.clone();
      detail = List.copyOf(detail);
      masked = Map.copyOf(masked);
    }

    @Override
    public byte[] pdf() {
      return pdf == null ? null : pdf.clone();
    }

    static Result refused(Refusal refusal, List<String> detail) {
      return new Result(null, refusal, detail, Map.of());
    }
  }

  // The only free text. Except for a person's tax IDs, a hidden value in any other field means the
  // label or the redaction is wrong.
  private static final Pattern DESCRIPTION = Pattern.compile("lineItems\\[\\d+]\\.description");

  private static final Set<String> SELLER_TAX_IDS = Set.of("sellerPan", "sellerGstin");

  private final JdbcClient jdbc;
  private final TextLayerStore layers;
  private final MeasuredPageImages pageImages;
  private final SampleRedactor redactor;

  public SampleExporter(BlobStore blobStore, JdbcClient jdbc, PiiDetectors detectors, int dpi) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.layers = new TextLayerStore(jdbc);
    this.pageImages = new MeasuredPageImages(blobStore, jdbc);
    this.redactor = new SampleRedactor(detectors, dpi);
  }

  /**
   * The sample of the document whose original has this SHA-256.
   *
   * @param labels its hand-labelled PII, empty for a pseudonymized label
   * @param fields the text to be published beside the PDF, by field path
   */
  public Result export(String sha256, List<LabelSpan> labels, Map<String, String> fields) {
    Optional<DocumentId> document =
        jdbc.sql("SELECT id FROM document WHERE sha256 = ?")
            .param(sha256)
            .query((rs, row) -> new DocumentId(rs.getObject("id", UUID.class)))
            .optional();
    Optional<TextLayer> layer = document.flatMap(layers::latest);
    if (layer.isEmpty()) {
      return Result.refused(Refusal.NOT_IN_DATABASE, List.of());
    }
    Map<Integer, String> texts = new HashMap<>();
    for (TextPage page : layer.get().pages()) {
      texts.put(page.pageNo(), PageText.of(page).text());
    }
    var labelled = new ArrayList<PiiSpan>();
    for (LabelSpan label : labels) {
      List<PageSpan> found = SpanLocator.locate(label, texts.getOrDefault(label.page(), ""));
      if (found.isEmpty()) {
        return Result.refused(Refusal.LABELLED_PII_NOT_FOUND, List.of(label.type().name()));
      }
      for (PageSpan span : found) {
        labelled.add(
            new PiiSpan(
                span.page(),
                span.start(),
                span.end(),
                PiiType.valueOf(span.type().name()),
                "label"));
      }
    }
    SampleRedactor.Sample sample;
    try {
      DocumentId id = document.get();
      sample = redactor.redact(id, layer.get(), labelled, pageImages.of(id, layer.get()));
    } catch (IllegalArgumentException | StageFailedException e) {
      return Result.refused(Refusal.REDACTION_FAILED, List.of());
    }
    var leaks = new ArrayList<String>();
    var maskedDetail = new ArrayList<String>();
    var masked = new HashMap<String, String>();
    new TreeMap<>(fields)
        .forEach(
            (path, text) -> {
              Set<PiiType> types = sample.hiddenValuesIn(text);
              if (types.isEmpty()) {
                return;
              }
              boolean personalTaxId =
                  SELLER_TAX_IDS.contains(path)
                      && SampleRedactor.isPersonalTaxId(text)
                      && sample.hid(text);
              Optional<String> safe =
                  personalTaxId || DESCRIPTION.matcher(path).matches()
                      ? sample.masked(text)
                      : Optional.empty();
              safe.ifPresent(value -> masked.put(path, value));
              List<String> detail = safe.isPresent() ? maskedDetail : leaks;
              types.forEach(type -> detail.add(path + ": " + type));
            });
    return leaks.isEmpty()
        ? new Result(sample.pdf(), null, maskedDetail, masked)
        : Result.refused(Refusal.PII_IN_FIELDS, leaks);
  }
}
