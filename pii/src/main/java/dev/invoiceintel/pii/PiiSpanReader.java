package dev.invoiceintel.pii;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.internal.PiiSpanRepository;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reads the stored spans of a PII run: positions, types and detector names, never values or tokens
 * (PII-8). Offsets refer to the {@link PageText} of the text layer the run was made from.
 */
public final class PiiSpanReader {

  private final PiiSpanRepository spans;

  public PiiSpanReader(JdbcClient jdbc) {
    this.spans = new PiiSpanRepository(jdbc);
  }

  /** The spans PII run {@code runNo} of a document replaced, by page and start offset. */
  public List<PiiSpan> spans(DocumentId documentId, int runNo) {
    return spans.findByRun(Objects.requireNonNull(documentId, "documentId"), runNo).stream()
        .map(
            row ->
                new PiiSpan(
                    row.pageNo(),
                    row.start(),
                    row.end(),
                    PiiType.valueOf(row.type()),
                    row.detector()))
        .toList();
  }
}
