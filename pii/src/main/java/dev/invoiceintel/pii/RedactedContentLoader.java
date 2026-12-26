package dev.invoiceintel.pii;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pii.internal.PiiSpanRepository;
import dev.invoiceintel.pii.internal.RedactedBlobRepository;
import dev.invoiceintel.storage.BlobKey;
import dev.invoiceintel.storage.BlobStore;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextLayerStore;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Rebuilds the {@link RedactedContent} of a finished PII run for the Extract stage (architecture.md
 * §6.3, §6.4, ADR-17): the latest text layer with each stored {@code pii_span} replaced by its
 * token or marker, the same way {@link TextRedactor} built it. It reads no vault values, so the
 * content holds no original PII.
 *
 * <p>Page images are attached only when asked for. They come from the masked {@code
 * REDACTED_PAGE}s, but only the text layer's readable words are copied from them (ADR-43): a mask
 * covers words, so a QR code, barcode or handwriting would otherwise reach the model unread.
 *
 * <p>Only runs that succeeded may be loaded: the caller passes the run number of the latest
 * succeeded PII run, so a document whose PII stage failed never yields a {@code RedactedContent}.
 */
public final class RedactedContentLoader {

  private final BlobStore blobStore;
  private final TextLayerStore layers;
  private final PiiSpanRepository spans;
  private final RedactedBlobRepository blobs;
  private final RedactionMode mode;
  private final ImageRedactor imageRedactor = new ImageRedactor();

  /**
   * @param mode the configured redaction mode, which the PII runs were made with
   */
  public RedactedContentLoader(BlobStore blobStore, JdbcClient jdbc, RedactionMode mode) {
    this.blobStore = Objects.requireNonNull(blobStore, "blobStore");
    this.layers = new TextLayerStore(jdbc);
    this.spans = new PiiSpanRepository(jdbc);
    this.blobs = new RedactedBlobRepository(jdbc);
    this.mode = Objects.requireNonNull(mode, "mode");
  }

  /**
   * The redacted content of PII run {@code piiRunNo}, or empty if the text layer, or a page's
   * masked image when {@code withImages} is set, is missing.
   *
   * @param withImages whether the caller sends page images to the model
   * @throws IllegalArgumentException if a stored span doesn't fit the text layer
   */
  public Optional<RedactedContent> load(DocumentId documentId, int piiRunNo, boolean withImages) {
    Objects.requireNonNull(documentId, "documentId");
    Optional<TextLayer> layer = layers.latest(documentId);
    if (layer.isEmpty()) {
      return Optional.empty();
    }
    Map<Integer, List<PiiSpanRepository.Row>> rowsByPage = new HashMap<>();
    for (PiiSpanRepository.Row row : spans.findByRun(documentId, piiRunNo)) {
      rowsByPage.computeIfAbsent(row.pageNo(), k -> new ArrayList<>()).add(row);
    }
    Map<Integer, BlobKey> images = withImages ? blobs.pages(documentId) : Map.of();
    var pages = new ArrayList<RedactedContent.Page>(layer.get().pages().size());
    for (TextPage page : layer.get().pages()) {
      List<PiiSpanRepository.Row> rows = rowsByPage.remove(page.pageNo());
      List<PiiSpan> pageSpans = spans(page, rows == null ? List.of() : rows);
      RedactedContent.Page redacted = page(page, rows == null ? List.of() : rows, pageSpans);
      if (withImages) {
        BlobKey key = images.get(page.pageNo());
        Optional<byte[]> png = key == null ? Optional.empty() : blobStore.get(key);
        if (png.isEmpty()) {
          return Optional.empty();
        }
        redacted = redacted.withImage(imageRedactor.keepWords(page, pageSpans, png.get()));
      }
      pages.add(redacted);
    }
    if (!rowsByPage.isEmpty()) {
      throw new IllegalArgumentException("spans on pages not in the text layer");
    }
    return Optional.of(new RedactedContent(documentId, mode, pages));
  }

  private static List<PiiSpan> spans(TextPage page, List<PiiSpanRepository.Row> rows) {
    PageText text = PageText.of(page);
    var pageSpans = new ArrayList<PiiSpan>(rows.size());
    for (PiiSpanRepository.Row row : rows) {
      if (row.end() > text.text().length()) {
        throw new IllegalArgumentException("span ends beyond page " + page.pageNo() + " text");
      }
      pageSpans.add(
          new PiiSpan(
              row.pageNo(), row.start(), row.end(), PiiType.valueOf(row.type()), row.detector()));
    }
    return pageSpans;
  }

  private static RedactedContent.Page page(
      TextPage page, List<PiiSpanRepository.Row> rows, List<PiiSpan> pageSpans) {
    List<String> replacements = rows.stream().map(PiiSpanRepository.Row::token).toList();
    return TextRedactor.replaceWords(page, PageText.of(page), pageSpans, replacements);
  }
}
