package dev.invoiceintel.eval.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.invoiceintel.eval.metrics.fields.HeaderField;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KeysetLabelTokenizerTest {

  private static final String NUMBER = "SYN-0000001";

  private final KeysetLabelTokenizer tokenizer =
      KeysetLabelTokenizer.fromEnvironment(TestTokenKeyset.env());

  @Test
  void token_startsWithTheFieldsPiiType() {
    assertThat(tokenizer.token(HeaderField.INVOICE_NUMBER, NUMBER))
        .matches("INVOICE_NUMBER_[A-Z2-7]{8}");
    assertThat(tokenizer.token(HeaderField.ORDER_NUMBER, NUMBER))
        .matches("ORDER_NUMBER_[A-Z2-7]{8}");
  }

  @Test
  void token_originalInvoiceRef_equalsTheInvoiceNumbersToken() {
    assertThat(tokenizer.token(HeaderField.ORIGINAL_INVOICE_REF, NUMBER))
        .isEqualTo(tokenizer.token(HeaderField.INVOICE_NUMBER, NUMBER));
  }

  @Test
  void token_otherKeyset_differs() {
    KeysetLabelTokenizer other = KeysetLabelTokenizer.fromEnvironment(TestTokenKeyset.env());

    assertThat(other.token(HeaderField.ORDER_NUMBER, NUMBER))
        .isNotEqualTo(tokenizer.token(HeaderField.ORDER_NUMBER, NUMBER));
  }

  @Test
  void token_fieldWithoutToken_isRejectedWithoutQuotingTheValue() {
    assertThatThrownBy(() -> tokenizer.token(HeaderField.SELLER_NAME, NUMBER))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("SELLER_NAME")
        .hasMessageNotContaining(NUMBER);
  }

  @Test
  void fromEnvironment_noKeyset_namesTheVariable() {
    assertThatThrownBy(() -> KeysetLabelTokenizer.fromEnvironment(Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("TOKEN_KEYSET is not set");
  }
}
