package dev.invoiceintel.pipeline.piiscore;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.DocumentContext;
import dev.invoiceintel.pii.PageText;
import dev.invoiceintel.pii.PiiSpanReader;
import dev.invoiceintel.pii.TextRange;
import dev.invoiceintel.pipeline.Stage;
import dev.invoiceintel.pipeline.internal.StageRunRepository;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextLayerStore;
import dev.invoiceintel.text.TextPage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Scores the PII stage's stored spans of a document against its label spans (EVAL-2,
 * architecture.md §6.9, ADR-34). It reads the raw text layer and {@code pii_span}, never the vault,
 * and hands out counts only (PII-8). Reads only: no stage runs and no model is called.
 */
public final class PiiScorer {

  /**
   * A document's counts and why each missed occurrence was missed ({@code expected - found}
   * entries, ADR-37).
   */
  public record Result(PiiScore score, List<PiiMiss> misses) {

    public Result {
      Objects.requireNonNull(score, "score");
      misses = List.copyOf(misses);
    }
  }

  private final JdbcClient jdbc;
  private final StageRunRepository runs;
  private final TextLayerStore layers;
  private final PiiSpanReader spans;

  public PiiScorer(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.runs = new StageRunRepository(jdbc);
    this.layers = new TextLayerStore(jdbc);
    this.spans = new PiiSpanReader(jdbc);
  }

  /**
   * The score of the document whose original has this SHA-256, from its latest succeeded PII run.
   * Empty when the document isn't in the database or its PII stage never succeeded, so there are no
   * spans to judge (such a document never reached a model either, §6.4).
   */
  public Optional<Result> score(String sha256, List<LabelSpan> labels) {
    Optional<DocumentId> document =
        jdbc.sql("SELECT id FROM document WHERE sha256 = ?")
            .param(sha256)
            .query((rs, row) -> new DocumentId(rs.getObject("id", UUID.class)))
            .optional();
    if (document.isEmpty()) {
      return Optional.empty();
    }
    OptionalInt run = runs.latestSucceededRun(document.get(), Stage.PII);
    Optional<TextLayer> layer = layers.latest(document.get());
    if (run.isEmpty() || layer.isEmpty()) {
      return Optional.empty();
    }
    Map<Integer, String> pageTexts = new HashMap<>();
    for (TextPage page : layer.get().pages()) {
      pageTexts.put(page.pageNo(), PageText.of(page).text());
    }
    List<PageSpan> detected =
        spans.spans(document.get(), run.getAsInt()).stream()
            .map(
                s ->
                    new PageSpan(
                        PiiSpanType.valueOf(s.type().name()), s.pageNo(), s.start(), s.end()))
            .toList();
    // The stage tagged the same stored layer, so these are the ranges it left readable.
    List<TextRange> sellerRanges = DocumentContext.of(document.get(), layer.get()).sellerRanges();
    return Optional.of(
        new Result(
            PiiSpanMetric.score(pageTexts, labels, detected),
            MissClassifier.classify(pageTexts, labels, detected, sellerRanges)));
  }
}
