package dev.invoiceintel.eval.run;

import dev.invoiceintel.pipeline.piiscore.PiiCounts;
import dev.invoiceintel.pipeline.piiscore.PiiScore;
import dev.invoiceintel.pipeline.piiscore.PiiSpanType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The PII counts the app's scoring step writes next to the eval batch's results ({@value #FILE},
 * architecture.md §6.9, ADR-34). The eval copies them into the run folder and reports PII recall
 * and precision beside the spec §9 targets. SHA-256 names, types and counts only.
 *
 * @param documents the score of each labelled document, by SHA-256, in the file's order
 * @param unscored labelled documents without a succeeded PII run in the app's database
 */
public record PiiResults(Map<String, PiiScore> documents, List<String> unscored) {

  /** The file name, in a results folder and in a run folder. */
  public static final String FILE = "pii-score.json";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  public PiiResults {
    documents = Collections.unmodifiableMap(new LinkedHashMap<>(documents));
    unscored = List.copyOf(unscored);
  }

  /** The counts summed over all scored documents. */
  public PiiScore total() {
    return documents.values().stream().reduce(PiiScore.EMPTY, PiiScore::plus);
  }

  /**
   * Reads {@value #FILE} in {@code folder}; empty when there is none.
   *
   * @throws IllegalArgumentException if the file has an unknown shape
   */
  public static Optional<PiiResults> read(Path folder) {
    Path file = folder.resolve(FILE);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      JsonNode json = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
      Map<String, PiiScore> documents = new LinkedHashMap<>();
      for (JsonNode document : json.required("documents")) {
        documents.put(document.required("sha256").stringValue(), score(document));
      }
      List<String> unscored = new ArrayList<>();
      json.required("unscored").forEach(sha256 -> unscored.add(sha256.stringValue()));
      return Optional.of(new PiiResults(documents, unscored));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (JacksonException | IllegalArgumentException e) {
      throw new IllegalArgumentException(FILE + " is malformed; run the app's PII score again", e);
    }
  }

  private static PiiScore score(JsonNode document) {
    Map<PiiSpanType, PiiCounts> byType = new EnumMap<>(PiiSpanType.class);
    PiiCounts total = PiiCounts.ZERO;
    for (var entry : document.required("byType").properties()) {
      JsonNode c = entry.getValue();
      PiiCounts counts =
          new PiiCounts(
              c.required("expected").longValue(),
              c.required("found").longValue(),
              c.required("foundSameType").longValue(),
              c.required("unlocated").longValue(),
              c.required("detected").longValue(),
              c.required("correct").longValue());
      byType.put(PiiSpanType.valueOf(entry.getKey()), counts);
      total = total.plus(counts);
    }
    return new PiiScore(total, byType);
  }

  /** Writes {@value #FILE} into {@code folder}. */
  public void write(Path folder) {
    ObjectNode json = JSON.createObjectNode();
    ArrayNode scored = json.putArray("documents");
    documents.forEach(
        (sha256, score) -> {
          ObjectNode document = scored.addObject();
          document.put("sha256", sha256);
          ObjectNode byType = document.putObject("byType");
          score
              .byType()
              .forEach(
                  (type, c) -> {
                    if (!c.equals(PiiCounts.ZERO)) {
                      ObjectNode counts = byType.putObject(type.name());
                      counts.put("expected", c.expected());
                      counts.put("found", c.found());
                      counts.put("foundSameType", c.foundSameType());
                      counts.put("unlocated", c.unlocated());
                      counts.put("detected", c.detected());
                      counts.put("correct", c.correct());
                    }
                  });
        });
    ArrayNode missing = json.putArray("unscored");
    unscored.forEach(missing::add);
    try {
      Files.writeString(
          folder.resolve(FILE),
          JSON.writerWithDefaultPrettyPrinter().writeValueAsString(json) + "\n",
          StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
