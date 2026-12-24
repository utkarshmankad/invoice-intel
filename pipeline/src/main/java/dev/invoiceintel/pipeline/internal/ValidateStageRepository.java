package dev.invoiceintel.pipeline.internal;

import dev.invoiceintel.common.DocumentClass;
import dev.invoiceintel.common.DocumentId;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The {@code document} reads of the Validate stage. */
public final class ValidateStageRepository {

  private final JdbcClient jdbc;

  public ValidateStageRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** The Text stage's class hint (TXT-4), {@link DocumentClass#OTHER} when it set none. */
  public DocumentClass documentClass(DocumentId documentId) {
    return jdbc.sql("SELECT document_class FROM document WHERE id = ?")
        .param(documentId.value())
        .query(String.class)
        .optional()
        .map(DocumentClass::valueOf)
        .orElse(DocumentClass.OTHER);
  }

  /**
   * Whether two pages show invoice numbers and share none, so the PDF probably holds several
   * invoices (ADR-41). Reads page numbers and tokens only, never a value.
   */
  public boolean showsSeveralInvoices(DocumentId documentId) {
    return jdbc.sql(
            """
            WITH numbers AS (
              SELECT DISTINCT page_no, token FROM pii_span
              WHERE document_id = :id AND type = 'INVOICE_NUMBER'
                AND run_no = (SELECT max(run_no) FROM pii_span WHERE document_id = :id)
            )
            SELECT EXISTS (
              SELECT 1 FROM numbers a JOIN numbers b ON a.page_no < b.page_no
              WHERE NOT EXISTS (
                SELECT 1 FROM numbers c JOIN numbers d ON c.token = d.token
                WHERE c.page_no = a.page_no AND d.page_no = b.page_no))
            """)
        .param("id", documentId.value())
        .query(Boolean.class)
        .single();
  }
}
