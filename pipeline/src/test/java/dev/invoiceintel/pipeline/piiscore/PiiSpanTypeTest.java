package dev.invoiceintel.pipeline.piiscore;

import static org.assertj.core.api.Assertions.assertThat;

import dev.invoiceintel.pii.PiiType;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PiiSpanTypeTest {

  @Test
  void piiSpanType_matchesThePiiStagesTypes() {
    assertThat(Arrays.stream(PiiSpanType.values()).map(Enum::name))
        .containsExactlyElementsOf(Arrays.stream(PiiType.values()).map(Enum::name).toList());
  }
}
