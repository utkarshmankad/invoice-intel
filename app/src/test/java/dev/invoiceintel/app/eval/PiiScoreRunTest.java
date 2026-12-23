package dev.invoiceintel.app.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.invoiceintel.pipeline.piiscore.PiiScorer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Label reading; {@code EvalSmokeIT} covers scoring against a database. */
class PiiScoreRunTest {

  private static final String SHA = "a".repeat(64);

  @TempDir Path labels;
  @TempDir Path output;

  // Never connects: every case here ends before the database is read.
  private final PiiScoreRun run =
      new PiiScoreRun(new PiiScorer(JdbcClient.create(new DriverManagerDataSource())));

  @ParameterizedTest
  @ValueSource(
      strings = {
        "secret name, not json",
        "{\"sha256\": \"other\", \"piiSpans\": []}",
        "{\"sha256\": \"SHA\"}",
        "{\"sha256\": \"SHA\", \"piiSpans\": [{\"type\": \"secret\", \"page\": 1, \"text\": \"x\"}]}",
        "{\"sha256\": \"SHA\", \"piiSpans\": [{\"type\": \"PAN\", \"page\": 0, \"text\": \"secret\"}]}",
        "{\"sha256\": \"SHA\", \"piiSpans\": [{\"type\": \"PAN\", \"page\": 1}]}"
      })
  void run_malformedLabel_failsNamingTheFileOnly(String content) throws IOException {
    Files.writeString(labels.resolve(SHA + ".json"), content.replace("SHA", SHA));

    assertThatThrownBy(() -> run.run(labels, output))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SHA + ".json")
        .hasMessageNotContaining("secret")
        .hasNoCause();
    assertThat(output.resolve(PiiScoreRun.FILE)).doesNotExist();
    assertThat(output.resolve(PiiScoreRun.MISSES_FILE)).doesNotExist();
  }

  @Test
  void run_onlyPseudonymizedLabels_hasNothingToScore() throws IOException {
    Files.writeString(
        labels.resolve(SHA + ".json"),
        "{'sha256': 'SHA', 'pseudonymized': true, 'piiSpans': []}"
            .replace("SHA", SHA)
            .replace('\'', '"'));

    assertThatThrownBy(() -> run.run(labels, output))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("no hand labels");
  }

  @Test
  void run_labelsNotAFolder_fails() {
    assertThatThrownBy(() -> run.run(labels.resolve("missing"), output))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not a folder");
  }
}
