package dev.invoiceintel.extract;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ModelAnswerTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "{\"a\":{\"value\":null,\"confidence\":0,\"source\":\"LLM\",\"evidence\":null}}"
            + "|{\"a\":null}",
        "{\"a\":{\"value\":null,\"confidence\":null}}|{\"a\":null}",
        "{\"l\":[{\"a\":{\"value\":null}}]}|{\"l\":[{\"a\":null}]}",
        "{\"a\":{\"value\":1,\"evidence\":{\"page\":null,\"lineRefs\":[]}}}"
            + "|{\"a\":{\"value\":1,\"evidence\":null}}",
        "{\"a\":{\"value\":1,\"evidence\":{\"page\":0,\"lineRefs\":[]}}}"
            + "|{\"a\":{\"value\":1,\"evidence\":null}}",
        "{\"evidence\":{\"page\":1,\"box\":{\"x\":null,\"y\":2}}}"
            + "|{\"evidence\":{\"page\":1,\"box\":null}}",
      })
  @DisplayName("a field without a value, and evidence without a place, become null")
  void normalize_emptyFieldOrEvidence_becomesNull(String answer, String expected) {
    assertThat(ModelAnswer.normalize(answer)).isEqualTo(expected);
  }

  @Test
  void normalize_answerInCodeBlock_isReadToo() {
    assertThat(ModelAnswer.normalize("```json\n{\"a\":{\"value\":null}}\n```"))
        .isEqualTo("{\"a\":null}");
  }

  @Test
  void normalize_otherValues_keepTheirDigits() {
    assertThat(ModelAnswer.normalize("{\"a\":{\"value\":null},\"b\":{\"value\":118.00}}"))
        .isEqualTo("{\"a\":null,\"b\":{\"value\":118.00}}");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not json",
        "{\"a\":",
        "} {",
        "{ \"a\" : {\"value\": 118.00} }",
        "{\"value\":null,\"other\":1}"
      })
  @DisplayName("anything else is passed on exactly as the model wrote it")
  void normalize_nothingToChange_returnsTheAnswerItself(String answer) {
    assertThat(ModelAnswer.normalize(answer)).isSameAs(answer);
  }
}
