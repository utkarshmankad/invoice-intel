# Eval run m5.6-text-claude-sonnet-labels2-adr40

| Setting | Value |
|---|---|
| Started | 2026-12-23T22:20:06.348Z |
| Dataset | data/labels |
| Strategy | TEXT |
| Model | claude-sonnet |
| Runner | results |
| Git SHA | b7c34f7de5fbd2b09b2673ed749400da42404b13 |
| Model IDs called | claude-sonnet-5-5 |
| Prompt versions | invoice-extraction/v1 |
| USD to INR | n/a |

## Documents

| Status | Count |
|---|---|
| Total | 20 |
| Extracted | 20 |
| Failed | 0 |
| Skipped | 0 |
| Auto-approved | 3 |
| Needs review | 17 |

## Metrics

| Metric | Value | Target |
|---|---|---|
| Header field accuracy | 93.4% | ≥ 95% digital, ≥ 85% scan/photo (§9) |
| Line-item F1 | 0.9524 (P 0.9524, R 0.9524) | ≥ 0.90 digital (§9) |
| Straight-through rate | 10.0% | ≥ 70% (§9) |
| False auto-approval rate | 5.0% | ≤ 2% (§9) |
| Cost per document (USD) | $0.048127 |  |
| Cost per document (INR) | n/a | ≤ ₹1 (NFR-4) |
| Latency p50 | 12177 ms |  |
| Latency p95 | 28735 ms | ≤ 20 s digital PDF (NFR-3) |

Rates are over documents the runner ran (extracted or failed); field metrics over extracted documents. A document is correct when every header field and line item matches its label. Latency is the runner's wall time per document. sellerAddress is compared without punctuation, spacing or a country at the end (ADR-40).

## Field accuracy

| Field | Correct | Total | Accuracy |
|---|---|---|---|
| documentClass | 20 | 20 | 100.0% |
| invoiceNumber | 18 | 20 | 90.0% |
| invoiceDate | 20 | 20 | 100.0% |
| orderNumber | 19 | 20 | 95.0% |
| orderDate | 20 | 20 | 100.0% |
| sellerName | 19 | 20 | 95.0% |
| sellerGstin | 19 | 20 | 95.0% |
| sellerPan | 18 | 20 | 90.0% |
| sellerAddress | 14 | 20 | 70.0% |
| placeOfSupply | 20 | 20 | 100.0% |
| placeOfDelivery | 18 | 20 | 90.0% |
| buyerState | 20 | 20 | 100.0% |
| reverseCharge | 17 | 20 | 85.0% |
| currency | 20 | 20 | 100.0% |
| subtotal | 18 | 20 | 90.0% |
| totalTax | 18 | 20 | 90.0% |
| grandTotal | 19 | 20 | 95.0% |
| amountInWords | 19 | 20 | 95.0% |
| originalInvoiceRef | 19 | 20 | 95.0% |

## Reconciliation

| Metric | Value | Target |
|---|---|---|
| Reconciliation match rate | 40.0% | ≥ 95% (§9) |
| Documents reconciled | 20 | |
| Documents matched | 8 | |

| Order status | Rows |
|---|---|
| MATCHED | 8 |
| AMOUNT_MISMATCH | 11 |
| DATE_MISMATCH | 0 |
| INVOICE_WITHOUT_ORDER | 1 |
| ORDER_WITHOUT_INVOICE | 845 |

The eval batch reconciled every decided document in the database with the order history imported there; the match rate is documents in MATCHED rows over all reconciled documents (ADR-26).

## PII detection

| Metric | Value | Target |
|---|---|---|
| PII recall | 100.0% | ≥ 99%, zero leaks (§9) |
| PII precision | 92.1% | ≥ 90% (§9) |
| PII recall, same type | 99.7% |  |
| PII missed | 0 |  |
| Of those, label text not found on its page | 0 |  |
| Documents scored | 20 |  |
| Documents without a PII run | 0 |  |

| Type | Labelled | Missed | Recall | Detected | Correct | Precision |
|---|---|---|---|---|---|---|
| PERSON | 65 | 0 | 100.0% | 76 | 74 | 97.4% |
| ADDRESS | 132 | 0 | 100.0% | 126 | 107 | 84.9% |
| PIN_CODE | 45 | 0 | 100.0% | 46 | 45 | 97.8% |
| PHONE | 0 | 0 | n/a | 1 | 0 | 0.0% |
| PAN | 0 | 0 | n/a | 1 | 0 | 0.0% |
| ORDER_NUMBER | 25 | 0 | 100.0% | 25 | 25 | 100.0% |
| INVOICE_NUMBER | 30 | 0 | 100.0% | 30 | 30 | 100.0% |

Counts are label occurrences in the page text; one is found when detected spans cover at least half of it. Label text that isn't on its page (a label typo or garbled OCR) counts as missed (ADR-34).
