# Invoice Intel

Invoice Intel turns Indian GST purchase invoices into checked, structured data. It reads PDFs,
scans and photos, removes personal data **before** any remote model sees the document, extracts
the invoice fields with an LLM, checks them against arithmetic and GST rules, and reconciles them
with an order-history export. Documents it isn't sure about go to a review page.

It is a single-user portfolio project: Java 25, Spring Boot 4, Postgres, S3-compatible storage.
The benchmark corpus is the owner's own Amazon.in purchase history.

> **Status, 2026-12-27.** Built and evaluated on 20 real, labelled invoices. Reading quality and
> privacy are close to or above target. Automation, reconciliation and cost are not: **five of the
> nine measured targets are missed**, and [the results](#results) show each one.

## The problem

Small businesses and freelancers in India get purchase invoices in dozens of seller-specific
layouts. Typing them into a ledger is slow, and a mistake in a GST field (seller GSTIN, tax
split, place of supply) can cost real money through a rejected input tax credit.

An LLM copes well with varied layouts, but using one raises three questions, and this project is
mostly about them:

1. **Privacy.** Invoices carry names, addresses and phone numbers. How do you guarantee that none
   of it reaches a third-party model?
2. **Trust.** A model can return a wrong total with full confidence. How do you decide which
   results need a person?
3. **Evidence.** How do you know it works, beyond a few good-looking examples?

## How it works

```mermaid
flowchart LR
    U[PDF, scan or photo] --> T[Text<br/>PDF text layer or OCR]
    T --> P[PII gate<br/>detect, tokenize, mask]
    P -->|RedactedContent only| X[Extract<br/>LLM, typed output]
    X --> L[Leak check]
    L --> V[Validate<br/>7 rules and a score]
    V --> A[Auto-approved]
    V --> R[Needs review]
    R --> H[Review UI<br/>correct and approve]
    A --> C[Reconcile]
    R --> C
    H --> C
    O[Order-history CSV] -->|order numbers tokenized| C
```

| Stage | What it does |
|-------|--------------|
| Text | Uses the PDF's text layer when there is one. Otherwise deskews and cleans the page with OpenCV and reads it with Tesseract. Keeps a box for every word. |
| PII gate | Finds personal data, replaces it with tokens in the text and masks it in the page images. |
| Extract | Sends redacted text, masked images or both to the configured model and parses the answer into typed records. An invalid answer gets one repair attempt. |
| Leak check | Searches the model's raw response for the document's real personal values. A hit fails the document. |
| Validate | Checks sums, tax amounts, GSTIN checksum and state code, CGST/SGST versus IGST, tax types against the GST start date, and the amount in words. |
| Reconcile | Compares invoices, less credit notes, with the order's total and date. |

It is a modular monolith: one deployable, with module boundaries that ArchUnit tests enforce.
Postgres holds the data and the job queue. See [docs/architecture.md](docs/architecture.md) for
the design and its decision records (ADRs).

## The PII gate

The rule is that a document whose PII stage hasn't succeeded can't reach a remote model. The code
enforces it, so it doesn't rely on everyone remembering it:

- **Types.** The only path to a model is `LlmGateway`, and it accepts only `RedactedContent`. That
  class has package-private constructors, so only the `pii` module can create one.
- **Build checks.** ArchUnit rules fail the build if the extraction module touches raw text or
  storage keys, or if any other module uses the LLM client. A deliberate violation was added
  once to prove it, and it failed five rules.
- **Layered detection.** Patterns and checksums (phone, email, PAN, Aadhaar, GSTIN), address-block
  layout rules, and a local named-entity model that runs inside the app.
- **Consistent tokens.** The same order number always becomes the same keyed token, so invoices
  can be joined to orders without storing the real number in the clear.
- **Real redaction.** Redacted PDFs are rebuilt from masked page images. A box drawn over live
  text would leave the text in the file. A test extracts and OCRs the rebuilt PDF and looks for
  the original values.

The gate covers the pipeline. It doesn't cover how the evaluation labels were made; see
[the labels](#the-labels-and-the-corpus).

## Results

Final run on 2026-12-27: 20 labelled real invoices, all digital PDFs, read once by
`claude-sonnet-5-5` from redacted text. Targets come from
[the specification, §9](docs/specs.md) and were not changed after seeing the results.

| Metric | Target | Result | Met |
|--------|--------|--------|-----|
| Header field accuracy, digital PDFs | ≥ 95% | 94.5% | No |
| Line-item F1, digital PDFs | ≥ 90% | 95.2% | Yes |
| Header field accuracy, scans and photos | ≥ 85% | not measured | – |
| Straight-through rate (auto-approved and correct) | ≥ 70% | 40% (8 of 20) | No |
| False auto-approval rate | ≤ 2% | 5% (1 of 20) | No |
| Reconciliation match rate | ≥ 95% | 55% (11 of 20) | No |
| PII recall | ≥ 99%, zero leaks | 100% (297 of 297), no leak found | Yes |
| PII precision | ≥ 90% | 93.4% | Yes |
| Average LLM cost per invoice | ≤ ₹1 | ₹3.26 (USD 0.035) | No |
| Processing time, digital PDF, p95 | ≤ 20 s | 16.9 s | Yes |

Rupees at ₹93.00 per dollar, the close on 2026-12-24. Full report:
[eval-reports/m8.4-text-claude-sonnet](eval-reports/m8.4-text-claude-sonnet/report.md).

### Reading the misses

- **Header accuracy.** 21 of 380 fields were wrong, 10 of them in one PDF that holds two invoices:
  the pipeline extracts one invoice per file, and the errors fit it reading the other one. The same
  setup scored 96.6% a day earlier, so the result sits around the target, not safely above it.
- **Straight-through.** 11 of 20 invoices went to review. Four of those were read correctly, so the
  confidence rules are cautious.
- **The one wrong approval.** Its seller address was wrong, and the model gave a subtotal that the
  invoice doesn't print. Rules can't flag an amount that fits the others.
- **Reconciliation.** Eight invoices are lower than their order's total. Multi-item orders and
  credit notes explain some of them; the rest is open.
- **Cost.** The smaller model meets the target but makes far more mistakes (below). Accuracy won,
  and the target stays as a missed one.

### Models and strategies compared

One run each on the same 20 invoices, on 2026-12-26, before the retry fix described under
[What failed](#what-failed-and-what-changed). Details:
[comparison report](eval-reports/m5.7-comparison.md).

| | Sonnet, text | Haiku, text | Sonnet, text and image | Haiku, text and image |
|---|---|---|---|---|
| Header field accuracy | 96.6% | 85.3% | 92.4% | 85.5% |
| Line-item F1 | 1.000 | 0.905 | 0.889 | 0.857 |
| Wrong approvals | 1 | 2 | 0 | 0 |
| Cost per invoice (USD) | 0.0466 | 0.0035 | at least 0.0716 | 0.0049 |

Page images didn't improve Sonnet's accuracy and raised its cost by at least half, so text is the
default. Image-only extraction can't work here, because the order and invoice numbers are masked.

### The labels and the corpus

Read the results with these limits in mind:

- **The 20 labels were drafted by Claude and approved by the owner.** Claude worked from the
  invoices' text layers, outside this pipeline, as a one-off owner decision. The labels are
  therefore not independent of an LLM, and scores for a Claude model may look better than they
  should.
- **The rules were tuned on these same 20 invoices.** That includes the privacy rules and the approval
  checks. 100% PII recall describes known documents; it doesn't promise the same on new ones.
- **20 labels is a small set, read once.** One invoice moves a rate by 5 points, and repeated runs of
  the same setup differ by a few. The specification asks for at least 50 labelled invoices to judge
  PII recall.
- **The corpus has 870 documents but only one pre-GST invoice.** It has nothing from before 2016.
  The results say almost nothing about the VAT and service-tax era.
- **Almost everything is a digital PDF.** The corpus has 869 text PDFs and one scan, so it can't
  support a claim about scans and photos.
- **Four labelled PDFs hold two invoices each.** Their labels cover one of the two.

## Trade-offs

| Decision | Gained | Cost |
|----------|--------|------|
| Rebuild redacted PDFs from masked images ([ADR-05](docs/architecture.md)) | No hidden text can survive | Larger files, and no selectable text |
| Keyed deterministic tokens (ADR-06) | Reconciliation works without real order numbers | The key can't be rotated without re-tokenizing everything |
| Classify documents with rules, not an LLM (ADR-09) | No model sees a document before the PII gate | Less flexible on unusual layouts |
| Java only, with Tesseract for OCR (ADR-10) | One language and one deployable | Gives up Python OCR tools such as PaddleOCR and docTR |
| English name model over a multilingual one (ADR-15) | Better recall on synthetic Indian names, at half the size | Lower precision: 91.3% against 96.6% |
| One job runs a document's whole chain (ADR-23) | No queue wait between stages | Stages can't be spread over separate workers |
| Favour recall in PII detection | Fewer missed names | Some harmless text gets masked |

## What failed, and what changed

- **Privacy looked fine until it was measured.** In the first run on the labelled set the leak check
  stopped 6 of 20 invoices, and a recheck put PII recall at 86.9%. Hiding every copy of a detected
  value and better layout rules raised it to 100%.
- **Many answers were paid for twice.** The model answers "null" for a field an invoice doesn't
  print, and the app rejected that and asked again. Accepting it cut second calls from 5 of 20 to
  none, cost by 25% and p95 time from 30.0 s to 16.9 s.
- **The name model missed names printed in capitals.** Recall on them was 5%. Title-casing
  capitalized words before the model reads them raised it to 89%.
- **The name model was weakest where names matter most.** Right after "Billing Address" and
  similar labels it found only 45–90% of names. Layout rules now handle those blocks.
- **The pipeline was too slow while doing nothing.** Each stage waited in the job queue, and p95
  time to decision in CI reached 25.3 s against a 20 s limit. Running the chain in one job and
  polling more often fixed it.
- **Local storage failed under load.** Redacted pages couldn't be written because the object store
  had run out of volume slots. The performance test found it.
- **The first storage choice disappeared.** MinIO stopped publishing public container images, so
  local storage is SeaweedFS. The app only uses the S3 API, so no code depends on that choice.

Still open:

- **A PDF with several invoices yields only one.** Such files are sent to review when their pages
  show different invoice numbers.
- **The model sometimes fills in an amount the invoice doesn't print.** An empty amount always goes
  to review, but a filled-in one can pass, as in the wrong approval above.
- **A failed extraction loses its cost record.** The record is rolled back with the failed stage,
  so reported cost can be too low.
- **The leak check has a blind spot.** It doesn't cover PIN codes, or any value in the
  irreversible redaction mode, because those are removed without being stored.
- **OCR can break an order number.** If it misreads the hyphens, the pattern rule can miss the
  number.
- **There is no generated API documentation yet.** The endpoints are listed in
  [architecture §8](docs/architecture.md).

## Quality gates

`main` changes only through pull requests that pass one combined check: unit and integration
tests, at least 85% line coverage, static analysis, dependency and container scans, secret and PII
scans, a smoke test of the full stack, and a performance test. Tests use synthetic invoices and a
stubbed model, so CI never calls a real LLM. Details are in [docs/ci.md](docs/ci.md).

## Run it locally

You need JDK 25, Docker, and Tesseract (`brew install tesseract`). Without a configured model, the
pipeline stops after the PII gate and makes no LLM calls.

1. Copy `.env.example` to `.env` and replace every placeholder value.

2. Create the two PII keys once and keep the file. Tokens made with a different key won't match.

   ```bash
   mkdir -p ~/.config/invoice-intel && (umask 077; set -C; scripts/ci/stack-credentials.sh | grep _KEYSET= > ~/.config/invoice-intel/keysets.env)
   ```

3. Load the keys, then start Postgres, storage and the app.

   ```bash
   source ~/.config/invoice-intel/keysets.env && make up run
   ```

4. Open <http://127.0.0.1:8080> and sign in as `admin` with the password from `.env`.

Run the full test suite with `make test`.

## Samples and demo

- [data/samples-redacted/](data/samples-redacted): 20 irreversibly redacted invoices with their
  expected JSON.
- [docs/demo.md](docs/demo.md): upload, review and reconciliation on three of those samples, with a
  script to run it yourself. The model's answers are replayed, so it needs no API key.

![Demo of upload, review and reconciliation](docs/images/demo.gif)

## Documentation

| Document | Contents |
|----------|----------|
| [docs/specs.md](docs/specs.md) | Requirements and targets |
| [docs/architecture.md](docs/architecture.md) | Design, data model and decision records |
| [docs/plan.md](docs/plan.md) | Milestones, open work and the decisions log |
| [docs/journal/m5.6-baseline.md](docs/journal/m5.6-baseline.md) | How the first baseline went: problems, causes and fixes |
| [docs/ci.md](docs/ci.md) | Merge gates and thresholds |
| [docs/deployment.md](docs/deployment.md) | Cloud deployment plan, not active |
