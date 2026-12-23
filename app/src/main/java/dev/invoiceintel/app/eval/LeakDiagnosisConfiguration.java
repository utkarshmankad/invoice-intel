package dev.invoiceintel.app.eval;

import dev.invoiceintel.pii.LeakDiagnoser;
import dev.invoiceintel.pii.PiiVault;
import dev.invoiceintel.pipeline.leak.LeakDiagnosis;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Explains leak failures at start-up when {@code invoice-intel.leak-diagnosis.output} is set, then
 * closes the application (architecture.md §6.9, ADR-35). The job server is off so that starting the
 * app can't resume an unfinished document and call a model:
 *
 * <pre>
 * ./gradlew :app:bootRun --args='--spring.profiles.active=local
 *     --jobrunr.background-job-server.enabled=false
 *     --invoice-intel.leak-diagnosis.output=data/eval-results'
 * </pre>
 */
@Configuration(proxyBeanMethods = false)
public class LeakDiagnosisConfiguration {

  @Bean
  LeakDiagnosisRun leakDiagnosisRun(PiiVault vault, JdbcClient jdbc) {
    return new LeakDiagnosisRun(new LeakDiagnosis(jdbc, new LeakDiagnoser(vault, jdbc))::run);
  }

  @Bean
  @ConditionalOnProperty(prefix = "invoice-intel.leak-diagnosis", name = "output")
  ApplicationRunner leakDiagnosisRunner(
      LeakDiagnosisRun run,
      LeakDiagnosisProperties properties,
      EvalBatchProperties batch,
      PiiScoreProperties score,
      ConfigurableApplicationContext context) {
    if (batch.input() != null || score.labels() != null) {
      throw new IllegalStateException(
          "run the leak diagnosis on its own, not with the eval batch or the PII score");
    }
    return _ -> {
      try {
        run.run(properties.output());
      } finally {
        context.close();
      }
    };
  }
}
