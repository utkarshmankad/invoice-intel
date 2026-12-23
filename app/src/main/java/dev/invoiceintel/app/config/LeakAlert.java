package dev.invoiceintel.app.config;

import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.common.metrics.InvoiceMetrics;
import dev.invoiceintel.pii.LeakChecker;
import dev.invoiceintel.pii.PiiType;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counts and logs a leak found by the Extract stage's leak check (PII-6, architecture.md §12): the
 * document ID (from the stage run's MDC) and leaked types only, never values (PII-8).
 */
final class LeakAlert implements LeakChecker.Listener {

  private static final Logger log = LoggerFactory.getLogger(LeakAlert.class);

  private final InvoiceMetrics metrics;

  LeakAlert(InvoiceMetrics metrics) {
    this.metrics = Objects.requireNonNull(metrics, "metrics");
  }

  @Override
  public void leakDetected(DocumentId documentId, Set<PiiType> types) {
    metrics.piiLeak();
    // The stage run's MDC already has documentId (LogContext). Adding it again makes the JSON
    // encoder reject the whole line, which would hide the leaked types.
    log.atError().addKeyValue("piiTypes", types).log("PII leak in LLM response");
  }
}
