package dev.invoiceintel.app.eval;

import dev.invoiceintel.pipeline.piiscore.PiiScorer;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Scores the PII stage at start-up when {@code invoice-intel.pii-score.labels} is set, then closes
 * the application (architecture.md §6.9, ADR-34). The job server is off so that starting the app
 * can't resume an unfinished document and call a model:
 *
 * <pre>
 * ./gradlew :app:bootRun --args='--spring.profiles.active=local
 *     --jobrunr.background-job-server.enabled=false
 *     --invoice-intel.pii-score.labels=data/labels --invoice-intel.pii-score.output=data/eval-results'
 * </pre>
 */
@Configuration(proxyBeanMethods = false)
public class PiiScoreConfiguration {

  @Bean
  PiiScoreRun piiScoreRun(JdbcClient jdbc) {
    return new PiiScoreRun(new PiiScorer(jdbc));
  }

  @Bean
  @ConditionalOnProperty(prefix = "invoice-intel.pii-score", name = "labels")
  ApplicationRunner piiScoreRunner(
      PiiScoreRun run,
      PiiScoreProperties properties,
      EvalBatchProperties batch,
      ConfigurableApplicationContext context) {
    if (properties.output() == null) {
      throw new IllegalStateException("set invoice-intel.pii-score.output");
    }
    if (batch.input() != null) {
      throw new IllegalStateException("run the eval batch and the PII score one after the other");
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
