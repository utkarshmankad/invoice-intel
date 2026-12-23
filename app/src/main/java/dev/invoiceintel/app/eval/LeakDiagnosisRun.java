package dev.invoiceintel.app.eval;

import dev.invoiceintel.pii.LeakFinding;
import dev.invoiceintel.pipeline.leak.LeakDiagnosis.DocumentFindings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reports why documents failed the leak check (PII-6, architecture.md §6.9, ADR-35): writes the
 * findings per document to {@value #FILE} and logs them grouped. Types, detector names, places and
 * counts only, never values (PII-8). It calls no model and changes nothing in the database.
 */
public final class LeakDiagnosisRun {

  /** The findings file in the output folder; never a {@code <sha256>.json} name. */
  public static final String FILE = "leak-diagnosis.json";

  private static final Logger log = LoggerFactory.getLogger(LeakDiagnosisRun.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Supplier<List<DocumentFindings>> diagnosis;

  public LeakDiagnosisRun(Supplier<List<DocumentFindings>> diagnosis) {
    this.diagnosis = Objects.requireNonNull(diagnosis, "diagnosis");
  }

  /**
   * @param checked documents checked
   * @param failed of these, how many failed with {@code PII_LEAK}
   * @param unexplained failed documents without any finding: the model wrote a value that its input
   *     didn't show, so the discarded answer would be needed to say more
   */
  public record Summary(int checked, int failed, int unexplained) {}

  private record Group(boolean failed, String type, String detectors, String shape, String places)
      implements Comparable<Group> {

    static Group of(boolean failed, LeakFinding f) {
      return new Group(
          failed, f.type().name(), f.detectors(), f.shape().name(), String.join("+", placesOf(f)));
    }

    @Override
    public int compareTo(Group o) {
      int byFailed = Boolean.compare(o.failed, failed);
      return byFailed != 0 ? byFailed : key().compareTo(o.key());
    }

    private String key() {
      return String.join("|", places, type, detectors, shape);
    }
  }

  /** Checks every document in the database and writes {@value #FILE} into {@code output}. */
  public Summary run(Path output) {
    List<DocumentFindings> documents = diagnosis.get();
    write(output, documents);

    // Per group: values found, and the documents they are in.
    Map<Group, int[]> groups = new TreeMap<>();
    int failed = 0;
    int unexplained = 0;
    for (DocumentFindings document : documents) {
      if (document.failedLeakCheck()) {
        failed++;
        if (document.findings().isEmpty()) {
          unexplained++;
        }
      }
      var inDocument = new HashSet<Group>();
      for (LeakFinding finding : document.findings()) {
        Group group = Group.of(document.failedLeakCheck(), finding);
        int[] counts = groups.computeIfAbsent(group, _ -> new int[2]);
        counts[0]++;
        if (inDocument.add(group)) {
          counts[1]++;
        }
      }
    }
    groups.forEach(
        (group, counts) ->
            log.atInfo()
                .addKeyValue("failedLeakCheck", group.failed())
                .addKeyValue("places", group.places())
                .addKeyValue("piiType", group.type())
                .addKeyValue("detectors", group.detectors())
                .addKeyValue("shape", group.shape())
                .addKeyValue("values", counts[0])
                .addKeyValue("documents", counts[1])
                .log("hidden value still readable"));
    log.info(
        "leak diagnosis written: {} documents checked, {} failed the leak check, {} unexplained",
        documents.size(),
        failed,
        unexplained);
    return new Summary(documents.size(), failed, unexplained);
  }

  private static List<String> placesOf(LeakFinding finding) {
    var places = new ArrayList<String>();
    if (finding.elsewhere() > 0) {
      places.add("ELSEWHERE");
    }
    if (finding.inSellerData() > 0) {
      places.add("SELLER_DATA");
    }
    if (finding.joinedOnly()) {
      places.add("JOINED_TEXT");
    }
    if (finding.answerFormat()) {
      places.add("ANSWER_FORMAT");
    }
    return places;
  }

  private static void write(Path output, List<DocumentFindings> documents) {
    var entries = new ArrayList<Map<String, Object>>();
    for (DocumentFindings document : documents) {
      var findings = new ArrayList<Map<String, Object>>();
      for (LeakFinding f : document.findings()) {
        Map<String, Object> finding = new LinkedHashMap<>();
        finding.put("type", f.type().name());
        finding.put("detectors", f.detectors());
        finding.put("shape", f.shape().name());
        finding.put("places", placesOf(f));
        finding.put("inSellerData", f.inSellerData());
        finding.put("elsewhere", f.elsewhere());
        findings.add(finding);
      }
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("sha256", document.sha256());
      entry.put("failedLeakCheck", document.failedLeakCheck());
      entry.put("findings", findings);
      entries.add(entry);
    }
    try {
      Files.createDirectories(output);
      Files.writeString(
          output.resolve(FILE),
          JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("documents", entries)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
