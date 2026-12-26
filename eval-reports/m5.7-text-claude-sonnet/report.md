# Eval run m5.7-text-claude-sonnet

| Setting | Value |
|---|---|
| Started | 2026-12-26T10:24:46.122295Z |
| Dataset | data/labels |
| Strategy | TEXT |
| Model | claude-sonnet |
| Runner | results |
| Git SHA | 137bd8f34dce911a59f98c884cd9bb690f78bd62 |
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
| Auto-approved | 8 |
| Needs review | 12 |

## Metrics

| Metric | Value | Target |
|---|---|---|
| Header field accuracy | 96.6% | ≥ 95% digital, ≥ 85% scan/photo (§9) |
| Line-item F1 | 1.0000 (P 1.0000, R 1.0000) | ≥ 0.90 digital (§9) |
| Straight-through rate | 35.0% | ≥ 70% (§9) |
| False auto-approval rate | 5.0% | ≤ 2% (§9) |
| Cost per document (USD) | $0.046580 |  |
| Cost per document (INR) | n/a | ≤ ₹1 (NFR-4) |
| Latency p50 | 11978 ms |  |
| Latency p95 | 29960 ms | ≤ 20 s digital PDF (NFR-3) |

Rates are over documents the runner ran (extracted or failed); field metrics over extracted documents. A document is correct when every header field and line item matches its label. Latency is the runner's wall time per document. sellerAddress is compared without punctuation, spacing or a country at the end (ADR-40).

## Field accuracy

| Field | Correct | Total | Accuracy |
|---|---|---|---|
| documentClass | 20 | 20 | 100.0% |
| invoiceNumber | 19 | 20 | 95.0% |
| invoiceDate | 20 | 20 | 100.0% |
| orderNumber | 19 | 20 | 95.0% |
| orderDate | 20 | 20 | 100.0% |
| sellerName | 20 | 20 | 100.0% |
| sellerGstin | 20 | 20 | 100.0% |
| sellerPan | 19 | 20 | 95.0% |
| sellerAddress | 14 | 20 | 70.0% |
| placeOfSupply | 20 | 20 | 100.0% |
| placeOfDelivery | 18 | 20 | 90.0% |
| buyerState | 20 | 20 | 100.0% |
| reverseCharge | 20 | 20 | 100.0% |
| currency | 20 | 20 | 100.0% |
| subtotal | 19 | 20 | 95.0% |
| totalTax | 19 | 20 | 95.0% |
| grandTotal | 20 | 20 | 100.0% |
| amountInWords | 20 | 20 | 100.0% |
| originalInvoiceRef | 20 | 20 | 100.0% |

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
