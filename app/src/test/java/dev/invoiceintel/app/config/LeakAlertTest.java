package dev.invoiceintel.app.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import dev.invoiceintel.common.DocumentId;
import dev.invoiceintel.common.logging.LogContext;
import dev.invoiceintel.common.metrics.InvoiceMetrics;
import dev.invoiceintel.pii.PiiType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;

/** The alert as the structured JSON encoder writes it inside a stage run (NFR-6, PII-6). */
class LeakAlertTest {

  private final StructuredLogEncoder encoder = new StructuredLogEncoder();
  private final List<String> lines = new ArrayList<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(LeakAlert.class);
  private final AppenderBase<ILoggingEvent> appender =
      new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
          lines.add(new String(encoder.encode(event), StandardCharsets.UTF_8));
        }
      };

  @BeforeEach
  void attach() {
    var context = new LoggerContext();
    context.putObject(Environment.class.getName(), new MockEnvironment());
    encoder.setContext(context);
    encoder.setFormat("ecs");
    encoder.start();
    appender.setContext(logger.getLoggerContext());
    appender.start();
    logger.addAppender(appender);
  }

  @AfterEach
  void detach() {
    logger.detachAppender(appender);
    encoder.stop();
  }

  @Test
  void leakDetected_insideAStageRun_logsDocumentAndTypes() {
    DocumentId document = DocumentId.random();

    try (var _ = LogContext.forStageRun(document.value(), "EXTRACT", 1)) {
      new LeakAlert(InvoiceMetrics.NONE)
          .leakDetected(document, EnumSet.of(PiiType.PERSON, PiiType.ADDRESS));
    }

    assertThat(lines)
        .singleElement()
        .asString()
        .contains("PII leak in LLM response")
        .containsOnlyOnce("\"documentId\":\"" + document.value() + "\"")
        .contains("\"piiTypes\":[\"PERSON\",\"ADDRESS\"]");
  }
}
