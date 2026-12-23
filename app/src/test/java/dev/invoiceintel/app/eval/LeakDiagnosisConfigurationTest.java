package dev.invoiceintel.app.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.support.GenericApplicationContext;

class LeakDiagnosisConfigurationTest {

  private final LeakDiagnosisConfiguration configuration = new LeakDiagnosisConfiguration();
  private final LeakDiagnosisRun run = new LeakDiagnosisRun(List::of);

  @TempDir Path output;

  @Test
  void runner_outputSet_writesTheFileAndClosesTheApp() throws Exception {
    try (var context = new GenericApplicationContext()) {
      context.refresh();

      configuration
          .leakDiagnosisRunner(
              run,
              new LeakDiagnosisProperties(output),
              new EvalBatchProperties(null, null),
              new PiiScoreProperties(null, null),
              context)
          .run(new DefaultApplicationArguments());

      assertThat(output.resolve(LeakDiagnosisRun.FILE)).exists();
      assertThat(context.isActive()).isFalse();
    }
  }

  @Test
  void runner_withTheEvalBatch_isRefused() {
    try (var context = new GenericApplicationContext()) {
      assertThatThrownBy(
              () ->
                  configuration.leakDiagnosisRunner(
                      run,
                      new LeakDiagnosisProperties(output),
                      new EvalBatchProperties(output, output),
                      new PiiScoreProperties(null, null),
                      context))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("on its own");
    }
  }
}
