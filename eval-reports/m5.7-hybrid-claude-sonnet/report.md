# Eval run m5.7-hybrid-claude-sonnet

| Setting | Value |
|---|---|
| Started | 2026-12-26T11:09:43.798912Z |
| Dataset | data/labels |
| Strategy | HYBRID |
| Model | claude-sonnet |
| Runner | results |
| Git SHA | 137bd8f34dce911a59f98c884cd9bb690f78bd62 |
| Model IDs called | claude-sonnet-5-5 |
| Prompt versions | invoice-extraction-hybrid/v1 |
| USD to INR | n/a |

## Documents

| Status | Count |
|---|---|
| Total | 20 |
| Extracted | 18 |
| Failed | 2 |
| Skipped | 0 |
| Auto-approved | 6 |
| Needs review | 12 |

## Metrics

| Metric | Value | Target |
|---|---|---|
| Header field accuracy | 92.4% | ≥ 95% digital, ≥ 85% scan/photo (§9) |
| Line-item F1 | 0.8889 (P 0.8889, R 0.8889) | ≥ 0.90 digital (§9) |
| Straight-through rate | 30.0% | ≥ 70% (§9) |
| False auto-approval rate | 0.0% | ≤ 2% (§9) |
| Cost per document (USD) | $0.071623 |  |
| Cost per document (INR) | n/a | ≤ ₹1 (NFR-4) |
| Latency p50 | 23755 ms |  |
| Latency p95 | 32055 ms | ≤ 20 s digital PDF (NFR-3) |

Rates are over documents the runner ran (extracted or failed); field metrics over extracted documents. A document is correct when every header field and line item matches its label. Latency is the runner's wall time per document. sellerAddress is compared without punctuation, spacing or a country at the end (ADR-40).

## Field accuracy

| Field | Correct | Total | Accuracy |
|---|---|---|---|
| documentClass | 18 | 18 | 100.0% |
| invoiceNumber | 16 | 18 | 88.9% |
| invoiceDate | 18 | 18 | 100.0% |
| orderNumber | 18 | 18 | 100.0% |
| orderDate | 18 | 18 | 100.0% |
| sellerName | 16 | 18 | 88.9% |
| sellerGstin | 16 | 18 | 88.9% |
| sellerPan | 16 | 18 | 88.9% |
| sellerAddress | 16 | 18 | 88.9% |
| placeOfSupply | 18 | 18 | 100.0% |
| placeOfDelivery | 15 | 18 | 83.3% |
| buyerState | 18 | 18 | 100.0% |
| reverseCharge | 15 | 18 | 83.3% |
| currency | 18 | 18 | 100.0% |
| subtotal | 15 | 18 | 83.3% |
| totalTax | 16 | 18 | 88.9% |
| grandTotal | 16 | 18 | 88.9% |
| amountInWords | 16 | 18 | 88.9% |
| originalInvoiceRef | 17 | 18 | 94.4% |

## Reconciliation

| Metric | Value | Target |
|---|---|---|
| Reconciliation match rate | 44.4% | ≥ 95% (§9) |
| Documents reconciled | 18 | |
| Documents matched | 8 | |

| Order status | Rows |
|---|---|
| MATCHED | 8 |
| AMOUNT_MISMATCH | 10 |
| DATE_MISMATCH | 0 |
| INVOICE_WITHOUT_ORDER | 0 |
| ORDER_WITHOUT_INVOICE | 846 |

The eval batch reconciled every decided document in the database with the order history imported there; the match rate is documents in MATCHED rows over all reconciled documents (ADR-26).
