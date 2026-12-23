package dev.invoiceintel.app.eval;

import dev.invoiceintel.pipeline.piiscore.LabelSpan;
import dev.invoiceintel.pipeline.piiscore.PiiCounts;
import dev.invoiceintel.pipeline.piiscore.PiiMiss;
import dev.invoiceintel.pipeline.piiscore.PiiScore;
import dev.invoiceintel.pipeline.piiscore.PiiScorer;
import dev.invoiceintel.pipeline.piiscore.PiiSpanType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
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
 * <p>It also explains the misses: {@value #MISSES_FILE} and one log line per group say how many
 * occurrences were missed, of which type and why (ADR-37).
 *
 * <p>The raw text stays in the app. The files, the logs and every exception message hold SHA-256
 * names, types and counts only (PII-8). Pseudonymized labels have no spans (ADR-31) and are left
 * out: they would turn every detected span into a false positive.
 */
public final class PiiScoreRun {

  /** The counts file in the results folder; never a {@code <sha256>.json} name. */
  public static final String FILE = "pii-score.json";

  /** Why PII was missed, per document (ADR-37); for the owner, {@code eval} doesn't read it. */
  public static final String MISSES_FILE = "pii-misses.json";

  private static final Logger log = LoggerFactory.getLogger(PiiScoreRun.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final PiiScorer scorer;

  public PiiScoreRun(PiiScorer scorer) {
    this.scorer = Objects.requireNonNull(scorer, "scorer");
  }

  /** Labelled documents scored, and those without a succeeded PII run in the database. */
  public record Summary(int scored, int unscored) {}

  /** Misses are grouped by equality; groups are listed by type, then reason. */
  private static final Comparator<PiiMiss> MISS_ORDER =
      Comparator.comparing(PiiMiss::type)
          .thenComparing(PiiMiss::reason)
          .thenComparing(PiiMiss::severalWords);

  /**
   * Scores every {@code *.json} label in {@code labels} and writes {@value #FILE} and {@value
   * #MISSES_FILE} into {@code output}.
   *
   * @throws IllegalArgumentException if there is no label to score or a label file is malformed;
   *     the message names the file, never its content
   */
  public Summary run(Path labels, Path output) {
    List<Map<String, Object>> documents = new ArrayList<>();
    List<String> unscored = new ArrayList<>();
    List<Map<String, Object>> missed = new ArrayList<>();
    // Per group: missed occurrences, and the documents they are in.
    Map<PiiMiss, int[]> totals = new TreeMap<>(MISS_ORDER);
    for (Path file : labelFiles(labels)) {
      Label label = read(file);
      if (label.pseudonymized()) {
        continue;
      }
      Optional<PiiScorer.Result> score = scorer.score(label.sha256(), label.spans());
      if (score.isEmpty()) {
        unscored.add(label.sha256());
      } else {
        documents.add(document(label.sha256(), score.get().score()));
        Map<PiiMiss, Integer> groups = groups(score.get().misses());
        if (!groups.isEmpty()) {
          missed.add(misses(label.sha256(), groups));
        }
        groups.forEach(
            (group, count) -> {
              int[] total = totals.computeIfAbsent(group, _ -> new int[2]);
              total[0] += count;
              total[1]++;
            });
      }
    }
    if (documents.isEmpty() && unscored.isEmpty()) {
      throw new IllegalArgumentException("no hand labels to score in the labels folder");
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("documents", documents);
    result.put("unscored", unscored);
    write(output, FILE, result);
    write(output, MISSES_FILE, Map.of("documents", missed));
    totals.forEach(
        (group, total) ->
            log.atInfo()
                .addKeyValue("piiType", group.type())
                .addKeyValue("reason", group.reason())
                .addKeyValue("severalWords", group.severalWords())
                .addKeyValue("missed", total[0])
                .addKeyValue("documents", total[1])
                .log("PII missed"));
    log.info(
        "PII score written: {} scored, {} without a PII run", documents.size(), unscored.size());
    return new Summary(documents.size(), unscored.size());
  }

  private static Map<PiiMiss, Integer> groups(List<PiiMiss> misses) {
    Map<PiiMiss, Integer> groups = new TreeMap<>(MISS_ORDER);
    misses.forEach(miss -> groups.merge(miss, 1, Integer::sum));
    return groups;
  }

  private static Map<String, Object> misses(String sha256, Map<PiiMiss, Integer> groups) {
    List<Map<String, Object>> entries = new ArrayList<>();
    groups.forEach(
        (group, count) -> {
          Map<String, Object> entry = new LinkedHashMap<>();
          entry.put("type", group.type().name());
          entry.put("reason", group.reason().name());
          entry.put("severalWords", group.severalWords());
          entry.put("count", count);
          entries.add(entry);
        });
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("sha256", sha256);
    document.put("misses", entries);
    return document;
  }

  private static void write(Path output, String file, Map<String, Object> content) {
    try {
      Files.createDirectories(output);
      Files.writeString(
          output.resolve(file), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(content));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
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
