package dev.invoiceintel.extract;

import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Brings a model's answer into the shape of the extraction records before it is parsed (EXT-1,
 * architecture.md §6.5, ADR-46).
 *
 * <p>The JSON schema generated from the records marks every field as a required object, so a model
 * writes {@code {"value": null, …}} for a field the document lacks, where the records expect {@code
 * null}. The two mean the same; rejecting the first cost a paid repair call. Evidence without a
 * page, or with an incomplete box, points nowhere and is dropped too. No value is changed or added,
 * and a required field without a value is still rejected.
 */
final class ModelAnswer {

  private static final Set<String> FIELD_KEYS = Set.of("value", "confidence", "source", "evidence");

  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
          .build();

  private ModelAnswer() {}

  /** The normalized answer, or {@code raw} itself if there is nothing to change or no JSON. */
  static String normalize(String raw) {
    // Models wrap the object in a code block at times.
    int start = raw.indexOf('{');
    int end = raw.lastIndexOf('}');
    if (start < 0 || end < start) {
      return raw;
    }
    JsonNode tree;
    try {
      tree = JSON.readTree(raw.substring(start, end + 1));
    } catch (JacksonException e) {
      return raw; // The parser reports it.
    }
    return clean(tree) ? JSON.writeValueAsString(tree) : raw;
  }

  /** Cleans {@code node}'s children; true if any changed. */
  private static boolean clean(JsonNode node) {
    boolean changed = false;
    if (node instanceof ObjectNode object) {
      for (Map.Entry<String, JsonNode> entry : object.properties()) {
        if (isEmpty(entry.getKey(), entry.getValue())) {
          entry.setValue(object.nullNode());
          changed = true;
        } else {
          changed |= clean(entry.getValue());
        }
      }
    } else if (node instanceof ArrayNode array) {
      for (JsonNode element : array) {
        changed |= clean(element);
      }
    }
    return changed;
  }

  private static boolean isEmpty(String name, JsonNode node) {
    if (!node.isObject()) {
      return false;
    }
    return switch (name) {
      case "evidence" -> node.path("page").asInt(0) < 1;
      case "box" -> node.valueStream().anyMatch(side -> !side.isNumber());
      default -> node.path("value").isNull() && FIELD_KEYS.containsAll(node.propertyNames());
    };
  }
}
