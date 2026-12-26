package dev.invoiceintel.pipeline;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.pipeline.internal.PiiStageRepository;
import dev.invoiceintel.storage.BlobKey;
import dev.invoiceintel.storage.BlobStore;
import dev.invoiceintel.text.ImagePreprocessor;
import dev.invoiceintel.text.TextExtractionException;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import dev.invoiceintel.text.TextSource;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The image each page's word boxes were measured on (architecture.md §6.3): the stored {@code
 * PAGE_IMAGE} for PDF text, the preprocessed one for OCR pages. Raw pages, so only code that masks
 * them may use it.
 */
final class MeasuredPageImages {

  private final BlobStore blobStore;
  private final PiiStageRepository documents;
  private volatile ImagePreprocessor preprocessor;

  MeasuredPageImages(BlobStore blobStore, JdbcClient jdbc) {
    this.blobStore = Objects.requireNonNull(blobStore, "blobStore");
    this.documents = new PiiStageRepository(jdbc);
  }

  /**
   * By page number, one for every page of {@code layer}.
   *
   * @throws StageFailedException if a page image is missing or can't be preprocessed
   */
  Map<Integer, byte[]> of(DocumentId documentId, TextLayer layer) {
    Map<Integer, BlobKey> keys = documents.pageImages(documentId);
    Map<Integer, byte[]> images = new HashMap<>();
    for (TextPage page : layer.pages()) {
      BlobKey key = keys.get(page.pageNo());
      if (key == null) {
        throw new StageFailedException(PiiStageHandler.PAGE_IMAGE_MISSING);
      }
      byte[] stored =
          blobStore
              .get(key)
              .orElseThrow(() -> new StageFailedException(PiiStageHandler.PAGE_IMAGE_MISSING));
      images.put(page.pageNo(), page.source() == TextSource.OCR ? preprocess(stored) : stored);
    }
    return images;
  }

  private byte[] preprocess(byte[] stored) {
    try {
      return preprocessor().preprocess(stored).png();
    } catch (TextExtractionException e) {
      throw new StageFailedException(PiiStageHandler.REDACTION_FAILED);
    }
  }

  // OpenCV's native library loads on first use, so digital PDFs never need it.
  private ImagePreprocessor preprocessor() {
    ImagePreprocessor current = preprocessor;
    if (current == null) {
      synchronized (this) {
        current = preprocessor;
        if (current == null) {
          current = new ImagePreprocessor();
          preprocessor = current;
        }
      }
    }
    return current;
  }
}
