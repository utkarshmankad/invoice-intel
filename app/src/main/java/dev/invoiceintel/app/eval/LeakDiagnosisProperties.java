package dev.invoiceintel.app.eval;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code invoice-intel.leak-diagnosis.*} (architecture.md §10): set {@code output} to explain leak
 * failures at start-up instead of serving. Unset in every profile; the owner passes it on the
 * command line.
 *
 * @param output folder that gets {@value LeakDiagnosisRun#FILE}
 */
@ConfigurationProperties("invoice-intel.leak-diagnosis")
public record LeakDiagnosisProperties(Path output) {}
