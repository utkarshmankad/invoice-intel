package dev.invoiceintel.pii;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Synthetic values only (testing.md). */
class PiiWordsTest {

  @ParameterizedTest
  @CsvSource({
    "Goa,true",
    "' TAMIL  NADU, ',true",
    "Pune,false",
    "'Pune, Maharashtra',false",
    "'',false"
  })
  void isStateName_onlyAStateName_isTrue(String value, boolean expected) {
    assertThat(PiiWords.isStateName(value)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({
    "'',true",
    "B,true",
    "12345,true",
    "'#12,',true",
    "123456,false",
    "Om,false",
    "12B,false"
  })
  void isTooShort_singleCharacterOrShortNumber_isTrue(String value, boolean expected) {
    assertThat(PiiWords.isTooShort(value)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"IN,true", "'India.',true", "'Pune, India',false", "Indiana,false", "'',false"})
  void isCountry_onlyTheCountry_isTrue(String value, boolean expected) {
    assertThat(PiiWords.isCountry(value)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({
    "Mr Asha Fakename,'asha, fakename',true",
    "Asha Fakename,Asha Fakename,true",
    "Ravindra Fakename,Ravi,false",
    "Asha Test Fakename,Asha Fakename,false",
    "Asha,'-',false"
  })
  void contains_wholeWordsInOrder_isTrue(String value, String part, boolean expected) {
    assertThat(PiiWords.contains(value, part)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"'',0", "'-',0", "Asha,1", "'12, Test Lane',3"})
  void count_countsWords(String value, int expected) {
    assertThat(PiiWords.count(value)).isEqualTo(expected);
  }
}
