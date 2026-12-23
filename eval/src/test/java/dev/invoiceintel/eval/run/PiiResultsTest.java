package dev.invoiceintel.eval.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.invoiceintel.pipeline.piiscore.PiiCounts;
import dev.invoiceintel.pipeline.piiscore.PiiScore;
import dev.invoiceintel.pipeline.piiscore.PiiSpanType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PiiResultsTest {

  @TempDir Path dir;

  /** Two of four names missed in one document (one not in its text); one wrong span in another. */
  static PiiResults sample() {
    PiiCounts names = new PiiCounts(4, 2, 2, 1, 2, 2);
    PiiCounts phones = new PiiCounts(4, 4, 4, 0, 3, 2);
    Map<String, PiiScore> documents = new LinkedHashMap<>();
    documents.put("a".repeat(64), new PiiScore(names, Map.of(PiiSpanType.PERSON, names)));
    documents.put("b".repeat(64), new PiiScore(phones, Map.of(PiiSpanType.PHONE, phones)));
    return new PiiResults(documents, List.of("c".repeat(64)));
  }

  @Test
  void writeThenRead_roundTrips() {
    sample().write(dir);

    assertThat(PiiResults.read(dir)).contains(sample());
  }

  @Test
  void total_sumsDocuments() {
    assertThat(sample().total().total()).isEqualTo(new PiiCounts(8, 6, 6, 1, 5, 4));
  }

  @Test
  void read_noFile_isEmpty() {
    assertThat(PiiResults.read(dir)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not json",
        "{\"documents\": []}",
        "{\"documents\": [{\"sha256\": \"x\", \"byType\": {\"NOPE\": {}}}], \"unscored\": []}",
        "{\"documents\": [{\"sha256\": \"x\", \"byType\": {\"PAN\": {\"expected\": 1}}}],"
            + " \"unscored\": []}"
      })
  void read_malformedFile_throwsNamingTheFile(String content) throws IOException {
    Files.writeString(dir.resolve(PiiResults.FILE), content);

    assertThatThrownBy(() -> PiiResults.read(dir))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(PiiResults.FILE);
  }
}
