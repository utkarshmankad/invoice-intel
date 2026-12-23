package dev.invoiceintel.app.eval;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code invoice-intel.pii-score.*} (architecture.md §10): set {@code labels} to score the PII
 * stage at start-up instead of serving. Both are unset in every profile; the owner passes them on
 * the command line.
 *
 * @param labels folder of label files, read only; they hold real values (.claude/rules/pii.md)
 * @param output the eval batch's results folder, which gets {@value PiiScoreRun#FILE} and {@value
 *     PiiScoreRun#MISSES_FILE}
 */
@ConfigurationProperties("invoice-intel.pii-score")
public record PiiScoreProperties(Path labels, Path output) {}
