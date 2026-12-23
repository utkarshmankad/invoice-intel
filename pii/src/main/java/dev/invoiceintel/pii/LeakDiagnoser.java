package dev.invoiceintel.pii;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.common.extraction.InvoiceExtraction;
import dev.invoiceintel.pii.internal.PiiSpanRepository;
import dev.invoiceintel.pii.internal.PiiVaultRepository;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextLayerStore;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Explains {@code PII_LEAK} failures (PII-6, ADR-35). The failed answer is discarded, so this looks
 * for each hidden value of a document in the redacted text the model was sent, with {@link
 * LeakChecker}'s own matching, and says whether it shows in seller data, elsewhere in the text or
 * in the answer's format.
 *
 * <p>Like the leak check it decrypts vault values into local variables only; findings hold types
 * and counts (PII-8). It changes nothing and calls no model.
 */
public final class LeakDiagnoser {

  private static final LeakChecker.Haystack ANSWER_FORMAT = LeakChecker.Haystack.of(answerFormat());

  private final PiiVault vault;
  private final TextLayerStore layers;
  private final PiiSpanRepository spans;
  private final PiiVaultRepository entries;

  public LeakDiagnoser(PiiVault vault, JdbcClient jdbc) {
    this.vault = Objects.requireNonNull(vault, "vault");
    this.layers = new TextLayerStore(jdbc);
    this.spans = new PiiSpanRepository(jdbc);
    this.entries = new PiiVaultRepository(jdbc);
  }

  /**
   * The hidden values of PII run {@code piiRunNo} that are still readable, or empty if the document
   * has no text layer.
   *
   * @throws IllegalStateException if a vault entry can't be decrypted
   */
  public Optional<List<LeakFinding>> diagnose(DocumentId documentId, int piiRunNo) {
    Objects.requireNonNull(documentId, "documentId");
    Optional<TextLayer> layer = layers.latest(documentId);
    if (layer.isEmpty()) {
      return Optional.empty();
    }
    List<VaultEntry> known =
        entries.findByDocument(documentId).stream()
            .map(row -> new VaultEntry(row.token(), PiiType.valueOf(row.type()), row.ciphertext()))
            .toList();
    return Optional.of(
        diagnose(vault, layer.get(), spans.findByRun(documentId, piiRunNo), known, documentId));
  }

  static List<LeakFinding> diagnose(
      PiiVault vault,
      TextLayer layer,
      List<PiiSpanRepository.Row> rows,
      List<VaultEntry> known,
      DocumentId documentId) {
    List<VisibleWord> text = VisibleWord.of(layer, rows, DocumentContext.of(documentId, layer));
    LeakChecker.Haystack sent =
        LeakChecker.Haystack.of(
            text.stream().map(VisibleWord::word).collect(Collectors.joining(" ")));
    var findings = new ArrayList<LeakFinding>();
    for (VaultEntry entry : known) {
      String value = vault.open(entry);
      boolean format = ANSWER_FORMAT.contains(value);
      if (!format && !sent.contains(value)) {
        continue;
      }
      String[] needle = LeakChecker.canonical(value).split(" ");
      int seller = 0;
      int elsewhere = 0;
      for (int i = 0; i + needle.length <= text.size(); i++) {
        List<VisibleWord> window = text.subList(i, i + needle.length);
        if (!VisibleWord.matches(window, needle)) {
          continue;
        }
        if (window.stream().allMatch(VisibleWord::seller)) {
          seller++;
        } else {
          elsewhere++;
        }
      }
      findings.add(
          new LeakFinding(
              entry.type(),
              detectors(rows, entry.token()),
              shape(needle),
              seller,
              elsewhere,
              seller + elsewhere == 0 && sent.contains(value),
              format));
    }
    return List.copyOf(findings);
  }

  private static String detectors(List<PiiSpanRepository.Row> rows, String token) {
    return rows.stream()
        .filter(row -> row.token().equals(token))
        .map(PiiSpanRepository.Row::detector)
        .collect(Collectors.toCollection(TreeSet::new))
        .stream()
        .collect(Collectors.joining(","));
  }

  private static LeakFinding.Shape shape(String[] needle) {
    String all = String.join("", needle);
    if (all.chars().allMatch(Character::isDigit)) {
      return all.length() < LeakChecker.MIN_DIGITS
          ? LeakFinding.Shape.SHORT_NUMBER
          : LeakFinding.Shape.LONG_NUMBER;
    }
    if (needle.length > 1) {
      return LeakFinding.Shape.SEVERAL_WORDS;
    }
    return all.length() <= 3 ? LeakFinding.Shape.SHORT_WORD : LeakFinding.Shape.ONE_WORD;
  }

  /**
   * Every word an answer holds whatever the document says: the schema's field names and enum
   * constants, JSON literals, and the names in tokens and markers.
   */
  private static String answerFormat() {
    var words = new TreeSet<String>(List.of("true", "false", "null", "ID", "REDACTED"));
    Arrays.stream(PiiType.values()).map(Enum::name).forEach(words::add);
    collect(InvoiceExtraction.class, words, new HashSet<>());
    // The separator keeps one entry's words from joining the next one's.
    return String.join(" " + VisibleWord.REPLACED + " ", words);
  }

  private static void collect(Type type, Collection<String> words, Set<Type> seen) {
    if (!seen.add(type)) {
      return;
    }
    if (type instanceof ParameterizedType generic) {
      collect(generic.getRawType(), words, seen);
      for (Type argument : generic.getActualTypeArguments()) {
        collect(argument, words, seen);
      }
    } else if (type instanceof Class<?> c && c.isEnum()) {
      for (Object constant : c.getEnumConstants()) {
        words.add(((Enum<?>) constant).name());
      }
    } else if (type instanceof Class<?> c && c.isRecord()) {
      for (RecordComponent component : c.getRecordComponents()) {
        words.add(component.getName());
        collect(component.getGenericType(), words, seen);
      }
    }
  }
}
