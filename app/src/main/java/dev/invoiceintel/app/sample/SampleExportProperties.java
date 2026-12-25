package dev.invoiceintel.app.sample;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code invoice-intel.sample-export.*} (architecture.md §10): set {@code labels} to export
 * redacted samples at start-up instead of serving. Unset in every profile; the owner passes both on
 * the command line.
 *
 * @param labels folder of label files that say which documents to export, and their expected values
 * @param output new or empty folder for the owner's review, never {@code data/samples-redacted}
 */
@ConfigurationProperties("invoice-intel.sample-export")
public record SampleExportProperties(Path labels, Path output) {}
