package dev.invoiceintel.eval.run;

import dev.invoiceintel.eval.metrics.fields.FieldCounts;
import dev.invoiceintel.eval.metrics.fields.HeaderField;
import dev.invoiceintel.pipeline.piiscore.PiiCounts;
import dev.invoiceintel.pipeline.piiscore.PiiScore;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/**
 * The Markdown report of a run ({@code report.md}, EVAL-1): configuration (EVAL-4), document
 * counts, the EVAL-2 metrics beside the spec §9 / NFR-3 / NFR-4 targets, and per-field accuracy.
 * Counts, rates, amounts and field names only.
 */
public final class RunReport {

  /** Shown for a metric that has no value in this run (nothing ran, no rate given). */
  static final String NONE = "n/a";

  static final String HEADER_ACCURACY = "Header field accuracy";
  static final String LINE_ITEM_F1 = "Line-item F1";
  static final String STRAIGHT_THROUGH = "Straight-through rate";
  static final String FALSE_AUTO_APPROVAL = "False auto-approval rate";
  static final String COST_USD = "Cost per document (USD)";
  static final String COST_INR = "Cost per document (INR)";
  static final String P50 = "Latency p50";
  static final String P95 = "Latency p95";
  static final String MATCH_RATE = "Reconciliation match rate";
  static final String PII_RECALL = "PII recall";
  static final String PII_PRECISION = "PII precision";

  private static final Map<String, String> TARGETS =
      Map.of(
          HEADER_ACCURACY, "≥ 95% digital, ≥ 85% scan/photo (§9)",
          LINE_ITEM_F1, "≥ 0.90 digital (§9)",
          STRAIGHT_THROUGH, "≥ 70% (§9)",
          FALSE_AUTO_APPROVAL, "≤ 2% (§9)",
          COST_INR, "≤ ₹1 (NFR-4)",
          P95, "≤ 20 s digital PDF (NFR-3)",
          MATCH_RATE, "≥ 95% (§9)",
          PII_RECALL, "≥ 99%, zero leaks (§9)",
          PII_PRECISION, "≥ 90% (§9)");

  private RunReport() {}

  /** The report text of a run without reconciliation or PII counts. */
  public static String markdown(RunConfig config, RunSummary summary) {
    return markdown(config, summary, null, null);
  }

  /**
   * The report text; a {@code Reconciliation} section follows the field accuracy when {@code
   * reconciliation} isn't null, and a {@code PII detection} section when {@code pii} isn't.
   */
  public static String markdown(
      RunConfig config, RunSummary summary, ReconciliationCounts reconciliation, PiiResults pii) {
    StringBuilder md = new StringBuilder(2048);
    md.append("# Eval run ").append(config.runId()).append("\n\n");
    md.append("| Setting | Value |\n|---|---|\n");
    row(md, "Started", config.startedAt().toString());
    row(md, "Dataset", config.dataset());
    row(md, "Strategy", config.strategy());
    row(md, "Model", config.model());
    row(md, "Runner", config.runner());
    row(md, "Git SHA", config.gitSha());
    row(md, "Model IDs called", list(config.modelIds()));
    row(md, "Prompt versions", list(config.promptVersions()));
    row(md, "USD to INR", config.usdInr() == null ? NONE : config.usdInr().toPlainString());
    md.append("\n## Documents\n\n| Status | Count |\n|---|---|\n");
    row(md, "Total", Integer.toString(summary.documents()));
    row(md, "Extracted", Integer.toString(summary.extracted()));
    row(md, "Failed", Integer.toString(summary.failed()));
    row(md, "Skipped", Integer.toString(summary.skipped()));
    row(md, "Auto-approved", Integer.toString(summary.autoApproved()));
    row(md, "Needs review", Integer.toString(summary.needsReview()));
    md.append("\n## Metrics\n\n| Metric | Value | Target |\n|---|---|---|\n");
    Map<String, String> metrics = metrics(summary, config.usdInr());
    for (Map.Entry<String, String> e : metrics.entrySet()) {
      md.append("| ")
          .append(e.getKey())
          .append(" | ")
          .append(e.getValue())
          .append(" | ")
          .append(TARGETS.getOrDefault(e.getKey(), ""))
          .append(" |\n");
    }
    md.append(
        "\nRates are over documents the runner ran (extracted or failed); field metrics over"
            + " extracted documents. A document is correct when every header field and line item"
            + " matches its label. Latency is the runner's wall time per document."
            + " sellerAddress is compared without punctuation, spacing or a country at the end"
            + " (ADR-40).\n");
    md.append("\n## Field accuracy\n\n| Field | Correct | Total | Accuracy |\n|---|---|---|---|\n");
    for (HeaderField field : HeaderField.values()) {
      FieldCounts counts = summary.perField().get(field);
      md.append("| ")
          .append(field.labelKey())
          .append(" | ")
          .append(counts.correct())
          .append(" | ")
          .append(counts.total())
          .append(" | ")
          .append(counts.total() == 0 ? NONE : percent(counts.accuracy()))
          .append(" |\n");
    }
    if (reconciliation != null) {
      reconciliation(md, reconciliation);
    }
    if (pii != null) {
      pii(md, pii);
    }
    return md.toString();
  }

  private static void reconciliation(StringBuilder md, ReconciliationCounts counts) {
    md.append("\n## Reconciliation\n\n| Metric | Value | Target |\n|---|---|---|\n");
    md.append("| ")
        .append(MATCH_RATE)
        .append(" | ")
        .append(percent(counts.matchRate()))
        .append(" | ")
        .append(TARGETS.get(MATCH_RATE))
        .append(" |\n");
    md.append("| Documents reconciled | ").append(counts.documents()).append(" | |\n");
    md.append("| Documents matched | ").append(counts.matchedDocuments()).append(" | |\n");
    md.append("\n| Order status | Rows |\n|---|---|\n");
    counts.orders().forEach((status, rows) -> row(md, status, Integer.toString(rows)));
    md.append(
        "\nThe eval batch reconciled every decided document in the database with the order history"
            + " imported there; the match rate is documents in MATCHED rows over all reconciled"
            + " documents (ADR-26).\n");
  }

  private static void pii(StringBuilder md, PiiResults pii) {
    PiiScore score = pii.total();
    PiiCounts total = score.total();
    md.append("\n## PII detection\n\n| Metric | Value | Target |\n|---|---|---|\n");
    metric(md, PII_RECALL, percent(total.recall()));
    metric(md, PII_PRECISION, percent(total.precision()));
    metric(md, "PII recall, same type", percent(total.typedRecall()));
    metric(md, "PII missed", Long.toString(total.expected() - total.found()));
    metric(md, "Of those, label text not found on its page", Long.toString(total.unlocated()));
    metric(md, "Documents scored", Integer.toString(pii.documents().size()));
    metric(md, "Documents without a PII run", Integer.toString(pii.unscored().size()));
    md.append("\n| Type | Labelled | Missed | Recall | Detected | Correct | Precision |\n");
    md.append("|---|---|---|---|---|---|---|\n");
    score
        .byType()
        .forEach(
            (type, c) -> {
              if (!c.equals(PiiCounts.ZERO)) {
                md.append("| ").append(type.name());
                md.append(" | ").append(c.expected());
                md.append(" | ").append(c.expected() - c.found());
                md.append(" | ").append(percent(c.recall()));
                md.append(" | ").append(c.detected());
                md.append(" | ").append(c.correct());
                md.append(" | ").append(percent(c.precision())).append(" |\n");
              }
            });
    if (total.expected() > total.found()) {
      md.append("\n| Document with missed PII | Missed | Text not found |\n|---|---|---|\n");
      pii.documents()
          .forEach(
              (sha256, document) -> {
                PiiCounts c = document.total();
                if (c.expected() > c.found()) {
                  md.append("| ").append(sha256);
                  md.append(" | ").append(c.expected() - c.found());
                  md.append(" | ").append(c.unlocated()).append(" |\n");
                }
              });
    }
    md.append(
        "\nCounts are label occurrences in the page text; one is found when detected spans cover"
            + " at least half of it. Label text that isn't on its page (a label typo or garbled"
            + " OCR) counts as missed (ADR-34).\n");
  }

  private static void metric(StringBuilder md, String name, String value) {
    md.append("| ").append(name).append(" | ").append(value);
    md.append(" | ").append(TARGETS.getOrDefault(name, "")).append(" |\n");
  }

  /** The EVAL-2 metrics by display name, in report order; {@code compare} prints the same. */
  public static Map<String, String> metrics(RunSummary summary, BigDecimal usdInr) {
    Map<String, String> m = new LinkedHashMap<>();
    m.put(HEADER_ACCURACY, percent(summary.headerAccuracy()));
    m.put(
        LINE_ITEM_F1,
        summary.extracted() == 0
            ? NONE
            : String.format(
                Locale.ROOT,
                "%.4f (P %.4f, R %.4f)",
                summary.lineItems().f1(),
                summary.lineItems().precision(),
                summary.lineItems().recall()));
    m.put(STRAIGHT_THROUGH, percent(summary.straightThroughRate()));
    m.put(FALSE_AUTO_APPROVAL, percent(summary.falseAutoApprovalRate()));
    BigDecimal usd = summary.costPerDocumentUsd();
    m.put(COST_USD, usd == null ? NONE : "$" + usd.toPlainString());
    BigDecimal inr = summary.costPerDocumentInr(usdInr);
    m.put(COST_INR, inr == null ? NONE : "₹" + inr.toPlainString());
    m.put(P50, millis(summary.p50LatencyMs()));
    m.put(P95, millis(summary.p95LatencyMs()));
    return m;
  }

  private static void row(StringBuilder md, String name, String value) {
    md.append("| ").append(name).append(" | ").append(value).append(" |\n");
  }

  private static String list(List<String> values) {
    return values.isEmpty() ? "none" : String.join(", ", values);
  }

  private static String percent(OptionalDouble rate) {
    return rate.isPresent() ? percent(rate.getAsDouble()) : NONE;
  }

  private static String percent(double rate) {
    return String.format(Locale.ROOT, "%.1f%%", rate * 100);
  }

  private static String millis(OptionalLong ms) {
    return ms.isPresent() ? ms.getAsLong() + " ms" : NONE;
  }
}
