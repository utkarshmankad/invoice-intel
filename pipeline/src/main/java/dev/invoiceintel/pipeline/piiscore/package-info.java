/**
 * PII recall and precision (EVAL-2, specs §6.3, architecture.md §6.9, ADR-34): locates label spans
 * in page text and scores the PII stage's stored spans against them with ≥ 50% character coverage.
 * It lives here because it needs both the raw page text and the detected spans, which only the
 * pipeline may read together (§4.1). Nothing in this package logs, prints or returns span text
 * (PII-8); callers get counts.
 */
package dev.invoiceintel.pipeline.piiscore;
