package dev.invoiceintel.eval.run;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * A throwaway {@code TOKEN_KEYSET} per call (PII-7). {@code eval} has no Tink on its compile
 * classpath, so the HmacKey message is written by hand, as {@code scripts/ci/stack-credentials.sh}
 * does.
 */
final class TestTokenKeyset {

  /** HmacKey: params {SHA256, 32-byte tag}, then the header of a 32-byte key_value. */
  private static final byte[] HMAC_SHA256_HEADER = {0x12, 4, 0x08, 3, 0x10, 32, 0x1a, 32};

  private TestTokenKeyset() {}

  static Map<String, String> env() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    byte[] message =
        ByteBuffer.allocate(HMAC_SHA256_HEADER.length + key.length)
            .put(HMAC_SHA256_HEADER)
            .put(key)
            .array();
    String json =
        """
        {"primaryKeyId": 1, "key": [{"keyData": {
          "typeUrl": "type.googleapis.com/google.crypto.tink.HmacKey",
          "value": "%s", "keyMaterialType": "SYMMETRIC"},
          "status": "ENABLED", "keyId": 1, "outputPrefixType": "RAW"}]}
        """
            .formatted(Base64.getEncoder().encodeToString(message));
    return Map.of("TOKEN_KEYSET", json);
  }
}
