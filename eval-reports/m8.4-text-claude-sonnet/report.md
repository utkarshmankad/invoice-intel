# Eval run m8.4-text-claude-sonnet

| Setting | Value |
|---|---|
| Started | 2026-12-27T15:59:28.900742Z |
| Dataset | data/labels |
| Strategy | TEXT |
| Model | claude-sonnet |
| Runner | results |
| Git SHA | 4e4a2aa38f9b5305b410b3b6107ba98690b933d5 |
| Model IDs called | claude-sonnet-5-5 |
| Prompt versions | invoice-extraction/v1 |
| USD to INR | 93.00 |

## Documents

| Status | Count |
|---|---|
| Total | 20 |
| Extracted | 20 |
| Failed | 0 |
| Skipped | 0 |
| Auto-approved | 9 |
| Needs review | 11 |

## Metrics

| Metric | Value | Target |
|---|---|---|
| Header field accuracy | 94.5% | ≥ 95% digital, ≥ 85% scan/photo (§9) |
| Line-item F1 | 0.9524 (P 0.9524, R 0.9524) | ≥ 0.90 digital (§9) |
| Straight-through rate | 40.0% | ≥ 70% (§9) |
| False auto-approval rate | 5.0% | ≤ 2% (§9) |
| Cost per document (USD) | $0.035085 |  |
| Cost per document (INR) | ₹3.26 | ≤ ₹1 (NFR-4) |
| Latency p50 | 11101 ms |  |
| Latency p95 | 16889 ms | ≤ 20 s digital PDF (NFR-3) |

Rates are over documents the runner ran (extracted or failed); field metrics over extracted documents. A document is correct when every header field and line item matches its label. Latency is the runner's wall time per document. sellerAddress is compared without punctuation, spacing or a country at the end (ADR-40).

## Field accuracy

| Field | Correct | Total | Accuracy |
|---|---|---|---|
| documentClass | 20 | 20 | 100.0% |
| invoiceNumber | 17 | 20 | 85.0% |
| invoiceDate | 20 | 20 | 100.0% |
| orderNumber | 19 | 20 | 95.0% |
| orderDate | 20 | 20 | 100.0% |
| sellerName | 19 | 20 | 95.0% |
| sellerGstin | 19 | 20 | 95.0% |
| sellerPan | 19 | 20 | 95.0% |
| sellerAddress | 16 | 20 | 80.0% |
| placeOfSupply | 20 | 20 | 100.0% |
| placeOfDelivery | 18 | 20 | 90.0% |
| buyerState | 20 | 20 | 100.0% |
| reverseCharge | 19 | 20 | 95.0% |
| currency | 20 | 20 | 100.0% |
| subtotal | 18 | 20 | 90.0% |
| totalTax | 18 | 20 | 90.0% |
| grandTotal | 19 | 20 | 95.0% |
| amountInWords | 19 | 20 | 95.0% |
| originalInvoiceRef | 19 | 20 | 95.0% |

## Reconciliation

| Metric | Value | Target |
|---|---|---|
| Reconciliation match rate | 55.0% | ≥ 95% (§9) |
| Documents reconciled | 20 | |
| Documents matched | 11 | |

| Order status | Rows |
|---|---|
| MATCHED | 11 |
| AMOUNT_MISMATCH | 8 |
| DATE_MISMATCH | 0 |
| INVOICE_WITHOUT_ORDER | 1 |
| ORDER_WITHOUT_INVOICE | 845 |

The eval batch reconciled every decided document in the database with the order history imported there; the match rate is documents in MATCHED rows over all reconciled documents (ADR-26).

## PII detection

| Metric | Value | Target |
|---|---|---|
| PII recall | 100.0% | ≥ 99%, zero leaks (§9) |
| PII precision | 93.4% | ≥ 90% (§9) |
| PII recall, same type | 99.7% |  |
| PII missed | 0 |  |
| Of those, label text not found on its page | 0 |  |
| Documents scored | 20 |  |
| Documents without a PII run | 0 |  |

| Type | Labelled | Missed | Recall | Detected | Correct | Precision |
|---|---|---|---|---|---|---|
| PERSON | 65 | 0 | 100.0% | 76 | 74 | 97.4% |
| ADDRESS | 132 | 0 | 100.0% | 125 | 108 | 86.4% |
| PIN_CODE | 45 | 0 | 100.0% | 45 | 45 | 100.0% |
| PHONE | 0 | 0 | n/a | 1 | 0 | 0.0% |
| ORDER_NUMBER | 25 | 0 | 100.0% | 25 | 25 | 100.0% |
| INVOICE_NUMBER | 30 | 0 | 100.0% | 30 | 30 | 100.0% |

Counts are label occurrences in the page text; one is found when detected spans cover at least half of it. Label text that isn't on its page (a label typo or garbled OCR) counts as missed (ADR-34).
