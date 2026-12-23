package dev.invoiceintel.pipeline.leak;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.LeakChecker;
import dev.invoiceintel.pii.LeakDiagnoser;
import dev.invoiceintel.pii.LeakFinding;
import dev.invoiceintel.pipeline.Stage;
import dev.invoiceintel.pipeline.internal.StageRunRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Runs {@link LeakDiagnoser} over every document with a succeeded PII run (ADR-35): the failed ones
 * to explain them, the others because a value can be readable without the model repeating it. Reads
 * only: no stage runs and no model is called.
 */
public final class LeakDiagnosis {

  /**
   * @param sha256 SHA-256 of the original
   * @param failedLeakCheck whether the document failed with {@code PII_LEAK}
   * @param findings its hidden values that are still readable; empty if none
   */
  public record DocumentFindings(
      String sha256, boolean failedLeakCheck, List<LeakFinding> findings) {

    public DocumentFindings {
      Objects.requireNonNull(sha256, "sha256");
      findings = List.copyOf(findings);
    }
  }

  private record Row(DocumentId id, String sha256, String failureCode) {}

  private final JdbcClient jdbc;
  private final StageRunRepository runs;
  private final LeakDiagnoser diagnoser;

  public LeakDiagnosis(JdbcClient jdbc, LeakDiagnoser diagnoser) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.runs = new StageRunRepository(jdbc);
    this.diagnoser = Objects.requireNonNull(diagnoser, "diagnoser");
  }

  /** One entry per document whose PII stage succeeded, by SHA-256. */
  public List<DocumentFindings> run() {
    List<Row> documents =
        jdbc.sql("SELECT id, sha256, failure_code FROM document ORDER BY sha256")
            .query(
                (rs, _) ->
                    new Row(
                        new DocumentId(rs.getObject("id", UUID.class)),
                        rs.getString("sha256"),
                        rs.getString("failure_code")))
            .list();
    var results = new ArrayList<DocumentFindings>();
    for (Row document : documents) {
      OptionalInt piiRun = runs.latestSucceededRun(document.id(), Stage.PII);
      if (piiRun.isEmpty()) {
        continue;
      }
      diagnoser
          .diagnose(document.id(), piiRun.getAsInt())
          .ifPresent(
              findings ->
                  results.add(
                      new DocumentFindings(
                          document.sha256(),
                          LeakChecker.FAILURE_CODE.equals(document.failureCode()),
                          findings)));
    }
    return List.copyOf(results);
  }
}
