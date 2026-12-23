package dev.invoiceintel.eval.metrics.fields;

import static org.assertj.core.api.Assertions.assertThat;

import dev.invoiceintel.eval.metrics.fields.HeaderField.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ValueComparisonTest {

  @ParameterizedTest(name = "{0}: [{1}] vs [{2}] -> {3}")
  @CsvSource(
      nullValues = "NULL",
      value = {
        // null semantics (architecture §9.2)
        "TEXT,   NULL,                    NULL,                   true",
        "TEXT,   NULL,                    Example Store,          false",
        "TEXT,   Example Store,           NULL,                   false",
        "TEXT,   '   ',                   NULL,                   true",
        // text: trim, collapse whitespace, ignore case
        "TEXT,   Example  Books   Store,  ' example books store ', true",
        "TEXT,   Karnataka,               Kerala,                 false",
        "TEXT,   TAX_INVOICE,             tax_invoice,            true",
        "TEXT,   true,                    TRUE,                   true",
        // tokens: exact after trim
        "TOKEN,  INV_7f3a,                ' INV_7f3a ',           true",
        "TOKEN,  INV_7f3a,                inv_7f3a,               false",
        "TOKEN,  INV_7f3a,                NULL,                   false",
        // dates: ISO, else text fallback
        "DATE,   2024-03-15,              2024-03-15,             true",
        "DATE,   2024-03-15,              2024-03-16,             false",
        "DATE,   15/03/2024,              15/03/2024,             true",
        "DATE,   2024-03-15,              15/03/2024,             false",
        // amounts: by value, scale ignored, else text fallback
        "AMOUNT, 1227.20,                 1227.2,                 true",
        "AMOUNT, 1227.20,                 1227.21,                false",
        "AMOUNT, 299.00,                  299,                    true",
        "AMOUNT, n/a,                     N/A,                    true",
        "AMOUNT, 299.00,                  n/a,                    false",
        // text keeps punctuation significant
        "TEXT,   'Example Co., Ltd',      Example Co Ltd,         false",
      })
  void matches_table(Kind kind, String expected, String actual, boolean match) {
    assertThat(ValueComparison.matches(kind, expected, actual)).isEqualTo(match);
  }

  @ParameterizedTest(name = "[{0}] vs [{1}] -> {2}")
  @CsvSource(
      delimiter = '|',
      nullValues = "NULL",
      value = {
        // punctuation, spacing and case (ADR-40)
        "1 Example Road, Pune, 411001     | 1 example road Pune - 411001         | true",
        "Plot No.4, Example Park          | Plot No. 4 Example Park              | true",
        "Shop 4/A, Example Park           | Shop 4A, Example Park                | true",
        "Example Park, पुणे                 | example park पुणे                      | true",
        // a country at the end
        "1 Example Road, Pune, 411001     | 1 Example Road, Pune, 411001, IN     | true",
        "1 Example Road, Pune, India      | 1 Example Road, Pune                 | true",
        "1 Example Road, Pune, India      | 1 Example Road, Pune, IN.            | true",
        // only at the end, and only as a word of its own
        "1 India Road, Pune               | 1 Road, Pune                         | false",
        "1 Example Road, Berlin           | 1 Example Road, Berl                 | false",
        "India                            | NULL                                 | false",
        "India                            | Pune                                 | false",
        // every word and number still counts, in order
        "1 Example Road, Pune, 411001     | 1 Example Road, Pune                 | false",
        "1 Example Road, Pune, 411001     | 1 Example Road, Pune, 411002         | false",
        "1 Example Road, Pune             | Pune, 1 Example Road                 | false",
        "1 Example Road, Pune             | Example Store, 1 Example Road, Pune  | false",
        "Unit 1, 23 Example Road          | Unit 12, 3 Example Road              | false",
        "1 Example Road, Pune, 411001     | 1 Example Road, [REDACTED:ADDRESS]   | false",
        // nothing but punctuation is compared as text
        "-                                | -                                    | true",
        "-                                | /                                    | false",
        "NULL                             | NULL                                 | true",
        "1 Example Road, Pune             | NULL                                 | false",
      })
  void matches_address(String expected, String actual, boolean match) {
    assertThat(ValueComparison.matches(Kind.ADDRESS, expected, actual)).isEqualTo(match);
    assertThat(ValueComparison.matches(Kind.ADDRESS, actual, expected)).isEqualTo(match);
  }

  @Test
  void addressRule_onlySellerAddress() {
    assertThat(HeaderField.values())
        .filteredOn(field -> field.kind() == Kind.ADDRESS)
        .containsExactly(HeaderField.SELLER_ADDRESS);
  }
}
