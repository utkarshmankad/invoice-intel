package dev.invoiceintel.app.sample;

import dev.invoiceintel.app.config.InvoiceIntelProperties;
import dev.invoiceintel.app.eval.EvalBatchProperties;
import dev.invoiceintel.app.eval.LeakDiagnosisProperties;
import dev.invoiceintel.app.eval.PiiScoreProperties;
import dev.invoiceintel.pii.PiiDetectors;
import dev.invoiceintel.pii.TokenGenerator;
import dev.invoiceintel.pipeline.DocumentNumberTokens;
import dev.invoiceintel.pipeline.SampleExporter;
import dev.invoiceintel.storage.BlobStore;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Exports redacted samples at start-up when {@code invoice-intel.sample-export.labels} is set, then
 * closes the application (architecture.md §6.10, ADR-42). The job server is off so that starting
 * the app can't resume an unfinished document and call a model:
 *
 * <pre>
 * ./gradlew :app:bootRun --args='--spring.profiles.active=local
 *     --jobrunr.background-job-server.enabled=false
 *     --invoice-intel.sample-export.labels=data/labels
 *     --invoice-intel.sample-export.output=data/samples-review'
 * </pre>
 */
@Configuration(proxyBeanMethods = false)
public class SampleExportConfiguration {

  @Bean
  SampleExportRun sampleExportRun(
      BlobStore blobStore,
      JdbcClient jdbc,
      PiiDetectors detectors,
      TokenGenerator tokens,
      InvoiceIntelProperties properties) {
    return new SampleExportRun(
        new SampleExporter(blobStore, jdbc, detectors, properties.text().dpi())::export,
        DocumentNumberTokens.of(tokens));
  }

  @Bean
  @ConditionalOnProperty(prefix = "invoice-intel.sample-export", name = "labels")
  ApplicationRunner sampleExportRunner(
      SampleExportRun run,
      SampleExportProperties properties,
      EvalBatchProperties batch,
      PiiScoreProperties score,
      LeakDiagnosisProperties diagnosis,
      ConfigurableApplicationContext context) {
    if (properties.output() == null) {
      throw new IllegalStateException("set invoice-intel.sample-export.output");
    }
    if (batch.input() != null || score.labels() != null || diagnosis.output() != null) {
      throw new IllegalStateException("run the sample export on its own, not with an eval step");
    }
    return _ -> {
      try {
        run.run(properties.labels(), properties.output());
      } finally {
        context.close();
      }
    };
  }
}
