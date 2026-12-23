package dev.invoiceintel.app.eval;

import dev.invoiceintel.pipeline.piiscore.LabelSpan;
import dev.invoiceintel.pipeline.piiscore.PiiCounts;
import dev.invoiceintel.pipeline.piiscore.PiiScore;
import dev.invoiceintel.pipeline.piiscore.PiiScorer;
import dev.invoiceintel.pipeline.piiscore.PiiSpanType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Scores the PII stage against the hand labels (EVAL-2, architecture.md §6.9, ADR-34). Run it after
 * the eval batch, on the same database: it compares each label's {@code piiSpans} with the stored
 * spans and writes counts to {@value #FILE} in the results folder for {@code eval run --results}.
 * It calls no model and changes nothing in the database, so a corrected label can be scored again
 * for free.
 *
 * <p>The raw text stays in the app. The file, the logs and every exception message hold SHA-256
 * names, types and counts only (PII-8). Pseudonymized labels have no spans (ADR-31) and are left
 * out: they would turn every detected span into a false positive.
 */
public final class PiiScoreRun {

  /** The counts file in the results folder; never a {@code <sha256>.json} name. */
  public static final String FILE = "pii-score.json";

  private static final Logger log = LoggerFactory.getLogger(PiiScoreRun.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final PiiScorer scorer;

  public PiiScoreRun(PiiScorer scorer) {
    this.scorer = Objects.requireNonNull(scorer, "scorer");
  }

  /** Labelled documents scored, and those without a succeeded PII run in the database. */
  public record Summary(int scored, int unscored) {}

  /**
   * Scores every {@code *.json} label in {@code labels} and writes {@value #FILE} into {@code
   * output}.
   *
   * @throws IllegalArgumentException if there is no label to score or a label file is malformed;
   *     the message names the file, never its content
   */
  public Summary run(Path labels, Path output) {
    List<Map<String, Object>> documents = new ArrayList<>();
    List<String> unscored = new ArrayList<>();
    for (Path file : labelFiles(labels)) {
      Label label = read(file);
      if (label.pseudonymized()) {
        continue;
      }
      Optional<PiiScore> score = scorer.score(label.sha256(), label.spans());
      if (score.isEmpty()) {
        unscored.add(label.sha256());
      } else {
        documents.add(document(label.sha256(), score.get()));
      }
    }
    if (documents.isEmpty() && unscored.isEmpty()) {
      throw new IllegalArgumentException("no hand labels to score in the labels folder");
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("documents", documents);
    result.put("unscored", unscored);
    try {
      Files.createDirectories(output);
      Files.writeString(
          output.resolve(FILE), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    log.info(
        "PII score written: {} scored, {} without a PII run", documents.size(), unscored.size());
    return new Summary(documents.size(), unscored.size());
  }

  private static List<Path> labelFiles(Path labels) {
    if (!Files.isDirectory(labels)) {
      throw new IllegalArgumentException("PII score labels is not a folder");
    }
    try (Stream<Path> listing = Files.list(labels)) {
      return listing
          .filter(p -> String.valueOf(p.getFileName()).endsWith(".json"))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private record Label(String sha256, boolean pseudonymized, List<LabelSpan> spans) {}

  /** Reads what scoring needs; {@code :eval:checkLabels} checks the whole label format. */
  private static Label read(Path file) {
    String name = String.valueOf(file.getFileName());
    try {
      JsonNode json = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
      String sha256 = json.path("sha256").stringValue("");
      JsonNode spans = json.path("piiSpans");
      if (!name.equals(sha256 + ".json") || !spans.isArray()) {
        throw malformed(name);
      }
      List<LabelSpan> labelSpans = new ArrayList<>();
      for (JsonNode span : spans) {
        labelSpans.add(
            new LabelSpan(
                PiiSpanType.valueOf(span.path("type").stringValue("")),
                span.path("page").intValue(0),
                span.required("text").stringValue()));
      }
      return new Label(sha256, json.path("pseudonymized").booleanValue(false), labelSpans);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (JacksonException | IllegalArgumentException e) {
      // No cause: parser and enum messages can quote the label (PII-8).
      throw malformed(name);
    }
  }

  private static IllegalArgumentException malformed(String name) {
    return new IllegalArgumentException(
        "label file " + name + " is malformed; run :eval:checkLabels for the details");
  }

  private static Map<String, Object> document(String sha256, PiiScore score) {
    Map<String, Object> byType = new LinkedHashMap<>();
    score
        .byType()
        .forEach(
            (type, counts) -> {
              if (!counts.equals(PiiCounts.ZERO)) {
                byType.put(type.name(), counts(counts));
              }
            });
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("sha256", sha256);
    document.put("byType", byType);
    return document;
  }

  private static Map<String, Object> counts(PiiCounts c) {
    Map<String, Object> counts = new LinkedHashMap<>();
    counts.put("expected", c.expected());
    counts.put("found", c.found());
    counts.put("foundSameType", c.foundSameType());
    counts.put("unlocated", c.unlocated());
    counts.put("detected", c.detected());
    counts.put("correct", c.correct());
    return counts;
  }
}
