package dev.invoiceintel.app.eval;

import static org.assertj.core.api.Assertions.assertThat;

import dev.invoiceintel.pii.LeakFinding;
import dev.invoiceintel.pii.LeakFinding.Shape;
import dev.invoiceintel.pii.PiiType;
import dev.invoiceintel.pipeline.leak.LeakDiagnosis.DocumentFindings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class LeakDiagnosisRunTest {

  private static final LeakFinding CITY =
      new LeakFinding(PiiType.ADDRESS, "ner:x", Shape.ONE_WORD, 2, 0, false, false);
  private static final LeakFinding NAME =
      new LeakFinding(PiiType.PERSON, "ner:x", Shape.SEVERAL_WORDS, 0, 1, false, true);

  @TempDir Path output;

  @Test
  void run_failedAndPassedDocuments_countsAndWritesFindings(CapturedOutput logs)
      throws IOException {
    var run =
        new LeakDiagnosisRun(
            () ->
                List.of(
                    new DocumentFindings("a".repeat(64), true, List.of(CITY, CITY, NAME)),
                    new DocumentFindings("b".repeat(64), true, List.of()),
                    new DocumentFindings("c".repeat(64), false, List.of(CITY))));

    assertThat(run.run(output.resolve("new"))).isEqualTo(new LeakDiagnosisRun.Summary(3, 2, 1));

    assertThat(Files.readString(output.resolve("new").resolve(LeakDiagnosisRun.FILE)))
        .contains("a".repeat(64), "b".repeat(64), "c".repeat(64))
        .contains("SELLER_DATA", "ELSEWHERE", "ANSWER_FORMAT");
    assertThat(logs)
        .contains("3 documents checked, 2 failed the leak check, 1 unexplained")
        .contains("ELSEWHERE+ANSWER_FORMAT");
  }
}
