# Eval run m5.7-text-claude-haiku

| Setting | Value |
|---|---|
| Started | 2026-12-26T11:02:20.616884Z |
| Dataset | data/labels |
| Strategy | TEXT |
| Model | claude-haiku |
| Runner | results |
| Git SHA | 137bd8f34dce911a59f98c884cd9bb690f78bd62 |
| Model IDs called | claude-haiku-5-5 |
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
| Header field accuracy | 85.3% | ≥ 95% digital, ≥ 85% scan/photo (§9) |
| Line-item F1 | 0.9048 (P 0.9048, R 0.9048) | ≥ 0.90 digital (§9) |
| Straight-through rate | 5.0% | ≥ 70% (§9) |
| False auto-approval rate | 10.0% | ≤ 2% (§9) |
| Cost per document (USD) | $0.003494 |  |
| Cost per document (INR) | n/a | ≤ ₹1 (NFR-4) |
| Latency p50 | 14262 ms |  |
| Latency p95 | 24981 ms | ≤ 20 s digital PDF (NFR-3) |

Rates are over documents the runner ran (extracted or failed); field metrics over extracted documents. A document is correct when every header field and line item matches its label. Latency is the runner's wall time per document. sellerAddress is compared without punctuation, spacing or a country at the end (ADR-40).

## Field accuracy

| Field | Correct | Total | Accuracy |
|---|---|---|---|
| documentClass | 20 | 20 | 100.0% |
| invoiceNumber | 17 | 20 | 85.0% |
| invoiceDate | 20 | 20 | 100.0% |
| orderNumber | 19 | 20 | 95.0% |
| orderDate | 20 | 20 | 100.0% |
| sellerName | 17 | 20 | 85.0% |
| sellerGstin | 18 | 20 | 90.0% |
| sellerPan | 17 | 20 | 85.0% |
| sellerAddress | 3 | 20 | 15.0% |
| placeOfSupply | 18 | 20 | 90.0% |
| placeOfDelivery | 16 | 20 | 80.0% |
| buyerState | 19 | 20 | 95.0% |
| reverseCharge | 11 | 20 | 55.0% |
| currency | 20 | 20 | 100.0% |
| subtotal | 17 | 20 | 85.0% |
| totalTax | 17 | 20 | 85.0% |
| grandTotal | 18 | 20 | 90.0% |
| amountInWords | 18 | 20 | 90.0% |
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
