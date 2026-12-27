# Invoice Intel — Architecture

> Status: Draft v0.1 · Last updated: 2026-12-23
>
> This document defines **how** the system is built. Requirements and their IDs
> (`PII-1`, `VAL-5`, …) come from `specs.md`; every design element below points back to them.
> Cloud deployment details live in `deployment.md`.

---

## 1. Design principles

1. **PII safety is enforced by types, not by discipline.** The code that calls remote LLMs
   only accepts objects that the PII module alone can create (§6.4). (PII-1)
2. **Every stage is a durable, idempotent job.** A document can be re-run from any stage
   without side effects. (NFR-5)
3. **Deterministic first, LLM second.** Rules handle what rules can (classification hints,
   PII patterns, arithmetic, GST logic); the LLM handles layout variety.
4. **Everything is measured.** Each LLM call, stage run and validation result is stored
   so the eval harness and dashboards read from the same data. (EXT-4, EVAL-4)
5. **Local and cloud differ only in configuration.** (NFR-10 to NFR-12)
6. **Modular monolith.** One deployable, clear module boundaries checked by tests.
   Microservices would add cost and no value at this scale.

---

## 2. System context

```
                       ┌──────────────────────────── Invoice Intel (one Spring Boot app) ───────────────────────────┐
 Owner (browser) ────► │  REST API + Review UI ──► Pipeline (JobRunr jobs) ──► Postgres                              │
                       │                               │                        ▲                                   │
 Eval CLI ───────────► │                               ├──► Object storage (SeaweedFS / R2)                         │
                       │                               │                                                            │
                       │                               └──► Remote LLM APIs  (redacted content only)  ───────────────┼──► LLM providers
                       └─────────────────────────────────────────────────────────────────────────────────────────────┘
 Amazon.in order-history CSV ──► imported once per export (REC-1)
```

External dependencies: Postgres, an S3-compatible store, one or more LLM providers.
Nothing else.

---

## 3. Technology stack

| Concern | Choice | Notes |
|---------|--------|-------|
| Language / runtime | Java 25 (LTS) | Virtual threads for I/O-bound stages (LLM, storage). |
| Framework | Spring Boot 4.x (4.1.2 chosen in M0.1) | Boot 4 + Java 25 confirmed compatible with the key libraries on 2026-10-28; versions in ADR-01. |
| Build | Gradle, Kotlin DSL, multi-module, version catalog (`gradle/libs.versions.toml`) | Exact versions pinned there, not in this doc. |
| LLM client | Spring AI (`ChatModel`, structured output, multimodal messages); providers `spring-ai-ollama` (local) and `spring-ai-anthropic` (cloud, ADR-18) | Providers configured per profile (EXT-3, NFR-8). |
| File type detection | Apache Tika (core only) | ING-3 |
| PDF text, rendering, rebuilding | Apache PDFBox 3.x | TXT-2, PII-4 |
| OCR | Tess4J (Tesseract + Leptonica native libs) | TXT-1, TXT-2 |
| Image preprocessing | OpenCV Java bindings (`org.openpnp:opencv`) | TXT-3 |
| PII NER | DJL + ONNX Runtime engine + HuggingFace tokenizers, small NER model (distilled BERT class) | PII-2(b) |
| Encryption | Google Tink (AEAD for vault, deterministic MAC for tokens) | PII-3, PII-7 |
| Jobs | JobRunr, Postgres storage | NFR-5 |
| Database | PostgreSQL 16+, Flyway, Spring Data JPA (+ JSONB via Hibernate JSON mapping) | |
| Object storage | AWS SDK v2 S3 client | SeaweedFS S3 gateway locally (ADR-11), R2 in Phase 2 (NFR-11) |
| Web / API | Spring Web MVC, springdoc-openapi, Bean Validation | G6 |
| Review UI | Thymeleaf + HTMX | REV-1 to REV-4 |
| Security | Spring Security, form login, single admin user (v1) | NFR-2 |
| Observability | Micrometer, Actuator, structured JSON logs (Logback), OpenTelemetry optional | NFR-6 |
| CLI | picocli (eval harness) | EVAL-1 |
| Tests | JUnit 5, AssertJ, Testcontainers (Postgres, SeaweedFS), WireMock (LLM stubs), ArchUnit | NFR-9 |
| Quality gates | JaCoCo (≥ 85% merged line coverage), Spotless, SpotBugs + FindSecBugs, CodeQL, Trivy, gitleaks, PIT (nightly) | NFR-13, `ci.md` |
| Performance tests | Gatling (Java DSL) in a `perf` module | NFR-3, NFR-13 |
| Container | Multi-stage `Dockerfile` on Eclipse Temurin + `tesseract-ocr` packages | ADR-07 |
| Local stack | Docker Compose | NFR-7 |

---

## 4. Module structure

```
invoice-intel/
├── settings.gradle.kts
├── gradle/libs.versions.toml
├── buildSrc/   convention plugins: java-conventions (toolchain, tests, JaCoCo, Spotless, SpotBugs, locking), mutation-testing, spring-boot-app
├── common/      domain model, IDs, events, money/date utils, status enums, extraction schema records
├── storage/     BlobStore interface + S3 implementation
├── ingest/      upload handling, hashing, dedupe, Tika type detection
├── text/        PDF text layer, rendering, OpenCV preprocessing, Tess4J OCR, rule-based classifier
├── pii/         detectors, span merger, tokenizer, vault, text/PDF/image redactors, leak checker
├── extract/     LLM gateway, prompts, extraction strategies, cost accounting
├── validate/    rule engine, GST/arithmetic rules, confidence scorer
├── reconcile/   order-history import, matcher, reconciliation report
├── pipeline/    JobRunr job definitions, stage orchestration, state machine
├── app/         Spring Boot main, REST controllers, review UI, security, config profiles
├── eval/        picocli harness, datasets, metrics, report writers
├── perf/        Gatling simulations and thresholds (CI performance gate)
└── docs/
```

Base package: `dev.invoiceintel.<module>`.

### 4.1 Dependency rules (enforced with ArchUnit)

```
common  ◄── everyone
storage ◄── ingest, text, pii, pipeline, app
ingest  ◄── app
text    ◄── pii, pipeline
pii     ◄── extract, pipeline, app (read-only views)
extract ◄── pipeline, eval
validate, reconcile ◄── pipeline, app, eval
pipeline ◄── app, eval
```

- `extract` depends on `pii` **only** for the `RedactedContent` type (§6.4).
- No module except `pii` may read the vault tables or vault key.
- No module except `extract` may create Spring AI clients.
- `app` and `eval` are the only modules with a `main`.
- `perf` has no project dependencies; it talks to the running app over HTTP only.

---

## 5. Pipeline

### 5.1 Document state machine

```
RECEIVED ─► TEXT_READY ─► PII_CLEAN ─► EXTRACTED ─┬─► AUTO_APPROVED ─┐
    │            │             │            │     ├─► NEEDS_REVIEW ──┼─► (REVIEWED) ─► RECONCILED
    └────────────┴─────────────┴────────────┴─────┴─► FAILED         ┘
```

- Each stage is one `stage_run`; a JobRunr job starts the chain at a stage and runs each
  following stage in the same job (ADR-23). The Validate stage (EXTRACTED →) takes the decision branch
  itself: it stores the rule results and the VAL-8 decision and moves the document straight to
  `AUTO_APPROVED` or `NEEDS_REVIEW` (ADR-20). `VALIDATED` stays in the status enum and the
  `document.status` constraint but is never a resting state. A job reads its inputs from Postgres/storage, writes its
  outputs, then advances the status in the same transaction as its outputs.
- Re-running a stage replaces that stage's outputs (keyed by `document_id` + `stage` +
  `run_no`) and invalidates downstream stages.
- `FAILED` always records `stage`, `reason_code` and a PII-free message.
- Reconciliation also runs as a batch job over all documents after an order-history import.

Implementation (M1.4), in `pipeline`:

- `DocumentState` is the status enum of the diagram (declared in pipeline order). `Stage` is the
  per-document chain `TEXT` (RECEIVED → TEXT_READY), `PII` (→ PII_CLEAN), `EXTRACT`
  (→ EXTRACTED), `VALIDATE` (→ AUTO_APPROVED or NEEDS_REVIEW, M4.7); reconciliation is added by
  its task. `Stage.outputs()` lists the states a stage may move to and `Stage.output()` is the
  default (`NEEDS_REVIEW` for `VALIDATE`, so a stage without a decision never auto-approves);
  `StageHandler.advance` returns the chosen state (by default it calls `run` and returns
  `output()`), and `PipelineService` rejects a state outside `outputs()` as an unexpected error. The leak check runs inside `EXTRACT`.
- A stage is a `StageHandler` bean. Every handler bean joins the chain; a stage with no handler
  ends it, so a document stops in the last state that has one. Since M1.10 the Text handler is
  `TextStageHandler` (§6.2) and since M2.10b the PII handler is `PiiStageHandler` (§6.3), so
  documents stopped in `PII_CLEAN`. Since M3.8 the Extract handler is `ExtractStageHandler`
  (§6.5), on only when `invoice-intel.llm.extraction.model` is set, so documents stop in
  `EXTRACTED` (or in `PII_CLEAN` with no model configured). Since M4.7 the Validate handler is
  `ValidateStageHandler` (§6.6), always on, so documents with an extraction end in
  `AUTO_APPROVED` or `NEEDS_REVIEW`; `PlaceholderStageHandler` remains for tests of stages not
  built yet.
- `PipelineService.start` enqueues a `StageJob` (JobRunr `JobRequest` holding the document ID and
  stage only, since JobRunr stores it as JSON and shows it on its dashboard; PII-8).
  `StageJobHandler` runs it in three transactions, each first locking the document row
  (`FOR NO KEY UPDATE`, so stage outputs' foreign keys don't wait on it): (1) if the document is
  in the stage's input state and no run of the stage is `RUNNING`, insert the next `stage_run`
  as `RUNNING`, otherwise skip; (2) call the handler, then mark the run `SUCCEEDED` and move the
  document to the output state, and after commit run the next stage (if it has a handler) the
  same way in the same job (ADR-23, M4.12); (3) on an exception,
  mark the run `FAILED` and the document `FAILED` with `failed_stage` and `failure_code`
  (`StageFailedException.code()`, or `UNEXPECTED_ERROR`; only the exception type is logged).
  Stage failures aren't retried by JobRunr; JobRunr's retries only cover exceptions outside the
  handler, such as a lost database connection.
- `PipelineService.reprocess(id, fromStage)` (NFR-5): allowed once the document has reached the
  stage's input state (for a `FAILED` document, the input state of the stage that failed) and the
  stage has a handler. In one transaction it marks the runs of that stage and every later stage
  `SUPERSEDED`, moves the document to the stage's input state and clears any failure; then it
  enqueues the stage. A run that finishes after being superseded rolls back its outputs. The
  HTTP endpoint is `POST /api/documents/{id}/reprocess?fromStage=` (§8, M4.8).
- The upload controller starts the pipeline for new (non-duplicate) documents. Ingest can't call
  the pipeline itself (§4.1). If enqueueing fails after the upload, the document stays in
  `RECEIVED` until it is reprocessed from `TEXT`.

### 5.2 Stage summary

| Stage | Module | Input | Output | Spec |
|-------|--------|-------|--------|------|
| Ingest | ingest | uploaded bytes | `document`, raw blob | ING-1..4 |
| Text | text | raw blob | `text_layer` (words + boxes per page), page images, `document_class` hint | TXT-1..4 |
| PII | pii | text layer, page images | `pii_span` rows, vault entries, `RedactedContent` (text + images), redacted PDF | PII-1..5, PII-7 |
| Extract | extract | `RedactedContent` | `extraction` + `llm_call` rows | EXT-1..5 |
| Leak check | pii | extraction output | pass/fail | PII-6 |
| Validate | validate | extraction | `validation_result` rows, `decision`; document → `AUTO_APPROVED`/`NEEDS_REVIEW` | VAL-1..8 |
| Reconcile | reconcile | extraction + order history | `reconciliation_match` | REC-1..4 |

Concurrency: one JobRunr worker pool; LLM-bound jobs run on virtual threads with a
per-provider rate limiter (semaphore sized from config). The server polls for enqueued jobs
every 5 s (`jobrunr.background-job-server.poll-interval-in-seconds`, JobRunr's minimum for SQL
storage; M4.12), which bounds the wait before a new document's Text stage starts.

---

## 6. Component design

### 6.1 Ingest (`ingest`)

- `POST /api/documents` accepts multipart files (one or many).
- SHA-256 of the bytes is the dedupe key (ING-2); a unique index on `document.sha256`
  makes concurrent duplicate uploads safe.
- Tika detects the MIME type from content (ING-3). Allowed: `application/pdf`,
  `image/jpeg`, `image/png`. Others are rejected with `415`.
- Raw bytes go to the **raw** bucket under `raw/{documentId}/original.{ext}` (ING-4).
- Creates the `document` row in `RECEIVED` and enqueues the Text job.
- Wiring (M1.3, owner decision 2026-10-28): `DocumentController` in `app` takes the multipart
  parts named `files` and calls `dev.invoiceintel.ingest.IngestService`, which has no web code.
  Types are checked for every file before anything is stored, so one unsupported file rejects
  the whole batch (`415` problem detail with `fileIndex` and `detectedType`). The response is
  a JSON array of `{id, duplicate}` in request order; `duplicate: true` means the bytes were
  uploaded before (ING-2). The original is stored first, then `document` and its ORIGINAL
  `blob_ref` row are inserted in one statement (`ON CONFLICT (sha256) DO NOTHING`); losing a
  concurrent race deletes the new blob and returns the winner's ID. Multipart limits: 20 MB
  per file, 100 MB per request (`413` above). M1.3 stops at `RECEIVED`; M1.4 adds the enqueue
  hook (no-op chain, done: `DocumentController` calls `PipelineService.start` for each new
  document, §5.1) and M1.10 wires the real Text job.
- Persistence uses Spring's `JdbcClient` until a module needs JPA entities.
- `GET /api/documents?status=` returns the newest 100 documents as `{id, status}`, optionally
  filtered by status (UC1; paging comes with the review UI). The Gatling simulation calls it.
- `GET /api/documents/{id}` returns `{id, status}` from `IngestService.find` (M1.3, so the smoke
  test can poll it); unknown IDs get a `404` problem detail. UC2's decision and extraction
  fields are added when those stages exist.
- `SPRING_ENDPOINT` (FindSecBugs inventory marker, not a defect) is suppressed per controller
  with `@SuppressFBWarnings` and a justification (owner decision 2026-10-28).

### 6.2 Text (`text`)

**Digital PDFs:** PDFBox `PDFTextStripper` subclass collects `TextPosition`s and groups them
into words with bounding boxes. A page counts as "has text layer" if it yields more than a
minimum number of non-whitespace characters (configurable) (TXT-1).

**Scanned PDFs and images:**
1. Render each PDF page at 300 DPI with PDFBox (images used as-is).
2. OpenCV: grayscale → deskew (min-area-rect angle) → adaptive threshold → light denoise (TXT-3).
3. Tess4J with `eng` (+ `hin` optional) returns words with boxes and confidences (TXT-2).

**Common output** (`TextLayer`, stored as JSONB):
```
pages[]: { pageNo, width, height, source: PDF_TEXT|OCR,
           words[]: { text, x, y, w, h, confidence } }
```
Implementation (M1.5): `TextLayer`, `TextPage`, `Word` and `TextSource` are records/enums in
`dev.invoiceintel.text`. `pageNo` is 1-based; boxes are top-left `x`, `y` plus `w`, `h` in the
page's unit, which for `PDF_TEXT` is PDF points (1/72 in) from the top left of the crop box
(OCR pages use rendered-image pixels, M1.8). PDF words have `confidence` 1. `PdfTextExtractor`
groups PDFBox `TextPosition`s (sorted by position) into words at whitespace and text-run ends;
`hasTextLayer(page)` is true from `minTextChars` non-whitespace characters on (default 20;
`invoice-intel.text.min-text-chars` since M1.10). Unreadable PDFs raise
`TextExtractionException` with a content-free message.

Page images (PNG) are stored under `raw/{documentId}/pages/{n}.png` for the vision
strategy and review UI. They contain PII and live in the raw bucket only.
Implementation (M1.6): `PageRenderer` renders each PDF page with PDFBox at the configured DPI
(default 300, `invoice-intel.text.dpi`) as RGB and encodes it to PNG, one page at a time: each
PNG goes to a callback before the next page is rendered, so one page bitmap is on the heap per
call (§10.1). `PageImageStore` writes each PNG to the raw bucket, then upserts its `PAGE_IMAGE`
`blob_ref` row (`ON CONFLICT (bucket, key)`), so re-running keeps one row per page. Concurrent render/OCR work is capped by `max-concurrent-page-jobs` in the Text job (M1.10).
Implementation (M1.7): `ImagePreprocessor.preprocess` (OpenCV via `org.openpnp:opencv` 4.9.0-0,
native library loaded once by `OpenCvLoader`) decodes the image as grayscale, deskews it, applies a
Gaussian adaptive threshold (block 31, offset 15) and a 3×3 median denoise, and returns a
`PreprocessedImage` (binarized PNG + corrected skew). The skew is the median long-side angle of the
minimum-area rectangles around text lines (Otsu ink mask, words merged into lines by a horizontal
dilation 1/40 of the page wide; blobs count from 1/10 of the page width and a 5:1 aspect). One
rectangle around all ink was off by about 1° on ragged invoice layouts. Skews over 15° are treated
as layout and left alone. Undecodable images raise `TextExtractionException`.
Implementation (M1.8): `TesseractOcr.ocr(pageNo, image)` runs Tess4J 5.20.0 (system Tesseract
through JNA) at word level and returns a `TextPage` with `source: OCR`, the image size and pixel
boxes, and confidences scaled to 0–1. It creates a `Tesseract` instance per call because instances
aren't thread-safe. Languages join with `+` (`invoice-intel.text.ocr-languages`). The tessdata
folder is a constructor argument, set from `invoice-intel.text.tessdata-path` (M1.10). Tests point JNA at `/opt/homebrew/lib` when it exists.

**Classification (TXT-4)** is rule-based at this stage, because no LLM may see the
document before PII removal: keyword and pattern scoring ("Tax Invoice", "Credit Note",
"Bill of Supply", GSTIN present, invoice date vs 2017-07-01). The extraction LLM later
returns its own `documentClass`; a mismatch lowers confidence.
Implementation (M1.9): `DocumentClass` (specs §4.1) is an enum in `common`, because `text`,
`extract` and `validate` all need it and only `common` is visible to all of them (§4.1).
`DocumentClassifier.classify(TextLayer)` joins all words, upper-cases them and scores each class:
`TAX_INVOICE` from "Tax Invoice" (3), a GSTIN-shaped token (2), CGST/SGST/UTGST/IGST (1) and a
document date on or after 2017-07-01 (1), minus 4 for a date before it; `CREDIT_NOTE` from
"Credit Note" (4) and "Original Invoice" (1); `BILL_OF_SUPPLY` from "Bill of Supply" (4);
`PRE_GST_INVOICE`, only when "Invoice" appears, from a date before 2017-07-01 (3), VAT/CST/TIN
without GST markers (2) and "Retail Invoice" (1). The document date is the one labelled
"Invoice Date" (`yyyy-MM-dd`, `dd.MM.yyyy`, `dd/MM/yyyy`, `dd-MM-yyyy`, `dd Mon yyyy`), else the
latest date in the text. The highest score of at least 3 wins (ties: credit note, bill of supply,
pre-GST, tax invoice); otherwise `OTHER`. Phrases match with any spacing so OCR'd text classifies
the same; tests cover every fixture type through both the PDF text layer and OCR.

**Text job (M1.10).** `TextStageHandler` (`pipeline`, the `TEXT` stage of §5.1) reads the
document's MIME type and `ORIGINAL` `blob_ref`, loads the original from the raw bucket and calls
`DocumentTextService` (`text`):
- PDF: the text layer comes from `PdfTextExtractor`; every page is rendered and stored as a page
  image, and a page without a text layer (`min-text-chars`) is preprocessed (TXT-3) and OCR'd
  while its PNG is still in hand, replacing that page with the OCR page.
- JPEG/PNG: the image is re-encoded as PNG (which also drops embedded metadata such as EXIF),
  stored as page 1 and OCR'd.
- OCR boxes are in pixels of the preprocessed (deskewed, binarized) image, not of the stored page
  image; they differ only by the corrected skew.
- At most `max-concurrent-page-jobs` documents render or OCR at once (a fair semaphore, §10.1).
  OpenCV's native library loads on the first OCR page, so start-up and digital PDFs don't need it.

The handler then inserts the `text_layer` row for the run (`TextLayerStore`, `TextLayer` as
JSONB via Jackson), classifies the layer and sets `document.document_class`. All of it runs in
the stage transaction (§5.1), so a failed run, or one superseded while running, leaves no outputs. Failure codes:
`ORIGINAL_MISSING` (no `ORIGINAL` row or object) and `TEXT_EXTRACTION_FAILED` (unreadable PDF or
image, or OCR error). The module boundary (§4.1) keeps `text` types out of `app`:
`PipelineConfiguration` passes plain settings (`TextStageHandler.Settings`).

### 6.3 PII (`pii`)

#### Detection (PII-2)

```java
public interface PiiDetector {
    List<PiiSpan> detect(TextLayer layer, DocumentContext ctx);
}
```

| Layer | Detector | Finds |
|-------|----------|-------|
| a. Rules | `RegexDetector` set + checksum validators | phone, email, PAN, Aadhaar (Verhoeff), GSTIN (mod-36 checksum), PIN code, order/invoice numbers |
| a. Layout | `AddressBlockDetector` | Lines following anchors such as "Billing Address", "Shipping Address", "Ship To", until the next known label or a vertical gap. Name = first line; state = matched against a list of Indian states/UTs. |
| b. NER | `NerDetector` (DJL + ONNX) | person names and locations missed by rules |
| c. Local LLM | `LocalLlmDetector` | optional, **off by default**; only allowed with a local endpoint |

Seller-side values (seller name, seller GSTIN/PAN/address) are excluded by position: the
"Sold By" block and its GSTIN/PAN lines are tagged as seller data before detection runs.

Implementation (M2.3): text-layer order interleaves the lines of side-by-side columns (seller |
buyer), so both blocks are found from word boxes. `pii.internal.PageLayout` groups a page's words
into rows (vertical centres within 0.5 word heights) and splits rows into fragments at horizontal
gaps wider than 2 heights. A block is the anchor's fragment plus the following fragments whose
left edge is within 3 heights of the anchor's (for buyer blocks the left or the right edge,
because marketplaces print the buyer's address right-aligned; a seller block uses the left edge
only, because a buyer line taken for seller data would stay readable), up to a fragment starting with a known label or a
vertical gap above 1.8 heights. Labels match case-insensitively, ignoring spaces and punctuation
between letters ("BILL ING ADDR ESS"), and must end at a word boundary ("PAN" doesn't match
"Pankaj"). `SellerBlockTagger` tags "Sold By"/"Seller"/"Supplier"/"Ship From"/"Ships From" blocks, bridging a gap before
seller ID lines (PAN, GST, GSTIN, VAT, TIN, CIN, FSSAI). A block without a label counts too (ADR-44) if it
stands left of a buyer heading, on its row, and its first line is a company name (Ltd, Limited, LLP),
under the same conditions as the parts below. It also tags (ADR-39) the centred company footer that starts
with "Regd Office"/"Registered Office" (lines centred on it, gaps up to 2.4 heights, bridging a
gap of up to 5 heights before Telephone, Phone, Contact, Fax, Email or Website), and a "For ..." line whose next
line in the column, at most 12 heights below, is "Authorized Signatory". A footer, signature line or
"Ship From" block that holds the buyer's name (one shared word is enough), phone, email, or a
street part, building or locality from a buyer block (`BuyerDetails`, matched as in the leak check)
isn't tagged, and none of these is tagged in a document where any buyer heading with text below it shows no sure name:
labels ("Customer:", "Attn"), tax ID lines, addresses and bare initials ("R K") are not sure names. The footer and the
"For ..." line must also name the "Sold By" seller or a company (Limited, Ltd, LLP) on their first
line, and lines of a "Ship From" or unlabelled block with a phone number or email are never tagged. A "Sold By" block ends at
a line with the buyer's name (two shared words, or the whole line up to a comma or number for initials), phone, email or
numbered street part. `DocumentContext.of(documentId, layer)`
stores the result as `sellerRanges` (`TextRange`: page and `[start, end)` of `PageText`), and
`DocumentContext.isSellerData(span)` is true when a span lies wholly inside one range. `SpanMerger`
cuts a `PERSON` or `ADDRESS` span that runs from seller data into other text, so only the rest is
hidden (ADR-39); spans of other types that cross the edge stay whole, for recall. Filtering of seller spans from all detectors happens
in `SpanMerger` (M2.4) or the PII stage, not in each detector; `AddressBlockDetector` also drops
its own seller spans. `AddressBlockDetector` anchors: "Billing Address", "Shipping Address",
"Delivery Address", "Ship To", "Bill To", "Deliver To", "Issued To"; a block ends at section labels (Order,
Invoice, Credit/Debit Note, Place of Supply/Delivery, State/UT Code, Amount, Total), any anchor or
an ID label (a buyer GSTIN/PAN is left to the checksum and regex rules). Text after the anchor on
its line counts as the first line. The first line is `PERSON` (`address-block:name`); lines
labelled Phone/Mobile/Ph/Tel/Contact or Email/Mail type the value after the label as `PHONE`/
`EMAIL` instead of `ADDRESS`; other words are `ADDRESS` (`address-block:street`, city included),
except six-digit or 3+3-digit numbers (`PIN_CODE`, `address-block:pin`) and words wholly covered
by a state/UT name, which are kept (specs §6.1), and the country ("IN", "India") at the end of a
line, which is kept too (ADR-38). A line that is only a buyer name found in such a block starts
another block, on any page: some invoices repeat the address without a heading (ADR-38). The "State/UT Code" line is not PII. Adjacent
words of one type form one span, so spans never run across another column's text.

`SpanMerger` unions overlapping spans, keeps the most specific type, and expands spans to
whole words. Bias is toward recall (spec §6.3).

`CopyFinder` (ADR-36) then hides every copy of a found value. A detector may find the buyer's name
in the address block and miss it in a greeting, so each value outside seller data is searched on
all pages with the leak check's matching, and every uncovered copy becomes a span of the same type
with detector `copy`. Copies are searched for too, until nothing new turns up. Left readable:
copies wholly inside seller data (spec §6.1), values that are a state name (kept, §6.1) or the country (ADR-38), and
values of one character or of fewer than 6 digits, because hiding every "2" would destroy
quantities and amounts.

Implementation (M2.4): `SpanMerger.merge(layer, spans)` returns, per page in page order,
sorted non-overlapping spans on whole words; a span on a page not in the layer or ending beyond
the page text is an `IllegalArgumentException` (page number only in the message). It works on
words: every word any span touches is covered (a partial word counts as the whole word, a span
over only a space covers nothing), and takes the most specific type among the spans covering it,
by `SpanMerger.PRIORITY`: GSTIN > AADHAAR > PAN > ORDER_NUMBER > INVOICE_NUMBER > EMAIL > PHONE >
PIN_CODE > PERSON > ADDRESS (checksummed identifiers before format-only ones, so a PAN inside a
GSTIN is the GSTIN; identifiers and contact details before the generic name and address text
around them). Consecutive covered words join into one span when they have the same type and one
input span covers both, so the space between words is inside a span only when both sides are.
Overlap is therefore a union of coverage, not of types: a phone or PIN inside an address block
stays its own `PHONE`/`PIN_CODE` span and the address text on either side stays `ADDRESS`, so
each entity gets its own type's token (spec §6.1); spans that only sit next to each other are
not joined. A merged span's `detector` is the sorted distinct rule names of the same-type input
spans in it, joined by `+` (e.g. `regex:landline+regex:mobile`), still value-free.

Implementation (M2.1): `PiiDetector`, `PiiSpan`, `PiiType`, `PageText` and `DocumentContext`
are in `dev.invoiceintel.pii`. `PageText` is a page's words joined by single spaces in
text-layer order; a `PiiSpan` is `pageNo`, character `[start, end)` in that text, `type` and
`detector` (rule name), with no value, so it is safe to store as a `pii_span` row and log.
`PageText.wordsIn(start, end)` maps a span back to words and boxes for redaction.
`DocumentContext` holds the `DocumentId` for now; seller-block tagging (M2.3) extends it.
`RegexDetector` runs one rule per pattern (`regex:email`, `regex:mobile`, `regex:landline`,
`regex:pin-*`, `regex:pan`, `regex:order-*`, `regex:invoice-label`); spans of different rules
may overlap or repeat until `SpanMerger` (M2.4). Rules worth knowing:
- Phones: mobiles with optional `+91`/`91`/`0` and a 5+5 split; landlines `0` or `+91`, then a
  2-4 digit STD code, ten digits in all.
- PIN codes need context, because a bare six-digit number is as likely an HSN code: a PIN label,
  a state/UT name before it (`IndianStates`, longest name first), the PIN after such a PIN (the
  buyer column of a two-column seller | buyer layout), or `City-PIN`. PINs inside the buyer
  address block without such context are left to `AddressBlockDetector` (M2.3).
- PAN: ten characters, fourth letter a holder type; inside a GSTIN it isn't matched (GSTIN and
  Aadhaar need checksums, M2.2).
- Order numbers: the marketplace `NNN-NNNNNNN-NNNNNNN` form, or any code with a digit after an
  "Order Number/No/ID/#" label. Invoice numbers: a code with a digit after an "Invoice",
  "Credit Note", "Debit Note" or "Bill" number label, or (credit notes) a code with a letter and a
  digit after the marketplace order number (a space or "/" between them) under an "Original
  Invoice" heading
  (`regex:original-invoice`).
- Seller values (seller PAN, seller PIN, a pre-GST seller TIN that looks like a landline) are
  found too; seller-block tagging (M2.3) removes them. Patterns avoid nested quantifiers (ReDoS).

Implementation (M2.2): the check-digit algorithms live in `common` (`dev.invoiceintel.common.checksum`)
because both `pii` and `validate` (VAL-4) need them and `validate` may depend only on `common`
(§4.1): `Verhoeff` (Aadhaar's last digit; catches every single-digit error and adjacent
transposition) and `GstinChecksum` (GSTIN layout plus the mod-36 check character, base-36 values
weighted 1/2 alternately and folded as `p / 36 + p % 36`). `ChecksumDetector` in `pii` runs
beside `RegexDetector` with three rules: `checksum:gstin` (state code + PAN + entity + `Z` +
check, reported only if the check passes), `checksum:aadhaar` (twelve digits starting 2-9,
optionally 4-4-4 with spaces or hyphens, reported only if Verhoeff passes) and
`regex:gstin-label`: the first 15-character code with a digit within 30 characters after a
`GST`/`GSTIN` label (no digits in between) is reported even when its checksum or layout fails,
because that is most likely an OCR-damaged GSTIN (recall bias). Checksum-failing GSTIN- or
Aadhaar-shaped values without a label are not reported (an HSN, amount or document number is
the likelier reading). Test fixtures build checksum-valid fake values with `FakeIds.gstin` and
`FakeIds.aadhaar`, which use these classes.

Implementation (M2.8): `NerDetector` (`ner:<model>`, e.g. `ner:distilbert-conll03`) runs a
DistilBERT token-classification model (ADR-15) with DJL's ONNX Runtime engine and HuggingFace
tokenizer. Each page's `PageText` is tokenized once (no truncation) and classified in windows of
256 tokens overlapping by 64, so pages longer than the model's 512-token limit are covered; every
token takes the prediction of the window where it is farthest from an edge. A word is typed when
any of its tokens has B- plus I- probability ≥ 0.5 for an entity (threshold configurable, recall
bias): `PER` → `PERSON` (wins ties), `LOC` → `ADDRESS` (city and street names the address-block
rules miss; seller and product mentions are dropped later by seller-range filtering or cost some
precision), `ORG`/`MISC` → nothing. Words wholly covered by an `IndianStates` name are never
reported (specs §6.1). Consecutive words of one type form one span over whole words; no text is
logged (PII-8). Before tokenizing, words written all in capitals are title-cased in place (offsets
unchanged), because the cased model misses names printed in capitals: on the benchmark this
raised upper-case name recall from 5% to 89%. The model directory comes from the build's pinned,
SHA-256-verified Hugging Face download (`./gradlew :pii:downloadNerModel`, cached in
`~/.cache/invoice-intel/models/<repo>/<sha>/`, override with `-PmodelCacheDir` or
`INVOICE_INTEL_MODEL_CACHE`); `NerDetector.load` sets DJL offline mode (`ai.djl.offline=true`),
which also disables DJL's EC2 telemetry, and the ONNX Runtime and tokenizers natives
(osx-aarch64, linux-x86_64) come from the Maven jars. Inference takes ~2 ms per short snippet and
~100 ms per 400-word page on an Apple M-series CPU. `NerBenchmarkTest` measures PERSON recall and
precision on synthetic Indian names (`SyntheticNerSamples`: 300 names in 15 invoice contexts, a
quarter in capitals, plus 30 negatives); the default test run guards the chosen model's numbers,
`./gradlew :pii:nerBenchmark` compares both candidates (report in
`pii/build/reports/ner-benchmark/`). NER is not yet wired into the PII stage (M2.10).

Implementation (M2.9): `PiiSettings` holds the `RedactionMode` and one switch per layer: `rules`
(`RegexDetector` + `ChecksumDetector`), `addressBlock` (`AddressBlockDetector`), `ner` (model
directory and threshold) and `localLlm` (endpoint). Each layer can be off on its own for
evaluation (PII-2), but at least one of rules, address block and NER must stay on, so a config
mistake can't turn the PII stage into a pass-through; a NER layer that is on needs a model
directory. `PiiDetectors.create(settings)` builds the enabled detectors in layer order, runs
them all on a document (`detect`, spans unmerged) and closes the NER model. `LocalLlmDetector`
is a stub (`detect` returns no spans, no connection is opened), off by default; its endpoint must
be an http(s) URL on a literal loopback host (`localhost`, `127.x.x.x`, `[::1]`, no DNS lookup),
checked when the layer is on. The app binds `invoice-intel.pii.*` (§10) and builds the settings
with `InvoiceIntelProperties.Pii.toSettings()`.

#### Tokens and vault (PII-3, PII-7)

- **Token generation:** `token = TYPE + "_" + base32(HMAC-SHA256(tokenKey, normalized(value)))[0..8]`.
  `TYPE` is the `PiiType` name, except `ID` for PAN and Aadhaar (spec §6.1; owner decision 2026-10-28).
  The same real value always gives the same token across all documents, which keeps order
  numbers joinable for reconciliation without storing them in clear text.
  `TokenGenerator` (M2.5): `normalized` collapses whitespace runs to one space, trims and
  upper-cases ASCII letters; Unicode case mapping and NFKC are left out (FindSecBugs
  `IMPROPER_UNICODE`, and the identifiers that must join are ASCII). base32 is RFC 4648, so the
  8 characters are the first 40 bits of the MAC.
- **Vault:** `pii_vault(token, type, ciphertext)`; `ciphertext` = Tink AEAD with
  associated data = token. Keys come from `VAULT_KEYSET` (env/secret), never from the DB.
  `PiiVault.seal/open` (M2.5) produce and open `VaultEntry` records; a ciphertext moved to
  another token, tampered with or written under another key fails to open.
- **Keys (PII-7):** `PiiKeys` builds both from Tink JSON keysets in environment variables:
  `TOKEN_KEYSET` (HMAC-SHA256 with no output prefix, Tinkey template
  `HMAC_SHA256_256BITTAG_RAW`; any other primary key is rejected, because a Tink-prefixed tag
  starts with the constant key ID and would give every value the same token) and
  `VAULT_KEYSET` (AEAD, e.g. `AES256_GCM`). Error messages name the variable only and don't
  chain Tink's exceptions. Rotating `TOKEN_KEYSET` changes every token, so it is not rotated
  once tokens are stored. Tink 1.24.0 (Maven Central, checked 2026-10-28).
- **Start-up wiring (M2.10a, ADR-16):** `app`'s `PiiConfiguration` builds `PiiSettings`
  (`Pii.toSettings()`), `PiiDetectors` (loads the NER model when that layer is on),
  `TokenGenerator` and `PiiVault` as beans at start-up, so a bad `invoice-intel.pii.*` setup,
  a missing model directory or a missing keyset stops the app before it takes a document.
  Keysets come from the process environment; a `PiiKeyEnvironment` bean replaces it in tests,
  which build throwaway keysets in-process with Tink. CI's compose stack gets throwaway keysets
  from `scripts/ci/stack-credentials.sh` (built with `openssl rand` from the key protos' fixed
  layout, new every run, never stored).
- **Order-history import** passes order numbers through the same tokenizer, so
  reconciliation joins on tokens.
- Redact mode: same spans, but replaced by fixed `[REDACTED:TYPE]` text and no vault entry,
  except order and invoice numbers, which keep their consistent token in both modes (spec §6.1,
  reconciliation joins on it) and still get no vault entry (owner decision 2026-10-28, M2.6).

#### Redaction outputs

| Output | Method | Spec |
|--------|--------|------|
| Redacted text | Rebuild page text from words, substituting tokens for spans. Word boxes are kept so evidence still maps to positions. | PII-1 |
| Redacted page images | Fill span boxes (padded) with solid rectangles on the page PNGs. | PII-5 |
| Redacted PDF | Build a **new** PDF from the redacted page images. The original content stream is not reused, so no hidden text survives. Text layer is dropped by design. | PII-4 |

The rebuilt image-only PDF is the simplest way to *guarantee* PII-4. Selective removal of
text operators from the original content stream is a possible later improvement (ADR-05).

Implementation (M2.7): `ImageRedactor.redact(textResult, layer, pageImages)` masks the words of
`TextRedactor.Result.spans()` (seller spans already dropped) on each page image and returns the
same `RedactedContent` with a masked PNG per page (`Page.image()`); `mask(page, spans, image)`
does one page. Word boxes are scaled from the page's unit (PDF points or OCR pixels) to the
image's pixels, every word a span touches is masked whole, and each box is padded by 0.4 word
heights above and below (PDF boxes end at the baseline, so descenders stick out) and 0.15 word
heights left and right, at least 2 px. Masks are solid black on an RGB copy of the image. The
image must be the one the word boxes were measured on: for OCR pages that is the preprocessed
(deskewed) image, not the stored `PAGE_IMAGE`. `RedactedPdf(dpi).build(content)` writes a new
PDFBox document with one page per masked image (page size = pixels × 72 / dpi) and nothing else,
so it has no text layer, fonts, annotations or metadata of the original. `RedactionProofTest`
runs detectors → merge → text and image redaction → rebuilt PDF on synthetic invoices, then
re-extracts the PDF (no words) and OCRs it (no fixture PII value, while totals and seller PAN are
still read). Storing the redacted pages and PDF (`REDACTED_PAGE`, `REDACTED_PDF`) is part of the
PII stage (M2.10b, below).

Implementation (M2.10b, ADR-17): `pipeline`'s `PiiStageHandler` runs the stage in the stage
transaction: latest text layer (`TEXT_LAYER_MISSING` without one) → `DocumentContext.of` →
`PiiDetectors.detect` → `SpanMerger` → `CopyFinder` → `TextRedactor` (mode from `invoice-intel.pii.mode`) →
`ImageRedactor` → `RedactedPdf` (page size from `invoice-intel.text.dpi`) → `pii`'s
`RedactionStore.save`. Page images: PDF-text pages are masked on their stored `PAGE_IMAGE`; OCR
pages (scans and photos) on `ImagePreprocessor.preprocess` re-run on the stored `PAGE_IMAGE`, which
is deterministic and gives the deskewed image the Text stage OCR'd, so no preprocessed image is
stored. A page without a stored image fails with `PAGE_IMAGE_MISSING`; spans that don't fit the
layer or an unreadable image with `REDACTION_FAILED`. `RedactionStore` (the only code that touches
`pii_span`, `pii_vault` and the redacted `blob_ref` rows; `pii` depends on `spring-jdbc` and
`storage` for it) writes one `pii_span` row per kept span with `TextRedactor.Result.replacements()`
as `token` (the token, or the `[REDACTED:TYPE]` marker in redact mode and for PIN codes) and the
union box of the span's words as `bbox`; inserts the vault entries with
`ON CONFLICT (token) DO NOTHING`; and puts the masked pages and PDF under the §9.1 keys before
upserting their `REDACTED_PAGE`/`REDACTED_PDF` rows. A failed run rolls every row back, so the
document is `FAILED` with no spans, vault entries or redacted rows and no later stage runs; blobs
written before the failure stay under their keys and are replaced by the next successful run, as
with the Text stage's page images. There is no table for the redacted text: `extract` (M3.8) gets
`RedactedContent` from a `pii` loader that rebuilds it from the text layer, `pii_span` rows and
the redacted pages.

Implementation (M2.6): `TextRedactor(tokens, vault).redact(layer, mergedSpans, ctx, mode)`
returns `TextRedactor.Result(content, spans, vaultEntries)`; nothing is persisted (the PII stage,
M2.10, stores `pii_span` rows and vault entries). `RedactionMode` is `PSEUDONYMIZE` or `REDACT`
(config in M2.9). Spans that are wholly seller data (`DocumentContext.isSellerData`) are dropped
first and left out of `spans`. A span's value is its words joined by single spaces; in
pseudonymize mode it becomes the `TokenGenerator` token and gets one `VaultEntry` per distinct
token per document. In redact mode spans become `[REDACTED:TYPE]` with no vault entries, except
`ORDER_NUMBER` and `INVOICE_NUMBER`, which keep their token in both modes because spec §6.1
requires a consistent token for them (still no vault entry, so irreversible). `PIN_CODE` is
"Removed" in both modes: `[REDACTED:PIN_CODE]`, no vault entry. Each span's words become one
replacement word per line (words whose vertical centres are within 0.5 word heights), with the
union box of that line's words and their lowest confidence; a span over two lines therefore gives
the same token twice, and a box never spans another column's text between lines. Other words keep
text and box exactly. Spans touching the same word are rejected (`SpanMerger` output expected);
a span touching part of a word replaces the whole word. Exceptions carry page numbers only.

#### Leak check (PII-6)

After extraction, `LeakChecker` decrypts the vault values for that document in memory and
searches the LLM's raw response (normalized: case, whitespace, digits-only variants). Any hit
→ document `FAILED` with `reason_code = PII_LEAK`, response discarded, alert metric incremented.

Implementation (M3.7): `pii`'s `LeakChecker.check(documentId, piiRunNo, response)` loads the document's
vault entries (`pii_vault` rows whose token is in any `pii_span` row of the document, over all
its PII runs, so re-runs widen rather than narrow the check), opens them with `PiiVault` and
returns `LeakCheckResult` (the leaked `PiiType`s only). Response and values are compared in a
canonical form: ASCII lower case, every run of non-letters/digits as one space (no Unicode
case mapping or NFKC, as in `TokenGenerator`: FindSecBugs `IMPROPER_UNICODE`, owner decision
open). A value
matches on whole words; a multi-word value also matches with its spaces removed; a value with at
least 6 digits also matches inside a run of digits that only spaces or punctuation separate
(`+91 98765-43210`). Decrypted values stay in local variables and are never logged, returned or
put in an exception; an entry that doesn't decrypt throws (fail closed). On a leak the
`LeakChecker.Listener` is called with the document ID and types; `app` (`LeakAlert`)
increments the `invoice.pii.leak` counter (§12) and logs an error with `documentId` (from the MDC) and
`piiTypes` only. The caller (`ExtractStageHandler`, M3.8) checks the raw text of every model
response, the repair retry and invalid answers included, and throws `StageFailedException(PII_LEAK)`, so
the document becomes `FAILED` in `EXTRACT` with `failure_code = PII_LEAK` and nothing of the
response is stored. Values without a vault entry (PIN codes, redact mode) are not yet checked
(plan.md Follow-ups).

Seller data is not PII (spec §6.1), but a buyer can share a city with the seller. A `PERSON` or
`ADDRESS` value is therefore not a leak when the same words are readable, word for word, in the
seller data of the redacted text the model was sent (PII run `piiRunNo`). Every other type always
counts, as does a value readable only outside seller data (ADR-36, owner decision 2026-12-23).

### 6.4 The PII gate (type-level enforcement of PII-1)

```java
// in module pii
public final class RedactedContent {
    private final DocumentId documentId;
    private final String text;
    private final List<PageImage> pageImages;
    RedactedContent(...) { ... }          // package-private: only pii can construct
}

// in module extract
public interface LlmGateway {
    <T> LlmResult<T> extract(RedactedContent content, ExtractionRequest<T> request);
}
```

- `LlmGateway` is the only path to a remote model. It has no overload that takes a
  `String`, `byte[]` or `TextLayer`.
- An ArchUnit test fails the build if any class outside `extract` uses Spring AI types,
  or if `extract` references `TextLayer` or raw blob keys.
- `RedactedContent` is only created after the PII stage finished successfully, so a
  document that failed PII processing has no `RedactedContent` and cannot reach a model.

Implementation (M2.6): `RedactedContent` is a final class in `dev.invoiceintel.pii` with
package-private constructors: `documentId()`, `mode()`, `pages()` and `text()` (page texts joined
by `\n`). Each `RedactedContent.Page` (also package-private constructor) has `pageNo`, `width`,
`height`, `words()` (`text.Word` with boxes, PII words replaced by token or marker words) and
`text()` (the words joined by single spaces, as in `PageText`, so offsets map back to word boxes
for evidence). No accessor returns an original value, and `toString()` shows the document ID,
mode and page/word counts only (PII-8). M2.7 adds the masked page image (`Page.image()`, a PNG
copy, empty until `ImageRedactor` ran); page/line markers for the
`TEXT` strategy are built by `extract` (M3) from the word boxes.

Enforcement (M2.11): `app`'s ArchUnit tests import every module's main classes.
`ModuleDependencyRulesTest` holds the §4.1 layers (with one exception: `extract` may use
`text.Word`, which `RedactedContent.Page.words()` returns) and lets `extract` use only
`RedactedContent` and `RedactedContent.Page` from `pii`. `PiiGateRulesTest` adds: `extract` uses
nothing else from `text` (no `TextLayer`/`TextPage`) and nothing from `storage` (no blob keys);
no method of a class named `LlmGateway` takes a `String`, `byte[]`, `TextLayer`, `TextPage` or
`BlobKey`; every constructor of `RedactedContent` and `RedactedContent.Page` is package-private or
private; no class outside `pii` uses `pii.internal` (the vault and span repositories) or calls
`PiiVault.open`. Only Spring AI use outside `extract` was checked before (M0.4). Rules on code
not written yet allow an empty match. A deliberate violation in `extract` (an `LlmGateway` taking a
`String`, using `TextLayer` and opening the vault) failed five rules before it was removed.

### 6.5 Extract (`extract`)

**Strategies (EXT-2)**, chosen per run by config or eval flag:

| Strategy | Model input | When useful |
|----------|-------------|-------------|
| `TEXT` | Redacted text with page/line markers | Digital PDFs; cheapest |
| `VISION` | Redacted page images | Scans, photos, table-heavy layouts |
| `HYBRID` | Both | Hard documents; eval comparison |

Implementation (M3.5): `ExtractionStrategy` (`TEXT`, `VISION`, `HYBRID`) is a field of
`ExtractionRequest` (the four-argument constructor means `TEXT`), so each run or eval call picks
it. Each strategy names the `ModelCapability`s it needs (`HYBRID` needs both); the gateway rejects
a model without them before any call. `ModelInput` builds the user message from `RedactedContent`
only: the line-marked text (below), the masked PNG of every page (`RedactedContent.Page.image()`,
PII-5) as Spring AI `Media` in page order with a note mapping image to page number, or both. A
vision strategy on a page without a masked image fails the request (`IllegalArgumentException`);
it never falls back to another image. Each strategy has its own prompt
(`ExtractionStrategy.defaultPrompt()`): `invoice-extraction/v1`, `invoice-extraction-vision/v1`
(evidence is the page only, no line markers), `invoice-extraction-hybrid/v1`.

Images for the model (M5.7, ADR-43): `RedactedContentLoader` attaches page images only for `VISION`
and `HYBRID`, and copies just the text layer's readable words from each `REDACTED_PAGE` onto a white
page (`ImageRedactor.keepWords`). QR codes, barcodes, handwriting, logos and table lines are left out,
since the PII stage can't read them. The stored pages, which only the local review UI shows, keep them.
On OCR pages a box wrongly read from a code could still copy part of it (open in plan.md).

`VISION` can't succeed on a masked invoice: the required `invoiceNumber` and `orderNumber` are covered
and the prompt says a covered field is null. The M5.7 image comparison therefore uses `HYBRID`, which
also gets their tokens as text (owner decision 2026-12-26).

**Structured output (EXT-1):** Java records mirror the spec §5 schema
(`InvoiceExtraction`, `LineItem`, `TaxLine`, `Field<T>{value, confidence, evidence}`).
Spring AI structured output generates the JSON schema from the records; responses are
parsed and then checked with Bean Validation. A parse failure gets one repair retry with the
error message, then the stage fails. Before parsing, `ModelAnswer` turns a field written as
`{"value": null, …}` into `null` and drops evidence without a page or with an incomplete box
(ADR-46). A rejected answer is logged with the violated rules as codes, e.g.
`rejected=subtotal:NotNull` (no values, PII-8). The leak check still reads the raw answers.

Record shape (M3.1; package `dev.invoiceintel.common.extraction` since M4.1, ADR-19, so `validate`
can read them without depending on `extract`): every scalar of spec §5.1–5.2
is a `Field<T>(value, confidence, source, evidence)` with `source` ∈ `LLM`/`RULE`/`HUMAN`
(spec §5.3). A field the document lacks is a `null` `Field`; a present `Field` always has a
non-null value. `Evidence(page, box, lineRefs)` holds the line markers the model cited and,
after evidence mapping (M3.6), a `BoundingBox` in the text layer's page units; it never holds
copied text. Line items carry `chargeType` (`PRODUCT`, `SHIPPING`, `CONVENIENCE`, `OTHER`).
Bean Validation checks only what holds for every document class (required fields, confidence
0–1, at least one line item and one tax line per item); class- or era-dependent requirements
(GSTIN, place of supply, HSN, original invoice ref) and arithmetic are validate rules.

**Prompts (EXT-5):** `extract/src/main/resources/prompts/{name}/v{n}.st` (StringTemplate).
The prompt name + version is stored on every `llm_call`. Changing a prompt means adding a
new version file, never editing an old one.
Implementation (M3.4): `PromptLoader` reads `prompts/{name}/v{n}.st` from the classpath
(names are lowercase kebab-case folder names, so a ref can't leave `prompts/`), caches the
template, renders it with Spring AI's `StTemplateRenderer` (`{variable}` placeholders; a missing
variable fails) and builds the `ExtractionRequest` carrying the `PromptRef`, so
`llm_call.prompt_version` is `name/v{n}`. The first prompt is `invoice-extraction/v1`.

**Line markers (M3.4):** `TextLines` groups each `RedactedContent.Page`'s words into lines from
the word boxes only (top to bottom; a word joins the current line when its vertical centre lies
within the line's first word's box; left to right within a line), so the grouping is
deterministic and evidence mapping (M3.6) can repeat it. The `TEXT` input is one row per line,
`[p{page}:l{line}] words`; the model cites `p{page}:l{line}` in `Evidence.lineRefs`.

**Model registry (EXT-3, NFR-8):** `invoice-intel.llm.models` in config lists each model's
provider, model ID, capabilities (text/vision) and price per million input/output tokens.
Cost per call = tokens × configured price (EXT-4). Prices are config, so they can be
updated without code changes.
Implementation (M3.2): `LlmProperties` (`@ConfigurationProperties("invoice-intel.llm")`) lives
in `extract`, since `app` may not depend on `extract` (§4.1); it binds through the app's
`@ConfigurationPropertiesScan` once `extract` is on the app classpath (M3.8). Each
`models[]` entry is a `ModelSpec`: `name` (registry key), `provider` (a name the gateway maps
to a client in M3.3), `model-id`, `capabilities` (`text`, `vision`),
`input-price-per-million` and `output-price-per-million` (USD). `ModelRegistry` looks models
up by name or capability and rejects duplicate names. An empty list is valid until M3.8.

**Gateway (M3.3):** `SpringAiLlmGateway` implements `LlmGateway` on Spring AI's `ChatModel`
(`spring-ai-model`, BOM 2.0.x) and takes a chat client per provider name (`ModelSpec.provider`);
building those clients from config is M3.8's wiring (`LlmClients`, below; tests run the real
clients against WireMock). `ExtractionRequest<T>(model, prompt,
instructions, outputType, strategy)` names a registry model, a `PromptRef(name, version)`, the
output record and the strategy; the system message is the instructions plus
`BeanOutputConverter`'s schema, the user message is the strategy's input (M3.4 line-marked text;
M3.5 page images, above). The model ID is set on the client's own options type (`client.getOptions().mutate()`), since Spring AI 2.0 providers reject generic
`ChatOptions`. A response that fails to parse or fails Bean Validation gets one repair call
carrying the error; a second failure gives `LlmResult.Failed` with `LLM_INVALID_OUTPUT`, a
provider exception `LLM_ERROR` (no extra retry beyond the client's own). Every call, including
failed ones, is passed to `LlmCallLog` (`JdbcLlmCallLog` writes `llm_call`) with tokens from the
response usage, cost = tokens × price / 10⁶ (USD, 6 decimals) and latency. Calls run under
`ProviderRateLimiter`, a fair semaphore per provider sized by
`invoice-intel.llm.max-concurrent-calls.<provider>` (default
`invoice-intel.llm.default-max-concurrent-calls`, 4). Logs carry document ID, stage, model and
attempt only (PII-8).

**Evidence:** the prompt asks the model to cite the line markers it used; the extractor maps
them back to word boxes from the text layer for review highlighting.
Implementation (M3.6): `EvidenceMapper.map(extraction, redactedContent)` repeats the
`TextLines` grouping and, for every `LLM` field with evidence (line items and tax lines
included), sets `Evidence.box` to the union of the cited lines' word boxes (text-layer units,
clamped to ≥ 0) and `Evidence.page` to the cited lines' page; the model's own box is never kept.
Markers are matched as `p{page}:l{line}` (case-insensitive, optional brackets); malformed or
unknown ones are ignored. When cited lines span pages, those on the model's `page` win, else the
first cited page. If no marker resolves, the box is cleared and the model's page kept. `RULE`
and `HUMAN` evidence and `lineRefs` are left as they are. The extract stage (M3.8) calls it on
the parsed result before storing it.

**Extract stage (M3.8):** `ExtractConfiguration` (in `extract`) and `ExtractStageConfiguration`
(in `pipeline`) are found by the app's component scan, since `app` may not use `extract` types
(§4.1); both are on only when `invoice-intel.llm.extraction.model` is set, and every bean is
built at start-up. `LlmClients` builds one Spring AI `ChatModel` per provider used by the
registry: `ollama` (`OllamaChatModel`, `invoice-intel.llm.ollama.base-url`) and `anthropic`
(`AnthropicChatModel` on the Anthropic Java SDK, base URL, API key, `max-tokens` and `timeout`
from `invoice-intel.llm.anthropic.*`; no client without a key); any other provider name fails
start-up (ADR-18). `InvoiceExtractor` holds the configured model and strategy, rejects at
start-up a model that isn't registered, lacks the strategy's capabilities or has no client,
renders the strategy's prompt once, calls the gateway and runs `EvidenceMapper` on a valid
result. `LlmResult.responses()` hands back the raw text of every response (never logged, stored
or printed). `ExtractStageHandler` loads the `RedactedContent` of the latest `SUCCEEDED` PII run
with `pii`'s `RedactedContentLoader` (text layer + that run's `pii_span` rows replaced exactly as
`TextRedactor` does + page images for `VISION`/`HYBRID`; missing pieces → `REDACTED_CONTENT_MISSING`), runs
the extractor, leak-checks every response (`PII_LEAK`) before anything is stored, fails with the
gateway's code (`LLM_INVALID_OUTPUT`, `LLM_ERROR`) or writes the `extraction` row
(`ExtractionStore`). The handler runs in the stage transaction, so the `llm_call` rows of a failed
run roll back with it (plan.md Follow-ups).

### 6.6 Validate (`validate`)

```java
public interface ValidationRule {
    String id();                                  // e.g. "VAL-2"
    RuleResult check(InvoiceExtraction x, ValidationContext ctx);   // PASS | WARN | FAIL + message
}
```

| Rule | Logic |
|------|-------|
| VAL-1 | Σ `netAmount` vs `subtotal`, tolerance ±₹1 |
| VAL-2 | per tax line: `rate × base` vs `amount`, ±₹1 |
| VAL-3 | `subtotal + totalTax + charges` vs `grandTotal`, ±₹1 |
| VAL-4 | GSTIN regex + mod-36 checksum; first two digits vs seller state code |
| VAL-5 | seller state == place of supply ⇒ CGST+SGST; else IGST |
| VAL-6 | date < 2017-07-01 ⇒ no GST tax types; else no VAT/CST/SERVICE_TAX |
| VAL-7 | parse `amountInWords` (Indian numbering: lakh, crore) vs `grandTotal` |

All amounts use `BigDecimal` with `HALF_UP` at 2 decimals.

Implementation (M4.1, root package `dev.invoiceintel.validate`): `RuleResult(outcome, message)`
with `RuleOutcome` `PASS`/`WARN`/`FAIL`; a PASS has no message, a WARN or FAIL must have one (for
the reviewer; it may name fields and amounts, never pseudonym tokens or document text, PII-8).
`ValidationContext(documentId, classifierClass)` carries the Text stage's class hint (TXT-4;
`OTHER` when there is none). `RuleEngine` runs its rules in registration order and returns one
`ValidationResult(ruleId, outcome, message)` per rule; rule IDs must be unique. A rule that throws
or returns `null` counts as a `FAIL` with a fixed message (the exception text is dropped, since it
may quote values), so a broken rule sends the document to review rather than failing the stage.
`ValidationResultStore.replace` writes an extraction's rows (deleting earlier ones) inside the
caller's transaction; `find` reads them ordered by rule ID.

VAL-4, VAL-5 (M4.3): `GstinStateRule` (VAL-4) and `TaxSplitRule` (VAL-5), with the state-code
table `GstState` (28 states, 8 UTs and 97 Other Territory; legacy codes 25 → 26 and 28 → 37; old
names such as Orissa and Pondicherry; matching ignores case, punctuation and spacing). The schema
has no seller-state field, so VAL-4 reads the seller state from `sellerAddress` (the last state
name in it) and compares it with the GSTIN's code; VAL-5 takes the seller state from a valid seller
GSTIN, else from `sellerAddress`, and checks each line carrying CGST/SGST/UTGST/IGST (UTGST is
accepted for SGST). Only the seller GSTIN is checked (the buyer GSTIN is PII and not extracted). A
pseudonym token, a missing GSTIN on a GST-era invoice, or a seller state or place of supply that
can't be found is a WARN; no GST taxes or a pre-GST invoice without GSTIN is a PASS.

VAL-4 uses `GstinChecksum.isValid` from `common` (`dev.invoiceintel.common.checksum`, added in
M2.2), the same check the PII detector uses, so the two can't disagree.

VAL-1..VAL-3 (M4.2): `SubtotalRule`, `TaxAmountRule` and `GrandTotalRule` share the ±₹1.00
inclusive tolerance. Shipping and other charges are line items (spec §5.2), so VAL-1 sums every
line's `netAmount` and VAL-3 checks `subtotal + totalTax` with no separate charges term; VAL-2's
base is the line's `netAmount`. A missing amount is a WARN (incomplete), a mismatch a FAIL.

VAL-7 (M4.5): `AmountInWordsRule` parses `amountInWords` with `AmountInWords` (Indian
numbering: hundred, thousand, lakh/lac, crore, at most one crore word, which may multiply lakhs
and thousands; paise after `Rupees` or `and`, ending in `Paise`/`Paisa`; currency words, `and`,
`only`, punctuation and case ignored; a leading `Minus`/`Negative` is a sign). Out-of-order words
or digits don't parse. It shares the ±₹1.00 tolerance of VAL-1..VAL-3, so words that leave out
a total's paise pass; unsigned words are compared with the total's magnitude (credit notes). No
words is a PASS; unparseable words or a missing `grandTotal` a WARN; a mismatch a FAIL. Messages
name amounts only, never the words.

**Confidence scoring (VAL-8):**
```
docScore = min(field confidences of required fields)
         × (any FAIL ? 0 : 1)
         × (0.9 ^ number of WARNs)
         × (classifier and LLM documentClass agree ? 1 : 0.8)

AUTO_APPROVED  if docScore ≥ approveThreshold (config, 0.80), no FAIL, classes agree
               and no review check applies
FAILED         if extraction missing or PII_LEAK
NEEDS_REVIEW   otherwise
```
Thresholds are tuned from eval results to meet the false auto-approval target (≤ 2%, spec §9).

Review checks (M5.8, ADR-41) send a document to review whatever its score, each with its own reason:
- `SEVERAL_INVOICES`: two pages show `INVOICE_NUMBER` tokens and share none, so the PDF probably holds
  several invoices, of which only one is extracted (`ValidateStageRepository.showsSeveralInvoices`
  reads page numbers and tokens of `pii_span`, passed on as `ValidationContext.severalInvoices`).
- `HIDDEN_SELLER_ADDRESS`: `sellerAddress` holds a PII token or `[REDACTED:…]`, so it is probably mixed
  with the buyer's address.
- `UNSURE_FIELD`: `reverseCharge` is present with a confidence below the threshold.

Implementation (M4.6): `ConfidenceScorer.decide(extraction, results, context)` returns a
`Decision(score, outcome, reasons)` with `DecisionOutcome` `AUTO_APPROVED`/`NEEDS_REVIEW`/`FAILED`.
Factors are `BigDecimal`; the score is rounded `HALF_UP` to 4 decimals and that rounded value is
compared with the threshold (inclusive). Required fields are the ones spec §5 marks "yes" or "if
printed", on every line and tax line; a missing one counts as 0, so an invoice that doesn't print
one of the "if printed" amounts is never auto-approved (ADR-47). A class hint of `OTHER` means the
Text stage had none and never disagrees. A FAIL scores 0 and is `NEEDS_REVIEW` (a reviewer can
correct it); `ConfidenceScorer.missingExtraction()` is the `FAILED` decision (PII_LEAK already fails
the Extract stage, §5.1). `reasons` lists every rule FAIL and WARN (`RULE_FAIL`/`RULE_WARN` with the
rule ID and message), then `CLASS_MISMATCH` and, for a `NEEDS_REVIEW` without FAIL, `LOW_CONFIDENCE`
naming the score, threshold and lowest required field path (e.g. `lineItems[0].netAmount`), never
values; `EXTRACTION_MISSING` for `FAILED`. The threshold is a constructor argument (default
`ConfidenceScorer.DEFAULT_APPROVE_THRESHOLD`, 0.80); the Validate stage (M4.7) binds it from config.
`DecisionStore.replace/find` writes and reads the `decision` row inside the caller's transaction.

Stage (M4.7, ADR-20): `ValidateStageHandler` in `pipeline` reads the extraction of the latest
succeeded Extract run (`ExtractionStore.find`, owned by `extract`) and the Text stage's class hint
(`document.document_class`, `OTHER` when unset), runs VAL-1..VAL-7 in spec order, scores with
`ConfidenceScorer` (threshold `invoice-intel.validate.approve-threshold`) and, in the stage
transaction, replaces the extraction's `validation_result` rows and the document's `decision`
row. The decision's outcome is the document's next state. No succeeded Extract run or no
extraction row fails the stage with `EXTRACTION_MISSING` (document `FAILED`, `failed_stage =
VALIDATE`); the failed transaction stores no `FAILED` decision row, the failure columns carry it.
It logs the outcome, score and number of reasons only (PII-8).

### 6.7 Reconcile (`reconcile`)

- **Import (REC-1):** `POST /api/order-history` takes the Amazon CSV. Column mapping lives
  in `config/order-history-mapping.yml`. Rows are stored with order numbers tokenized and
  product names kept.
  Implementation (M6.1): the CSV is the multipart part `file`, read as UTF-8 RFC 4180
  (`reconcile.internal.CsvReader`, no CSV library). The mapping file
  (`invoice-intel.order-history.mapping-file`, read by `app`'s `MappingFileReader` on every
  import) lists one entry per export layout (`file`, `kind`, `columns` of `name` → `target`); the
  import uses the entry whose column names are exactly the CSV header, in any order, and
  otherwise answers 400 `UNKNOWN_COLUMNS` (also `EMPTY_FILE`, `MALFORMED_CSV`). Targets are the
  `order_history_item` columns (`OrderHistoryField`); `order_token` is required. `item_total` is
  `Total Amount` in the RETAIL layout and `Transaction Amount` in the DIGITAL one, whose orders have
  several rows per item, some below zero, that add up to the invoice total (checked by the owner
  2026-12-26 on the 3 labelled digital invoices, 2 of them about ₹0). `reconcile`
  can't depend on `pii` (§4.1), so it takes an `OrderTokenizer`; `app` backs it with
  `TokenGenerator.token(ORDER_NUMBER, …)`, the same token the PII stage gives order numbers in
  invoices, and stores no vault entry. Cells: blanks and "Not Available"/"N/A"/"-" are null;
  dates are ISO-8601 dates or date-times (an offset is read in IST); amounts drop `₹`/`INR`/
  `Rs.`, spaces and thousands separators and are scale 2 half-up. A row with no order ID, the
  wrong field count or an unreadable date, quantity or amount is skipped and counted by reason.
  `OrderHistoryImporter` stores the readable rows under a new `import_id` in one transaction and
  returns 201 `{importId, mapping, kind, imported, skipped}` (counts only, PII-8). Imports add
  up; the matcher (M6.2) decides which imports it reads.
- **Matching (REC-2, REC-4):**
  1. Group invoices by `orderNumber` token; group order rows by the same token.
  2. For each order: Σ invoice `grandTotal` (minus credit notes) vs Σ order totals (±₹1),
     and invoice date within N days of order date.
  3. Unmatched sides become `INVOICE_WITHOUT_ORDER` or `ORDER_WITHOUT_INVOICE`.
  Implementation (M6.2): `ReconciliationMatcher` in `reconcile` is pure: it takes
  `ReconciliationInvoice`s (document ID, class, order token, invoice date, grand total, read by
  the caller from each document's current extraction, since `reconcile` can't depend on
  `extract`, §4.1) and `OrderHistoryItem`s, and returns one `ReconciliationMatch` per order
  token (`orderToken`, `MatchStatus`, `invoiceIds`, `amountDiff` = invoices − credit notes −
  order, scale 2). Credit notes (`documentClass` `CREDIT_NOTE`) subtract their total's magnitude
  and aren't date-checked; a row's total is `item_total`, else `unit_price × quantity`
  (quantity 1 when missing). An unknown amount on either side is `AMOUNT_MISMATCH` with no
  diff. Amounts that agree but a non-credit-note invoice dated outside the tolerance of the
  order's earliest date give `DATE_MISMATCH` (ADR-25). `ReconciliationTolerance.DEFAULT` is
  ±₹1.00 and 30 days. An invoice without an order number is its own `INVOICE_WITHOUT_ORDER` row
  with a null token. The matcher reads `OrderHistoryStore.findCurrent()`: per order token, the
  rows of the latest import that has it (ADR-25), so re-importing an export replaces its rows.
- **Run and report (REC-2, REC-3, M6.3, ADR-26):** `reconcile.ReconciliationService.run()` reads
  the invoices from an `InvoiceSource`, the rows from `OrderHistoryStore.findCurrent()`, matches
  them and replaces every `reconciliation_match` row (V11) in one `REPEATABLE READ` transaction, so
  the table always holds exactly the latest run. `pipeline.ReconciliationInvoiceReader` is the
  source: every document in a decided state (`AUTO_APPROVED`, `NEEDS_REVIEW`, `REVIEWED`,
  `RECONCILED`) with the extraction of its latest `SUCCEEDED` Extract run; documents that failed
  or are mid-reprocess aren't reconciled. A run doesn't change document states (the `RECONCILED`
  transition isn't wired). Tolerances are `ReconciliationTolerance.DEFAULT`.
  `POST /api/reconciliation/run` runs it and `GET /api/reconciliation` reads the stored rows; both
  answer 200 with the `ReconciliationReport`: `{orders: {<MatchStatus>: rows}, documents,
  matchedDocuments, matchRate, rows: [{orderToken, status, invoiceIds, amountDiff}]}` (tokens,
  document IDs, counts and amounts only, PII-3). The spec §9 **match rate** is documents in
  `MATCHED` rows over documents in all rows (credit notes count as documents; null when there
  are none). The eval reads the same report through the eval batch's `reconciliation.json`
  (§6.9).

### 6.8 Review UI (`app`)

- Server-rendered with Thymeleaf; HTMX for partial updates (field save, approve).
- **Layout and login** (M7.1, ADR-27): `app`'s `dev.invoiceintel.app.ui` package holds the
  page controllers; templates live in `app/src/main/resources/templates/`, with the shared
  `<head>` and navigation bar as fragments in `fragments/layout.html`, and plain CSS in
  `static/css/app.css`. `/login` is the UI's own login page (Spring Security handles the POST,
  `/login?error` and `/logout` → `/login?logout`); `/` is the home page behind login. HTMX comes
  from its webjar (`org.webjars.npm:htmx.org`) through `webjars-locator-lite`, so templates link
  `/webjars/htmx.org/dist/htmx.min.js` and Boot writes the version into the URL. Every page
  carries the CSRF header name and token as `<meta>` tags; `static/js/htmx-csrf.js` adds them to
  each HTMX request (§11). Thymeleaf forms with `th:action` get the hidden `_csrf` field
  automatically.
- **Queue page** (REV-1, M7.2, ADR-28): `GET /review` lists documents in `NEEDS_REVIEW` with
  upload time, class hint, decision score and every decision reason (code, rule ID, message),
  at most 100. `sort` is `RECEIVED` (default) or `SCORE`, `dir` `ASC` (default) or `DESC`;
  other values are a 400. Ties fall back to the oldest upload; documents without a decision row
  sort last. `pipeline`'s `ReviewQueueReader` reads `document` joined with `decision` in one
  query (reasons expanded with `jsonb_array_elements`); it never reads extractions, text, the
  vault or object storage. A queued document's decision is current, because reprocessing moves
  it out of `NEEDS_REVIEW`. Sorting uses plain links (full page load); times show in UTC.
- **Document page** (REV-2, M7.3, ADR-29): `GET /review/{id}` (404 for an unknown document)
  shows the state and decision, each masked page image on the left with the evidence boxes as
  an SVG overlay, and a read-only field form on the right (editing comes with REV-3). Each page
  is an `<svg>` whose `viewBox` is the text layer page's width and height; the masked PNG is an
  `<image>` stretched over it (`preserveAspectRatio="none"`) and every evidence box of that page
  is a `<rect>` in the same unit, so boxes land on the words whatever the render DPI. OCR boxes
  are in pixels of the deskewed image (§6.2), so on a skewed scan they can sit off by the
  corrected skew. Form rows use the validator's field paths (`grandTotal`,
  `lineItems[0].taxLines[1].rate`), which REV-3 corrections reuse; `static/js/evidence.js`
  highlights a field's box on hover or focus and the other way round. Images come from
  `GET /review/{id}/pages/{n}` (session login, `Cache-Control: no-store`). `pii`'s
  `RedactedPageReader` lists the pages that have a `REDACTED_PAGE` row with their sizes
  (`TextLayerStore.pageSizes`, a JSONB query that reads only `pageNo`, `width` and `height`, never
  the words) and serves only `REDACTED_PAGE` blobs. Those rows exist only once a PII run committed.
  The UI never shows unredacted images, page renders or originals.
- **Corrections** (REV-3, M7.4, ADR-30): each edit writes a `field_correction` row (old, new, user, time);
  the current value is computed as latest correction over extraction. `extract`'s
  `FieldCorrections` applies a correction by validator field path: it rewrites the field in the
  extraction's JSON shape, so the text is parsed as the field's type (amounts as `BigDecimal`,
  `lineNo` as integer, dates ISO, enums by name, `true`/`false`), and the field gets `source =
  HUMAN`, confidence 1 and keeps its evidence. Only fields the extraction has can be corrected
  (blank, over 500 characters or unparsable values are rejected, messages name the path only);
  the PII token fields `invoiceNumber`, `orderNumber` and `originalInvoiceRef` can't be, since a
  reviewer sees masked images only and a typed real value would be stored in clear.
  `pipeline`'s `ReviewService` works only on a document in `NEEDS_REVIEW`, under its row lock:
  `correct` stores a row per changed field (unchanged ones are skipped) and decides again — the
  VAL-1..7 rules and the VAL-8 score run on the corrected extraction and replace its
  `validation_result` rows and the `decision`, while the document stays in `NEEDS_REVIEW`;
  `approve` moves it to `REVIEWED`. Corrections belong to one extraction, so a new Extract run
  starts from the model's values again; the Validate stage, `DocumentDetailsReader` (API and UI)
  and `ReconciliationInvoiceReader` all read the corrected extraction. The document page's form
  posts changed fields to `POST /review/{id}/fields` (inputs named `field:<path>`; token fields
  read-only and not submitted; a rejected value stores nothing and shows `?error=invalid`) and
  `POST /review/{id}/approve` (back to the queue); both are plain form posts with the CSRF field,
  and the form is read-only once the document left `NEEDS_REVIEW`.
- **Export** (REV-4, M7.5, ADR-31): `GET /api/labels/export` (HTTP Basic, like all of `/api/**`)
  answers a ZIP (`labels-export.zip`, `Cache-Control: no-store`) with one **pseudonymized label**
  `<sha256>.json` (§9.2) per `REVIEWED` document, so it unpacks straight into a labels folder.
  `pipeline`'s `ReviewedExtractionReader` reads, in one read-only `REPEATABLE READ` snapshot, each
  `REVIEWED` document's SHA-256 and the extraction of its latest succeeded Extract run with the
  review corrections applied (the values the review page shows); a document without one is left
  out. `app.api.ExportLabel` writes it as label format v1 with `"pseudonymized": true`,
  `"synthetic": false` (the app can't tell generated documents apart; the owner edits the flag
  when needed), the token fields `invoiceNumber`, `orderNumber` and `originalInvoiceRef` as the
  PII stage's tokens and `piiSpans: []`. Amounts get exactly two decimals, quantities and rates
  plain decimals, blank optional text becomes `null`. An extraction a valid label can't hold
  (blank line description, an amount with more than two or a decimal with more than six
  significant decimals, a repeated or non-positive line number, a missing required value) is
  never rounded or dropped silently: the document goes into the ZIP's `SKIPPED.txt` as
  `<documentId>\t<JSON path>: <rule>`, never a value. Nothing reads the vault or `pii_span`
  (PII-7).

### 6.9 Eval (`eval`)

Command examples:
```bash
./gradlew :eval:run --args="run --dataset data/labels --strategy TEXT --model claude-text-default"
./gradlew :eval:run --args="compare runs/2026-11-02-a runs/2026-11-02-b"
```

- The pipeline runs in-process in `app`, not in `eval` (ADR-24, owner decision 2026-11-13, plan
  M5.8a): the **eval batch** (`dev.invoiceintel.app.eval.EvalBatch`) ingests every regular file
  of a folder of originals (name order, not recursive), runs each through
  `PipelineService.runNow` (the whole chain in the calling thread, no JobRunr queue wait, so its
  time is pipeline time, NFR-3) and writes `<sha256>.json` per original into a results folder.
  `eval run --results DIR` scores those files with `run.ResultsDocumentRunner` (a label without a
  result file is SKIPPED). The batch never reads labels; `eval` never reads originals or the
  stack. Owner run against the local stack (empty database; an original already ingested is
  skipped and gets no result file):
  ```bash
  ./gradlew :app:bootRun --args='--spring.profiles.active=local --invoice-intel.eval-batch.input=data/raw --invoice-intel.eval-batch.output=data/eval-results'
  ./gradlew :eval:run --args="run --dataset data/labels --strategy TEXT --results data/eval-results"
  ```
  With `invoice-intel.eval-batch.input` set, an `ApplicationRunner` runs the batch at start-up and
  closes the application. Result file: `sha256`, `status` (`EXTRACTED|FAILED`; an extraction
  counts only once decided `AUTO_APPROVED|NEEDS_REVIEW`, anything else is FAILED), `decision`,
  `error` (failed stage and failure code, e.g. `EXTRACT LLM_INVALID_OUTPUT`, or
  `STOPPED_IN <state>`), `latencyMs`, `usage` (`costUsd` as a string, distinct `modelIds` and
  `promptVersions` of the document's `llm_call` rows) and `extraction` (the current
  `InvoiceExtraction`, pseudonymized as the model returned it, or null). `DocumentResult` carries
  the replayed latency and error code, which the report uses instead of the runner's wall time.
  The strategy and model are the app's configuration (`invoice-intel.llm.extraction.*`); the
  `eval run --strategy/--model` values are only recorded in `config.json` when replaying results.
  After the last original the batch runs the reconciliation (§6.7) against the order history
  already in the database and writes `reconciliation.json` (`documents`, `matchedDocuments`,
  `orders` per `MatchStatus`; counts only) into the results folder (M6.3, ADR-26). `eval run
  --results` reads it (`run.ReconciliationCounts`; a malformed file fails the run before scoring),
  copies it into the run folder and adds a **Reconciliation** section with the match rate beside
  the ≥ 95% target of spec §9 to `report.md`. Import the order history before the batch (M6.4).
- PII scoring runs in `app` too, as its own step after the batch and on the same database
  (ADR-34, owner decision 2026-12-23): `app.eval.PiiScoreRun` reads `sha256` and `piiSpans` of
  each hand label, `pipeline.piiscore.PiiScorer` compares them with the stored `text_layer` and
  the `pii_span` rows of the latest succeeded PII run, and the step writes `pii-score.json` into
  the results folder: `documents` (per SHA-256, six counts per PII type) and `unscored` (labelled
  documents without a succeeded PII run). It calls no model, so a corrected label can be scored
  again for free. Raw text never leaves the app; the file and logs hold no values (PII-8).
  Pseudonymized labels are left out (no spans, ADR-31). Run it before `eval run --results`:
  ```bash
  ./gradlew :app:bootRun --args='--spring.profiles.active=local --jobrunr.background-job-server.enabled=false --invoice-intel.pii-score.labels=data/labels --invoice-intel.pii-score.output=data/eval-results'
  ```
  The job server is off so that starting the app can't resume an unfinished document and call a
  model. `eval run --results` reads the file (`run.PiiResults`; a malformed file fails the run
  before scoring), copies it into the run folder and adds a **PII detection** section to
  `report.md`: recall and precision beside the spec §9 targets, counts per type, and the SHA-256
  of each document with missed PII. Without the file it says that recall isn't reported. A new
  batch deletes the old file.
- Miss report (ADR-37): the PII scoring step also says why each expected occurrence was missed.
  `piiscore.MissClassifier` gives every miss the first reason that applies, and the step writes
  `pii-misses.json` (per SHA-256: type, reason, one word or several, count) and logs one line per
  group. `eval` doesn't read it. No text or position is written (PII-8).

  | Reason | Meaning |
  |--------|---------|
  | `NOT_ON_PAGE` | The label text isn't on its page: label typo or garbled OCR |
  | `STATE_NAME` | Only a state name is still readable, which is kept on purpose (spec §6.1) |
  | `PARTLY_HIDDEN` | Less than half is hidden |
  | `TOO_SHORT` | One character or a number under 6 digits, which also matches quantities and amounts |
  | `SELLER_SHARED` | In text tagged as seller data; the same words are hidden elsewhere |
  | `SELLER_ONLY` | In text tagged as seller data and hidden nowhere: the buyer's block may be mis-tagged |
  | `HIDDEN_ELSEWHERE` | The same words are hidden elsewhere, alone or in a longer value; this copy isn't |
  | `NEVER_DETECTED` | No detector found the words anywhere in the document |
- Leak diagnosis (PII-6, ADR-35): a failed leak check discards the answer, so `app.eval.LeakDiagnosisRun`
  explains it from what is stored. `pipeline.leak.LeakDiagnosis` takes every document with a
  succeeded PII run, and `pii.LeakDiagnoser` looks for each of its vault values in the redacted
  text the model was sent, with `LeakChecker`'s matching. A value still readable is reported with
  its type, detectors, a rough shape and its places: `SELLER_DATA` (not PII, §6.3), `ELSEWHERE`
  (redaction may have missed it), `JOINED_TEXT` (matches only with words run together or digits
  regrouped) and `ANSWER_FORMAT` (a schema field name, enum constant or token prefix, which any
  answer may hold). It writes `leak-diagnosis.json` (per SHA-256) and logs the findings grouped; a
  failed document without a finding counts as unexplained. Values are decrypted into local
  variables only and never written (PII-7, PII-8). It calls no model and changes nothing:
  ```bash
  ./gradlew :app:bootRun --args='--spring.profiles.active=local --jobrunr.background-job-server.enabled=false --invoice-intel.leak-diagnosis.output=data/eval-results'
  ```
- Metrics (EVAL-2): per-field exact match (normalized; `sellerAddress` also without punctuation,
  spacing or a country at the end, ADR-40), line-item F1 (match on description
  similarity + amount), straight-through rate, false auto-approval rate, PII recall/precision
  (span overlap ≥ 50%), cost per document, p50/p95 latency.
- PII recall/precision (M5.4, `dev.invoiceintel.pipeline.piiscore`, moved from `eval` by ADR-34): `SpanLocator` turns each
  label span into every whole-word occurrence of its text on its page (whitespace collapsed,
  case ignored, offsets mapped back to `PageText`); `PiiSpanMetric` scores the PII stage's spans
  against them per page. Overlap is character coverage measured on each span's own length, with
  the other side's spans taken as a union: an expected occurrence is **found** when detected spans
  cover ≥ 50% of it (recall), a detected span is **correct** when expected occurrences cover
  ≥ 50% of it (precision). Types needn't match, because recall and precision measure whether PII
  is removed and non-PII kept (specs §6.3); typed recall (same-type coverage) is counted beside
  them. Per-type counts use the expected type for recall and the detected type for precision.
  A label text not found on its page is counted as **unlocated** and as a missed expected span
  (recall bias; confirmed by the owner 2026-12-23), and the report shows how many. `PiiScore`/`PiiCounts` hold counts and types only, never span text (PII-8);
  `PiiSpanType` mirrors `PiiType`, which `eval` can't import (§4.1).
- Field metrics (M5.3, `dev.invoiceintel.eval.metrics.fields`): `FieldMetrics.score` takes
  label/extraction pairs as plain `DocumentValues` (header values as strings, line items as
  description + `lineTotal`) and is pure. Every header field of spec §5.1 is scored once per
  document: both null = correct, exactly one null = wrong (§9.2). Normalization by field kind:
  text fields are trimmed, whitespace collapsed and case ignored; dates compare as ISO
  `LocalDate`s and amounts by `BigDecimal.compareTo` (scale ignored, no tolerance), each falling
  back to text when unparseable; `invoiceNumber`, `orderNumber` and `originalInvoiceRef` are
  tokens, compared exactly after trimming, so the caller tokenizes the label values first (§9.2).
  Results: per-field and overall correct/total counts and the mismatched fields per document.
  Line-item F1: a labelled and an extracted item are candidates when their descriptions' word-set
  Jaccard similarity (letters/digits, case ignored) is ≥ 0.5 and line totals differ by ≤ 0.01;
  candidates are matched one-to-one greedily, most similar first. Precision, recall and F1 are
  micro-averaged (TP/FP/FN summed over all documents); with nothing labelled and nothing
  extracted they are 1.
- Reports (M5.5, `run.RunDirectory`, `run.RunSummary`, `run.RunReport`): each run folder
  `eval-reports/{runId}/` holds `config.json` (run ID, start time, dataset, strategy, requested
  model, runner, git SHA, the model IDs and prompt versions the documents' calls used, the
  `--usd-inr` rate or null) (EVAL-4), `documents.csv`
  (`sha256,synthetic,status,decision,correct,mismatched_fields,line_tp,line_fp,line_fn,cost_usd,latency_ms,error`;
  mismatched fields are label keys joined by `;`), `fields.csv` (`field,correct,total,accuracy`)
  and `report.md` (settings, document counts, the metrics beside the spec §9 / NFR-3 / NFR-4
  targets, per-field accuracy). They hold identifiers, field names, counts, costs and timings
  only, no PII. A `DocumentRunner` returns the extraction, the VAL-8 decision (eval's `Decision`
  mirrors `DecisionOutcome`) and an `LlmUsage` (cost in USD, model IDs, prompt versions summed
  over the document's `llm_call` rows), and tokenizes label invoice/order numbers through
  `labelToken(field, printed)` (identity by default). `ResultsDocumentRunner` does it with
  `KeysetLabelTokenizer`, which reaches the PII stage's token generator through
  `pipeline.DocumentNumberTokens` (§4.1, ADR-33): `orderNumber` becomes an `ORDER_NUMBER` token,
  `invoiceNumber` and `originalInvoiceRef` become `INVOICE_NUMBER` tokens. `eval run --results`
  reads `TOKEN_KEYSET` from the environment and stops before scoring when it is missing, unless
  every label is pseudonymized. It must be the keyset the batch ran with; with another one, all
  these fields count as wrong. `EvalRun` scores each extraction with `FieldMetrics`
  (`DocumentValuesMapper` turns label `fields` and `InvoiceExtraction` into `DocumentValues`).
  Definitions: a document **ran** when `EXTRACTED` or `FAILED` (skipped ones count nowhere but
  the total); it is **correct** when every header field and line item matched its label;
  straight-through rate = auto-approved and correct / ran, false auto-approval rate =
  auto-approved and not correct / ran (spec §9); cost per document = total USD / ran, and in INR
  at the `--usd-inr` rate when given (NFR-4; the rate is a run input, not a stored constant);
  p50/p95 latency = nearest-rank percentiles of the ran documents' runner wall time, which
  equals pipeline time only when the runner runs stages synchronously (NFR-3 excludes queue
  wait). PII recall/precision is not in the report yet (needs the Text stage's pages and
  `pii_span` rows from the pipeline runner); pseudonymized labels (§9.2) have no spans and are
  left out of it. For them `EvalRun` compares the token fields as they are instead of
  tokenizing them with the runner's keyset (`LabelledDocument.pseudonymized()`, ADR-31). `compare` reads both folders and prints the same
  metric rows side by side.
- CLI (M5.2): `dev.invoiceintel.eval.Main` → `cli.EvalCli` (picocli). `run --dataset DIR
  --strategy TEXT|VISION|HYBRID [--model ID] [--out eval-reports] [--run-id ID]` loads the
  dataset's label files (`run.Dataset`, refuses to run if any fails `LabelValidator`), passes
  each document to a pluggable `run.DocumentRunner` (created per strategy and model by a
  `RunnerFactory`) and writes the run folder: `config.json` (run ID, start time, dataset,
  strategy, model, runner name) and `documents.csv` (`sha256,synthetic,status,latency_ms,error`;
  status `EXTRACTED|SKIPPED|FAILED`, error is an exception class name only). The run ID
  defaults to the UTC start time `yyyy-MM-dd-HHmmss`. `compare RUN_A RUN_B` prints a Markdown
  table of both configs, document counts and metrics (M5.5). Without
  `--results` the runner is `StubDocumentRunner` (marks every document `SKIPPED`, no LLM, no
  stack); with `--results DIR` it is `ResultsDocumentRunner` (above).

### 6.10 Public sample export (`app`, `pipeline`, `pii`)

UC6 publishes real invoices, irreversibly redacted, with their expected JSON (M8.1, ADR-42). The
export prepares them; only the owner publishes, after opening every file.

```bash
./gradlew :app:bootRun --args='--spring.profiles.active=local --jobrunr.background-job-server.enabled=false --invoice-intel.sample-export.labels=data/labels --invoice-intel.sample-export.output=data/samples-review'
```

- `app.sample.SampleExportRun` takes every label file, asks `pipeline.SampleExporter` for the
  document's PDF and writes `sample-NN.pdf` and `sample-NN.json` to a new or empty folder. It calls
  no model and writes nothing to the database.
- **Fresh redaction:** `pii.SampleRedactor` runs detection, merging and the copy search again on the
  stored text layer and page images, so rows of an older PII run don't matter. It also hides all
  hand-labelled PII, even inside seller data, and unbroken runs of 12 or more letters and digits
  with at least 6 digits that the seller's details don't hold (IRN, payment and tracking IDs).
- **Words only:** `ImageRedactor.keepWords` starts from a white page and copies the pixels of the
  readable words of the text layer. QR codes, barcodes, signatures, logos, table lines and
  unrecognized text are never copied, because the span boxes of §6.3 can't mask them. The PDF is
  built from these images (`RedactedPdf`), so it has no text layer.
- **Expected JSON:** the label (§9.2) with `invoiceNumber`, `orderNumber` and `originalInvoiceRef`
  as tokens (spec §6.1), `pseudonymized: true`, no spans, no labeller notes, and the SHA-256 of the
  redacted PDF. Labels exported from reviewed documents (REV-4) already hold tokens. In a line
  item's description, the only free text, words that hold a hidden value or a long ID become
  `[REDACTED]`, as they are blacked out in the PDF; the result is checked again.
- **Sellers who are persons (ADR-45):** a PAN with P as its fourth letter, and a GSTIN that holds
  one, are blacked out on every page and `[REDACTED]` in `sellerPan` and `sellerGstin`. A sample
  whose JSON holds such an ID that wasn't found on a page is refused.
- **Refusals:** no files are written for a document that isn't in the database
  (`NOT_IN_DATABASE`), whose labelled PII isn't in the page text (`LABELLED_PII_NOT_FOUND`), that
  can't be redacted (`REDACTION_FAILED`), or whose JSON contains a value hidden in the PDF
  or any such long ID in another field (`PII_IN_FIELDS`; compared as in the leak check, §6.3, with
  its exemption for seller names and places).
- `REPORT.txt` maps samples to the SHA-256 of their originals and lists refusals and masked
  descriptions by reason, field path and PII type, never by value. It isn't published; `pii-guard.sh` rejects it.

---

## 7. Data model

All tables have `id UUID`, `created_at`, `updated_at`. JSONB where the shape is owned by code.

| Table | Key columns | Notes |
|-------|-------------|-------|
| `document` | `sha256` (unique), `mime_type`, `status`, `document_class`, `failed_stage`, `failure_code` | One per uploaded file |
| `blob_ref` | `document_id`, `kind` (ORIGINAL, PAGE_IMAGE, REDACTED_PAGE, REDACTED_PDF), `bucket`, `key`, `page_no` | Pointers into object storage |
| `stage_run` | `document_id`, `stage`, `run_no`, `status`, `started_at`, `ended_at`, `error_code` | Timing for metrics |
| `text_layer` | `document_id`, `run_no`, `layer JSONB` | Contains PII; never exposed by API |
| `pii_span` | `document_id`, `page_no`, `start`, `end`, `bbox JSONB`, `type`, `detector`, `token` | No raw values |
| `pii_vault` | `token` (PK), `type`, `ciphertext BYTEA` | Only `pii` module accesses |
| `extraction` | `document_id`, `run_no`, `strategy`, `model_id`, `prompt_version`, `result JSONB` | Pseudonymized values only |
| `llm_call` | `document_id`, `stage`, `provider`, `model_id`, `prompt_version`, `input_tokens`, `output_tokens`, `cost_usd`, `latency_ms`, `outcome` | EXT-4 |
| `validation_result` | `extraction_id`, `rule_id`, `outcome`, `message` | |
| `decision` | `document_id`, `extraction_id`, `score`, `outcome`, `reasons JSONB` | VAL-8 |
| `field_correction` | `document_id`, `field_path`, `old_value`, `new_value`, `corrected_by` | REV-3 |
| `order_history_item` | `import_id`, `order_token`, `order_date`, `product_name`, `asin`, `quantity`, `unit_price`, `item_total` | REC-1 |
| `reconciliation_match` | `order_token`, `status`, `invoice_ids JSONB`, `amount_diff` | REC-3 |
| `eval_run`, `eval_metric` | run config, metric name/value | EVAL-4 |

JobRunr creates and owns its own tables.

`text_layer` (V4, M1.10): one row per Text run, unique `(document_id, run_no)`; `layer` is the
`TextLayer` JSON of §6.2. The current layer is the one of the latest `SUCCEEDED` Text run; the
pipeline reads it with `TextLayerStore.latest` (highest `run_no`: a failed run, or one superseded
while running, rolls its insert back with the stage transaction).

`stage_run` (V3, M1.4): `stage` is one of `TEXT`, `PII`, `EXTRACT`, `VALIDATE`; `status` is
`RUNNING`, `SUCCEEDED`, `FAILED` or `SUPERSEDED`; `ended_at` is null exactly while `RUNNING`;
`error_code` is set for `FAILED` and kept when a failed run is superseded. `(document_id, stage,
run_no)` is unique, and a partial unique index allows one `RUNNING` run per document and stage.
The current output of a stage is that of its latest `SUCCEEDED` run. V3 also limits
`document.failed_stage` to the same stage names.

`pii_span` and `pii_vault` (V5, M2.10b): `pii_span` has `run_no` (rows of every PII run are kept,
the current ones are those of the latest `SUCCEEDED` run) and names its offsets `span_start` and
`span_end` (`end` is an SQL keyword); `bbox` is `{x, y, w, h}` in the page's unit; `detector` and
`token` are `TEXT` (a merged span's detector joins rule names with `+`). `pii_vault` is keyed by
`token` only, shared by all documents, and rows are never updated.

`llm_call` (V6, M3.3): one row per model call, failed calls included; `prompt_version` is
`PromptRef.id()` (`name/v{n}`), `attempt` is 1, or 2 for the repair retry, `outcome` is
`SUCCEEDED`, `INVALID_OUTPUT` or `ERROR`, `cost_usd` is `NUMERIC(12,6)`; `stage` uses the
`stage_run` names; rows cascade-delete with their document. No prompt or response text.

`extraction` (V7, M3.8): one row per succeeded Extract run, unique `(document_id, run_no)`;
`strategy` is `TEXT`, `VISION` or `HYBRID`, `model_id` the provider's model ID, `prompt_version`
`PromptRef.id()`, `result` the `InvoiceExtraction` JSON (pseudonymized values only, written after
the leak check passed); rows cascade-delete with their document. The current extraction is that
of the latest `SUCCEEDED` Extract run.

`validation_result` (V8, M4.1): one row per rule per extraction, unique `(extraction_id,
rule_id)`; `outcome` is `PASS`, `WARN` or `FAIL`, and `message` is set exactly for `WARN` and
`FAIL`; validating an extraction again replaces its rows (no `run_no`); rows cascade-delete with
their extraction. `ExtractionId` (`common`) is the typed `extraction.id`.

`decision` (V9, M4.6): one row per document, unique `document_id`, replaced when the document is
validated again; `extraction_id` may be null only for `FAILED`; `score` is `NUMERIC(5,4)` within
0–1; `outcome` is `AUTO_APPROVED`, `NEEDS_REVIEW` or `FAILED`; `reasons` is a JSON array of
`{code, ruleId, message}` (PII-8: no values or document text). Rows cascade-delete with their
document or extraction.

`order_history_item` (V10, M6.1): `order_token` is required, every other imported column is
nullable (unmapped or empty in the CSV); amounts are `NUMERIC(14,2)`; indexed on `order_token`
and `import_id`. No `import` table: `import_id` groups the rows of one import.

`reconciliation_match` (V11, M6.3, ADR-26): the rows of the latest reconciliation run only (a run
deletes and re-inserts them in one transaction); `status` has a `CHECK` on the five
`MatchStatus` values; `order_token` is null only for `INVOICE_WITHOUT_ORDER`; `invoice_ids` is a
JSON array of document IDs (empty for `ORDER_WITHOUT_INVOICE`); `amount_diff` is
`NUMERIC(14,2)`, null when it can't be computed. No foreign key to `document`: the next run
rewrites the rows anyway.

`field_correction` (V12, M7.4, ADR-30): one row per corrected field, never updated or deleted
(the audit trail); besides §7's columns it has `extraction_id` (the extraction it corrected,
cascade delete like `validation_result`). `created_at` defaults to `clock_timestamp()` so
several corrections in one transaction keep their order; the current value is the latest row of
a path by `created_at`, then `id`. Values are pseudonymized text as the review form shows them.

`blob_ref` (V2, M1.3): `kind` has a `CHECK` on the four kinds; `page_no` is set exactly for
`PAGE_IMAGE` and `REDACTED_PAGE`; `(bucket, key)` is unique; rows cascade-delete with their
document.

Flyway migrations live in `app/src/main/resources/db/migration` (`V{n}__{description}.sql`)
and run on app start. `document.status` has a `CHECK` listing the states of §5.1, so adding a
state needs a migration; `failed_stage`/`failure_code` are set exactly when status is `FAILED`.

---

## 8. API

| Method | Path | Purpose | Spec |
|--------|------|---------|------|
| POST | `/api/documents` | Upload one or more files | ING-1 |
| GET | `/api/documents?status=` | List documents | UC1 |
| GET | `/api/documents/{id}` | Status, decision, extraction (pseudonymized) | UC2 |
| POST | `/api/documents/{id}/reprocess?fromStage=` | Re-run from a stage | NFR-5 |
| GET | `/api/documents/{id}/pages/{n}/redacted` | Redacted page image | REV-2 |
| PATCH | `/api/documents/{id}/fields` | Field corrections | REV-3 |
| POST | `/api/documents/{id}/approve` | Approve after review | REV-3 |
| POST | `/api/order-history` | Import Amazon CSV | REC-1 |
| POST | `/api/reconciliation/run` | Run reconciliation | REC-2 |
| GET | `/api/reconciliation` | Reconciliation report | REC-3 |
| GET | `/api/labels/export` | Export reviewed documents as pseudonymized labels (ZIP, §6.8) | REV-4 |
| GET | `/actuator/health` | Health (public) | |

OpenAPI docs at `/swagger-ui.html` (authenticated). Errors use RFC 9457 problem details.
No endpoint returns raw text, original files or vault values.

Document API (M4.8, ADR-21), in `app`'s `DocumentController`:

- `GET /api/documents?status=` lists the newest 100 documents as `{id, status}`; `status` is a
  `DocumentState` name, any other value is 400.
- `GET /api/documents/{id}` returns `{id, status, documentClass, failure, extraction, decision,
  rules}`: `failure` is `{stage, code}` exactly when `FAILED`; `extraction` is the
  `InvoiceExtraction` of the latest `SUCCEEDED` Extract run (pseudonymized, as stored after the
  leak check); `decision` (`{score, outcome, reasons[{code, ruleId, message}]}`) and `rules`
  (`[{ruleId, outcome, message}]`, by rule ID, for that extraction) appear only while a Validate
  run is `SUCCEEDED`, so outputs of superseded runs are never shown. `pipeline`'s
  `DocumentDetailsReader` reads them in one read-only `REPEATABLE READ` transaction; it never
  reads `text_layer`, `pii_span`, the vault or object storage. Unknown ID is 404.
- `GET /api/documents/{id}/pages/{n}/redacted` (M7.3, ADR-29) returns page `n`'s masked PNG
  (`REDACTED_PAGE` only, `Cache-Control: no-store`), 404 if the document or page has none. The
  review UI serves the same bytes at `/review/{id}/pages/{n}` because `/api/**` takes HTTP Basic
  only (ADR-12).
- `PATCH /api/documents/{id}/fields` (M7.4, ADR-30) takes `{"fields": {"<path>": "<value>"}}`,
  stores the changed fields as corrections with the Basic user as `corrected_by`, decides again
  and answers 200 with the document's details (current values); 404 for an unknown document,
  409 (`ReviewNotAllowedException`) when it isn't in `NEEDS_REVIEW` or has no extraction, 400
  (`InvalidCorrectionException`, detail names the path only) for an unknown or token field or a
  value the field can't hold, nothing stored. `POST /api/documents/{id}/approve` moves a
  `NEEDS_REVIEW` document to `REVIEWED` and answers 200 with its details; 404 / 409 as above.
- `POST /api/documents/{id}/reprocess?fromStage=` calls `PipelineService.reprocess` and answers
  202 `{id, fromStage}`; 404 for an unknown document, 409 (`ReprocessNotAllowedException`,
  detail names stages and states only) when the document hasn't reached the stage or the stage
  has no handler, 400 for a missing or unknown stage name (`TEXT`, `PII`, `EXTRACT`, `VALIDATE`).

---

## 9. Storage layout

### 9.1 Object storage

| Bucket | Keys | Contents |
|--------|------|----------|
| `raw` | `raw/{documentId}/original.{ext}`, `raw/{documentId}/pages/{n}.png` | Originals and page renders (PII) |
| `redacted` | `redacted/{documentId}/pages/{n}.png`, `redacted/{documentId}/document.pdf` | Safe to show in UI |

Both buckets are private. Locally they are two SeaweedFS buckets, created by the
`seaweedfs-init` service in `compose.yaml`; names come from `S3_BUCKET_RAW` and
`S3_BUCKET_REDACTED` (defaults `raw`, `redacted`). Each bucket is a SeaweedFS collection that
grows 7 volumes on its first write, so the compose server runs with `-volume.max=64` instead of
the default 8 slots, which `raw` and the default collection used up before `redacted` got any
(M4.11).

Access goes through `dev.invoiceintel.storage.BlobStore` (`put`, `get` → `Optional<byte[]>`,
`delete`; deleting a missing object is a no-op) addressed by `BlobKey(bucket, key)`, the same
pair `blob_ref` stores. Keys are validated: relative, no empty or `.`/`..` segments.
`S3BlobStore` implements it on an injected AWS SDK v2 `S3Client` (sync, Apache HTTP client;
the Netty async transport is excluded) and wraps SDK errors in `BlobStoreException`, whose
message names only the operation and bucket (PII-8). The integration test runs against the
same `chrislusf/seaweedfs:4.51` image as compose (M1.2). `app.config.StorageConfiguration`
builds the `S3Client` from `invoice-intel.storage.*` (M1.3): endpoint override, path-style
addressing, region `us-east-1` (ignored by SeaweedFS, an alias of `auto` on R2), static
credentials from `access-key`/`secret-key`.

### 9.2 Files in the repo

```
data/raw/                 git-ignored; drop zone for downloaded invoices
data/order-history/       git-ignored; Amazon export
data/labels/              git-ignored; hand labels with real values (handled like data/raw/, ADR-22)
data/eval-results/        git-ignored; eval batch result files (extracted values, handled like data/raw/, ADR-24)
data/samples-review/      git-ignored; sample export waiting for the owner's review (§6.10)
data/samples-redacted/    committed; irreversibly redacted PDFs + expected JSON
eval-reports/             committed; metrics only
```

#### Label format (M5.1, EVAL-3, ADR-22)

One JSON file per document, `data/labels/<sha256>.json`, keyed by the SHA-256 of the
original's bytes (the `document.sha256` dedupe key, ING-2). Never keyed by file name, which
may hold an order number. JSON Schema: `eval/src/main/resources/labels/label-v1.schema.json`;
`dev.invoiceintel.eval.label.LabelValidator` enforces the same rules plus real calendar dates,
unique line numbers, no repeated spans and the file name.

```json
{
  "version": 1,
  "sha256": "<64 lower-case hex>",
  "synthetic": false,
  "notes": "optional, no personal data",
  "fields": {
    "documentClass": "TAX_INVOICE", "invoiceNumber": "…", "invoiceDate": "2024-03-15",
    "orderNumber": "…", "orderDate": null, "sellerName": "…", "sellerGstin": null,
    "sellerPan": null, "sellerAddress": null, "placeOfSupply": null, "placeOfDelivery": null,
    "buyerState": "Maharashtra", "reverseCharge": false, "currency": "INR",
    "subtotal": "1040.00", "totalTax": "187.20", "grandTotal": "1227.20",
    "amountInWords": null, "originalInvoiceRef": null,
    "lineItems": [{ "lineNo": 1, "chargeType": "PRODUCT", "description": "…", "hsnSac": "7323",
      "unitPrice": "500.00", "quantity": "2", "discount": null, "netAmount": "1000.00",
      "taxLines": [{ "type": "IGST", "rate": "18", "amount": "180.00" }],
      "lineTotal": "1180.00" }]
  },
  "piiSpans": [{ "type": "PERSON", "page": 1, "text": "…" }]
}
```

- **`fields`** is the extraction schema (§6.5) as plain values, with no confidence, source or
  evidence. Every key is present. `null` means the document doesn't show the value; the eval
  scores a null label against a non-null extraction as a mismatch. `subtotal` is the exception:
  it is the sum of the lines' `netAmount`s (spec §5.1) even when no subtotal is printed, and null
  only when a line shows no net amount. Only `documentClass`,
  `currency`, `grandTotal` and a non-empty `lineItems` (each with `lineNo`, `chargeType`,
  `description`, `lineTotal`) are required to be non-null. `taxLines` is empty when a line
  shows no tax.
- **Values as printed, real values included.** Amounts are strings with exactly two decimals
  (`"1234.50"`), quantities and tax rates (percent) are decimal strings, dates are
  `YYYY-MM-DD`. Invoice and order numbers are written as printed; the eval turns them into
  tokens with the run's `TOKEN_KEYSET` before comparing them with the pseudonymized extraction
  (§6.3), so labels outlive a key rotation.
- **`piiSpans`**: one entry per distinct piece of PII per page (spec §6.1): `type` (the
  `PiiType` names, `INVOICE_NUMBER` and `ORDER_NUMBER` included), 1-based `page` and `text` as
  printed. The eval finds every occurrence of the text on that page in the Text stage's
  `PageText` (whitespace collapsed, case ignored) and scores detected spans against them with
  ≥ 50% overlap (§6.9). Labellers never deal with character offsets.
- **Checking:** `./gradlew :eval:checkLabels --args="data/labels data/raw"` validates every
  label and that each label's SHA-256 matches a file in the raw folder. It prints label file
  names (hashes), JSON paths, rules and counts only, never a value or a raw file name.
- `synthetic: true` marks generated or degraded documents (specs §4.3).
- **Pseudonymized labels** (REV-4, ADR-31): REV-4's export (§6.8) writes this same format with
  the optional key `"pseudonymized": true`. Then `invoiceNumber`, `orderNumber` and
  `originalInvoiceRef` hold the PII stage's tokens instead of printed values, so the eval
  compares them as they are, and `piiSpans` must be empty (schema `if`/`then`,
  `LabelValidator`), so the label is left out of PII recall/precision. Such labels stay valid
  only while `TOKEN_KEYSET` is unchanged (a rotation changes every token), unlike printed
  labels. They hold pseudonymized values only but are kept git-ignored like `data/labels/`.
  A missing key means `false`.

---

## 10. Configuration and profiles

| Profile | Database | Storage | LLM | Notes |
|---------|----------|---------|-----|-------|
| `local` | Compose Postgres | Compose SeaweedFS | Remote APIs via keys in `.env` | Binds to `127.0.0.1` |
| `test` | Testcontainers | Testcontainers SeaweedFS | WireMock stubs | No network LLM calls |
| `fly` | Managed Postgres | R2 | Remote APIs via Fly secrets | See `deployment.md` |

Typed config with `@ConfigurationProperties` under the `invoice-intel.*` prefix:
`pipeline.*` (thresholds, concurrency), `pii.*` (`mode`, `detectors.{rules, address-block, ner,
local-llm}`, `ner.{model-dir, threshold}`, `local-llm.endpoint`; M2.9), `llm.models[]`,
`llm.max-concurrent-calls.<provider>`, `llm.default-max-concurrent-calls` (M3.3),
`llm.extraction.{model, strategy}`, `llm.ollama.base-url`, `llm.anthropic.{base-url, api-key,
max-tokens, timeout}` (M3.8), `validate.approve-threshold` (VAL-8, `VALIDATE_APPROVE_THRESHOLD`,
default 0.80, within (0, 1]; M4.7, M5.8), `order-history.mapping-file` (REC-1,
`ORDER_HISTORY_MAPPING_FILE`, default `config/order-history-mapping.yml` relative to the working
directory; M6.1),
`storage.*`, `text.*` (DPI, OCR languages, `tessdata-path`, `min-text-chars`,
`max-concurrent-page-jobs`).

- Shared settings are in `app/src/main/resources/application.yaml`; each value that differs
  per environment reads an environment variable (`DB_URL`, `DB_USER`, `DB_PASSWORD`,
  `S3_ENDPOINT`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `S3_BUCKET_RAW`, `S3_BUCKET_REDACTED`;
  NFR-12) with a default that points at the local compose stack. Defaults are never secrets;
  credentials default to empty, and blank S3 keys fail start-up like the admin password.
- `invoice-intel.text.tessdata-path` reads `TESSDATA_PATH`, default
  `/usr/share/tesseract-ocr/5/tessdata` (the container image and CI's Ubuntu package);
  `application-local.yaml` defaults it to Homebrew's `/opt/homebrew/share/tessdata`. Gradle sets
  `jna.library.path` to `/opt/homebrew/lib` for tests and `bootRun` when that folder exists.
- `application-local.yaml` binds the server to `127.0.0.1` and imports the git-ignored `.env`
  from the repository root (`spring.config.import: optional:file:.env[.properties]`; `bootRun`
  runs in the root). `.env` is read as a properties file, so values are unquoted `KEY=value`.
- `application-test.yaml`: Postgres comes from Testcontainers via `@ServiceConnection`
  (`TestcontainersConfiguration` in `app/src/integrationTest`).
- `invoice-intel.llm.*` (M3.8): `application.yaml` registers `claude-sonnet` (provider
  `anthropic`, model ID `LLM_ANTHROPIC_MODEL_ID`, default `claude-sonnet-5-5`, USD 2.00/10.00 per
  million tokens, list price checked 2026-10-30), `claude-haiku` (M5.7, provider `anthropic`, model
  ID `LLM_ANTHROPIC_HAIKU_MODEL_ID`, default `claude-haiku-5-5`, USD 0.10/0.50 per million tokens for
  prompts up to 100K tokens, checked 2026-12-26) and `local` (provider `ollama`, model ID
  `LLM_OLLAMA_MODEL_ID`, price 0), all text + vision. The Extract stage uses
  `LLM_EXTRACTION_MODEL` (default blank: stage off) with `LLM_EXTRACTION_STRATEGY` (default
  `text`). The Anthropic key comes only from `LLM_ANTHROPIC_API_KEY` (default empty); Ollama's
  server from `LLM_OLLAMA_BASE_URL` (default loopback). Tests point the `local` model at WireMock.
- `invoice-intel.eval-batch.input` / `.output` (M5.8a, ADR-24, `app.eval.EvalBatchProperties`):
  unset in every profile; the owner passes both on the `bootRun` command line to run the eval
  batch at start-up instead of serving (§6.9). Never set in the `fly` profile.
- `invoice-intel.pii-score.labels` / `.output` (ADR-34, `app.eval.PiiScoreProperties`): unset in
  every profile; the owner passes both on the `bootRun` command line to score the PII stage at
  start-up instead of serving (§6.9). Can't be combined with `eval-batch`. Never set in the `fly`
  profile.
- `invoice-intel.leak-diagnosis.output` (ADR-35, `app.eval.LeakDiagnosisProperties`): unset in
  every profile; the owner passes it on the `bootRun` command line to explain leak failures at
  start-up instead of serving (§6.9). Can't be combined with `eval-batch` or `pii-score`. Never set
  in the `fly` profile.
- `invoice-intel.sample-export.labels` / `.output` (ADR-42, `app.sample.SampleExportProperties`):
  unset in every profile; the owner passes both on the `bootRun` command line to export redacted
  samples at start-up instead of serving (§6.10). Can't be combined with the eval steps. Never set in
  the `fly` profile.
- The `fly` profile is added in Phase 2 (`deployment.md`).
- The typed skeleton is one record, `dev.invoiceintel.app.config.InvoiceIntelProperties`
  (`security`, `storage`, `text`, `pii`, `validate` so far), validated at start-up. A group moves into its own module
  when that module gets Spring wiring; `pipeline` is added by the task that uses it; `llm` binds to
  `extract`'s own `LlmProperties` (§6.5, M3.2). `pii` reads `PII_MODE` (default `pseudonymize`) and `NER_MODEL_DIR` (default empty);
  the cross-field checks (a layer on, NER model directory, loopback local LLM) run in
  `PiiSettings` when `Pii.toSettings()` is called at start-up (M2.10a, §6.3), and
  `TOKEN_KEYSET`/`VAULT_KEYSET` are read from the process environment then, so start-up fails
  without them. `app` depends on `pii` for these types (§4.1).
- NER model directory: `:pii:stageNerModel` copies the pinned model (ADR-15) to
  `pii/build/ner-model`. The Docker image has it at `/app/models/ner` (`ENV NER_MODEL_DIR`);
  `app`'s tests and `bootRun` get the staged copy through the system property
  `invoice-intel.pii.ner.model-dir`, with `ai.djl.offline=true` everywhere (ADR-16). Local runs
  export `TOKEN_KEYSET` and `VAULT_KEYSET` in the shell (`.env` is a Spring property source, not
  the process environment).
- Actuator exposes `/actuator/health` (public, without details) and `/actuator/metrics` (admin
  login, §12) over HTTP (`management.endpoints.web.exposure.include: health,metrics`, M4.9).
- JobRunr (`jobrunr.*`, M1.4) uses the app's datasource and creates its own tables. The
  background job server is on in `application.yaml` and off in `application-test.yaml`, so only
  tests that enable it (`PipelineIT`) run stage jobs. The JobRunr dashboard is off (it would
  serve on its own port without the app's login), and anonymous usage reporting
  (`jobrunr.miscellaneous.allow-anonymous-data-usage`) is off.

### 10.1 Memory budget (NFR-10, 2 GB container)

| Item | Budget |
|------|--------|
| JVM heap (`-XX:MaxRAMPercentage=60`) | ~1.2 GB |
| NER model + ONNX Runtime (off-heap) | ~300 MB |
| Tesseract / OpenCV native | ~200 MB |
| Metaspace, threads, buffers | ~250 MB |

Measured 2026-10-28 (M2.8, macOS arm64): the chosen NER model (ADR-15) adds ~180 MB RSS after
loading and ~217 MB after inference on a 400-word page, inside the NER budget; the multilingual
candidate peaked at ~396 MB.

Page rendering is the main heap risk: render one page at a time and cap concurrent
render/OCR jobs (config, default 2).

---

## 11. Security

- Spring Security, one admin user (password from env): form login for the UI (CSRF on),
  HTTP Basic for `/api/**` so the eval CLI, smoke and performance tests can call the API
  without a browser session.
- Admin credentials: `APP_ADMIN_USER` (default `admin`) and `APP_ADMIN_PASSWORD` (required, no
  default) bind to `invoice-intel.security.*`; only a bcrypt hash is kept in memory.
- `/api/**` is stateless with CSRF off. Its 401 carries no `WWW-Authenticate` challenge, so a
  browser never shows a Basic prompt or caches the credentials, which is the remaining CSRF
  route for Basic auth (ADR-12). API clients send `Authorization` on the first request.
- Public without login: `/actuator/health`, `/error` (the status page of a rejected
  request; guarding it would turn every 401/403 into a login redirect), the login page and
  the UI's static assets (`/css/**`, `/js/**`, `/webjars/**`) so the login page renders.
  `/actuator/metrics` (§12) needs the form login like the UI.
- All services bind to `127.0.0.1` locally (NFR-2).
- Secrets only from env / secret store (NFR-12). `.env` is git-ignored; `.env.example` is committed.
- Logging: code logs only IDs, stages and codes (PII-8). Console logs are JSON lines in
  Spring Boot's ECS format (`logging.structured.format.console: ecs`), with MDC fields
  `documentId`, `stage` and `runNo` set through `dev.invoiceintel.common.logging.LogContext`
  (NFR-6). As a backstop, `PiiMaskingJsonMembersCustomizer` (`app`, registered with
  `logging.structured.json.customizer`) runs `PiiLogMasker` over every string value of a log
  line (message, MDC, stack trace) and replaces PII-shaped substrings with `[EMAIL]` /
  `[PHONE]` (ADR-13). The pattern list is a stub (email, Indian mobile) until M2.1's
  detector regexes exist.
- Vault key and token key are separate keys; rotating the token key requires re-tokenizing
  (documented runbook, not automated in v1).

---

## 12. Observability (NFR-6)

| Metric | Type | Tags |
|--------|------|------|
| `invoice.stage.duration` | timer | `stage`, `outcome` |
| `invoice.decision` | counter | `outcome` |
| `invoice.llm.tokens` | counter | `provider`, `model`, `direction` |
| `invoice.llm.cost` | counter (USD) | `provider`, `model` |
| `invoice.pii.spans` | counter | `type`, `detector` |
| `invoice.pii.leak` | counter | — (must stay 0) |

Implementation (M4.9): modules report events through the port
`dev.invoiceintel.common.metrics.InvoiceMetrics` (no-op `NONE` by default), so only `app`
depends on Micrometer; `app`'s `MicrometerInvoiceMetrics` (bean in `PipelineConfiguration`)
registers every meter above.

- `invoice.stage.duration`: recorded by `PipelineService` after each run's transaction ends, from
  the start of the handler to the run's end; `stage` is the `Stage` name, `outcome` the run's end
  status as in `stage_run.status`: `SUCCEEDED`, `FAILED` or `SUPERSEDED`. Skipped runs (document
  not in the input state) record nothing.
- `invoice.decision`: `outcome` is the VAL-8 outcome (§6.6): `AUTO_APPROVED`/`NEEDS_REVIEW` when a
  Validate run commits, `FAILED` when the document fails with a §6.6 `FAILED` decision code
  (`EXTRACT PII_LEAK`, `VALIDATE EXTRACTION_MISSING`). Other stage failures are not decisions.
- `invoice.llm.tokens` / `invoice.llm.cost`: one increment per model call, alongside its
  `llm_call` row (`LlmCallLog.metered`), including failed and repair calls and calls of a run that
  later rolls back, since their tokens were spent. `provider` and `model` are the registry's
  provider and model ID; `direction` is `input` or `output`; cost has base unit `usd` (a double in
  Micrometer; the exact `BigDecimal` stays in `llm_call.cost_usd`).
- `invoice.pii.spans`: one increment per stored span, after the PII run commits; `type` is the
  `PiiType` name, `detector` the span's stored detector name (merged spans join names with `+`).
- `invoice.pii.leak`: registered at start-up so it reads 0; incremented by the `LeakChecker`
  listener.

Tags carry only stage names, status codes, provider/model IDs, PII types and detector names, never
field values, text or document IDs (PII-8; document IDs would also make tags unbounded). Tagged
meters appear in `/actuator/metrics` after their first event.

Logs are JSON with `documentId`, `stage`, `runNo`. Locally, `/actuator/metrics` (admin login,
§11) and the JobRunr dashboard are enough; Prometheus/Grafana are optional.

---

## 13. Testing strategy (NFR-9)

| Level | What | Tools |
|-------|------|-------|
| Unit | Every regex/checksum, every validation rule, token generation, amount-in-words parser, span merger | JUnit, AssertJ, property tests for checksums |
| Component | Text extraction and redaction on fixture PDFs (synthetic invoices, no real PII) | PDFBox, Tess4J |
| Redaction proof | After redaction, re-extract text and OCR the redacted PDF; assert no known PII string is present | PII-4 test |
| Integration | Full pipeline with Postgres + SeaweedFS containers and WireMock LLM | Testcontainers, WireMock |
| Architecture | Module dependency rules, PII gate rules (§6.4) | ArchUnit, in `app/src/test` (`dev.invoiceintel.app.architecture`); `app` adds every module as a test-only dependency so the rules see all main classes |
| Eval smoke | Five synthetic documents (tax invoices, credit note, pre-GST) with generated label files through the eval batch with stubbed LLM, scored by `eval run --results` (plus one label without a result, SKIPPED), then `eval compare`; runs the PII score between the two (ADR-34); asserts the run folder, the report rows and that no labelled value reaches the reports. Checks wiring, not accuracy (M5.9, `EvalSmokeIT`, runs in CI's `integration-tests` job; `EvalBatchIT` covers the batch and the result-file contract, M5.8a) | `app` integration test (`app` has `eval` and picocli as integration-test dependencies), eval module |
| Smoke | Full container stack; health, auth, upload, dedupe, pipeline status | `scripts/ci/smoke-test.sh` |
| Performance | API latency and end-to-end time to decision under load, stubbed LLM | Gatling, `perf` module |

Unit tests live in `src/test`, integration tests in a separate `src/integrationTest` source
set with its own Gradle task. Merge gates, thresholds and the Gradle task names CI depends on
are defined in `docs/ci.md`.

Test fixtures use **synthetic** invoices generated from a template (fake names, valid-format
fake GSTINs). Real invoices never enter the test tree.

The generator lives in `common`'s test fixtures (`java-test-fixtures` plugin, ADR-14):
`common/src/testFixtures/java/dev/invoiceintel/common/fixtures/SyntheticInvoiceGenerator`.
`generate(InvoiceType, seed)` returns the ground truth (`SyntheticInvoice`: numbers, dates,
seller, buyer, line items, totals, amount in words, `piiValues()`) and `toPdf` renders it as a
one-page digital PDF with PDFBox; the same type and seed always give the same bytes. Types:
GST tax invoice, credit note, pre-GST (VAT/CST) invoice. Other modules use it with
`testImplementation(testFixtures(project(":common")))`; it never reaches main code, so the
§4.1 rules are unaffected. Identifier-shaped values (GSTIN, PAN, mobile) are computed at run
time, never written as literals, so the gitleaks PII rules stay quiet on source files.

---

## 14. Local development (NFR-7)

`compose.yaml` services, all bound to `127.0.0.1`:

| Service | Image | Port |
|---------|-------|------|
| postgres | `postgres:16.15-alpine` | 5432 |
| seaweedfs | `chrislusf/seaweedfs:4.51` (`weed server -s3`, ADR-11) | 9000 (S3 API; container port 8333) |
| seaweedfs-init | same image, one-shot | creates the two buckets of §9.1 if missing |
| app | built from `Dockerfile` (optional; usually run from IDE / `bootRun`) | 8080 |

`compose.ci.yaml` overrides this for CI: adds the app container (2 GB memory limit) and a
WireMock container (`llm-stub`, 800 ms latency) standing in for the LLM provider, with
throwaway keys generated per run by `scripts/ci/stack-credentials.sh`. The app's compose
healthcheck probes `/actuator/health` with bash `/dev/tcp`, since the runtime image has no curl.

`scripts/demo/compose.demo.yaml` adapts that CI stack for the demo (M8.3, `docs/demo.md`): its own
project name, volumes, network range and credentials, only the app published, on port 8090, and
an `llm-stub` that replays the approved answers of three published samples.

One command: `make up run` (`docker compose up -d --wait`, then
`./gradlew :app:bootRun --args='--spring.profiles.active=local'`). The `Makefile` also has
`test` (`./gradlew build`) and `down`, and sets the colima Testcontainers variables below when
colima is in use. Tesseract is installed on the Mac via Homebrew for
`bootRun`, and inside the image via `apt`.

Testcontainers needs to find the Docker socket. With colima, set
`DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and
`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` before `./gradlew build`.

---

## 15. Requirement traceability

| Spec IDs | Module(s) | Section |
|----------|-----------|---------|
| ING-1..4 | ingest, storage | §6.1 |
| TXT-1..4 | text | §6.2 |
| PII-1 | pii, extract (gate) | §6.4 |
| PII-2, PII-3, PII-7 | pii | §6.3 |
| PII-4, PII-5 | pii | §6.3 |
| PII-6 | pii | §6.3 |
| PII-8 | app (logging), all | §11 |
| EXT-1..5 | extract | §6.5 |
| VAL-1..8 | validate | §6.6 |
| REC-1..4 | reconcile | §6.7 |
| REV-1..4 | app | §6.8 |
| EVAL-1..4 | eval | §6.9 |
| NFR-1 | pii, ArchUnit tests | §6.4, §13 |
| NFR-2, NFR-12 | app | §11 |
| NFR-3, NFR-6 | pipeline, app | §12 |
| NFR-4 | extract (cost accounting) | §6.5 |
| NFR-5 | pipeline | §5 |
| NFR-7 | compose, scripts | §14 |
| NFR-8, EXT-3 | extract (model registry) | §6.5 |
| NFR-9 | all | §13 |
| NFR-10 | app, text | §10.1 |
| NFR-11 | storage | §9.1 |
| NFR-13 | CI workflows, perf | §13, `ci.md` |

---

## 16. Architecture decision records (summary)

| ID | Decision | Alternatives | Reason |
|----|----------|--------------|--------|
| ADR-01 | Spring Boot 4 + Java 25 (chosen 2026-10-28, M0.1). Versions checked on Maven Central 2026-10-28: Boot 4.1.2, Spring AI 2.0.2 (built against Boot 4.1.2), JobRunr 9.0.2 (`jobrunr-spring-boot-4-starter`), springdoc-openapi 3.2.0 (Boot 4 line, built against 4.1.2), DJL 0.39.0 + ONNX Runtime engine 0.39.0 + HF tokenizers 0.39.0, Tess4J 5.20.0, Gradle 9.8.2. DJL and Tess4J don't depend on Spring; on Java 25 they need `--enable-native-access=ALL-UNNAMED` (JNA/JNI). | Boot 3.5 + Java 21 | Use current LTS, but never block on library compatibility. Every key library has a GA Boot 4 release, so the fallback isn't needed. |
| ADR-02 | Modular monolith with Gradle modules | Microservices; single module | Clear boundaries and ArchUnit checks without distributed-system cost. |
| ADR-03 | Spring AI for LLM access | LangChain4j; raw HTTP SDKs | Native Spring config, structured output, multimodal, many providers. |
| ADR-04 | JobRunr on Postgres for the pipeline | Spring Batch; Kafka/RabbitMQ | Durable retries and a dashboard with no extra infrastructure. |
| ADR-05 | Redacted PDF = rebuilt from masked page images | Remove text operators from the original content stream | Guarantees no hidden text survives (PII-4); simplicity over file size. |
| ADR-06 | Deterministic HMAC tokens for pseudonyms | Random tokens + lookup | Same value → same token across documents, so reconciliation works on tokens. |
| ADR-07 | Multi-stage Dockerfile instead of Jib | Jib with a custom base image | Tesseract and Leptonica native packages are needed in the image; a Dockerfile is the simplest way to add them. |
| ADR-08 | Thymeleaf + HTMX review UI | React/Vue SPA | Keeps the project in one language and one deployable. |
| ADR-09 | Rule-based classification before PII removal | LLM classification | No LLM may see a document before PII removal (PII-1). |
| ADR-10 | Tess4J for OCR, vision LLM as the alternative path | PaddleOCR/docTR (Python) | Spec forbids Python services in v1; the vision strategy covers hard scans. |
| ADR-11 | SeaweedFS (`chrislusf/seaweedfs`, S3 gateway) as the local S3-compatible store (owner decision 2026-10-28, M0.5) | MinIO; Garage; RustFS; Chainguard MinIO; MinIO built from source | MinIO stopped publishing public images in late 2025 (`minio/minio` not pullable, checked 2026-10-28). SeaweedFS is Apache-2.0, has pinned tags, and the app only uses the AWS SDK S3 client (NFR-11), so no code depends on the choice. |
| ADR-12 | `/api/**`: stateless HTTP Basic with CSRF off, 401 without a `WWW-Authenticate` challenge; the FindSecBugs `SPRING_CSRF_PROTECTION_DISABLED` finding is suppressed on that one method with this ADR as justification (owner decision 2026-10-28, M0.7) | CSRF tokens on `/api/**` too; CSRF off with the default Basic challenge | No session cookie means no CSRF via cookies. Without the challenge, browsers never cache Basic credentials, which closes the other route. CSRF tokens would force the CLI, smoke script and Gatling to fetch a token and a session first. |
| ADR-13 | Structured logs use Spring Boot's built-in ECS JSON formatter; the PII backstop is a `StructuredLoggingJsonMembersCustomizer` value processor, not a Logback filter (M0.8) | Logback `Filter` (can only accept or drop events, not rewrite them); `logstash-logback-encoder` with a masking decorator | Built into Boot, no new dependency, and the value processor reaches every string field including MDC and stack traces. Masking applies only to the JSON output, so plain-text console logging must not be re-enabled. |
| ADR-14 | Synthetic invoice generator in `common` test fixtures (`java-test-fixtures`), PDFBox as a `testFixturesImplementation` dependency (owner decision 2026-10-28, M1.1) | A separate test-only `fixtures` module | Shared by every module's tests without a new module or any main-code dependency, so ArchUnit rules and the §4 module list stay unchanged. |
| ADR-15 | NER model `onnx-community/distilbert-NER-ONNX` at `3a19fe9404a4469d91aa3d551558a97f68872f67` (int8 `onnx/model_quantized.onnx`, 65,772,734 bytes, SHA-256 `9419a876…a4e210d8`; ONNX export of `dslim/distilbert-NER`, English CoNLL-03, labels PER/ORG/LOC/MISC), downloaded by Gradle from huggingface.co at the pinned commit with every file's SHA-256 checked, cached outside the repo (owner decision 2026-10-28, M2.8). Licence: Apache-2.0 per the base model card (`dslim/distilbert-NER`); the conversion repo declares none. Measured on synthetic Indian names (threshold 0.5, all-caps words title-cased): word recall 88.7%, whole-name recall 85.3%, precision 91.3%; RSS +217 MB after load and inference (macOS arm64) | `Xenova/distilbert-base-multilingual-cased-ner-hrl` at `c2a4dbf593c57f47004c5bc2d3770d311aee9c43` (int8 `onnx/model_quantized.onnx`, 135,359,829 bytes, SHA-256 `24a0b98f…b2edb986`; export of `Davlan/distilbert-base-multilingual-cased-ner-hrl`, AFL-3.0 per the base card, conversion repo declares none): word recall 81.0%, whole-name recall 76.3%, precision 96.6%, RSS +396 MB peak. Thresholds 0.3/0.15 are in the benchmark report; both pins are in `pii/build.gradle.kts` | Recall is the costly error (specs §6.3): the English model finds more of the synthetic Indian names, at half the size and inside the ~300 MB budget (§10.1); the multilingual model is more precise but misses more names and exceeds the budget. Neither reaches 99% alone; NER backs up the rule and address-block layers (R3). |
| ADR-16 | NER stays on in every environment: the Docker build stage downloads the pinned model (`:pii:stageNerModel`, SHA-256 checked) into the image at `/app/models/ner` (+~66 MB) and `app` tests/`bootRun` use the staged copy; PII beans are built at start-up (fail fast); CI and tests use throwaway Tink keysets, CI's built by `scripts/ci/stack-credentials.sh` with `openssl rand` (owner decision 2026-10-29, M2.10a) | Model-free image with `PII_NER=false` in `compose.ci.yaml` only; keysets from Tinkey in CI; building PII beans lazily on the first PII job | Turning NER off anywhere lowers recall (owner approval needed); a bundled model makes the image self-contained and smoke-tests the real start-up path. `openssl` is already on CI runners, so no new tool. Lazy beans would let a broken setup accept uploads that then fail in the PII stage. |
| ADR-17 | PII stage outputs (owner decision 2026-10-29, M2.10b): `pii_span` rows per run and a shared `pii_vault` (insert-if-absent) written only by `pii`'s `RedactionStore`; OCR pages masked on the stored page image preprocessed again; no table for redacted text, `RedactedContent` rebuilt later from text layer + spans + redacted pages | Storing the preprocessed image as another blob kind; a `redacted_text` table | Preprocessing is deterministic, so a second image per page and a `blob_ref` kind change aren't needed; one source of truth for spans avoids redacted text drifting from them. |
| ADR-18 | LLM providers (owner decision 2026-10-30, M3.8): `spring-ai-ollama` for local models and `spring-ai-anthropic` (Claude through the Messages API) for the cloud, key in `LLM_ANTHROPIC_API_KEY`; clients built from config by `extract`'s `LlmClients`, only for providers the registry uses. Runner's choice in the same PR: the Extract stage is off until `invoice-intel.llm.extraction.model` names a model | Ollama + OpenAI (`spring-ai-openai`, also OpenAI-compatible endpoints); Ollama only, cloud provider later | The owner's choice. Spring AI 2.0's Anthropic module is built on the Anthropic Java SDK, which brings OkHttp 4 and the Kotlin stdlib (like the OpenAI module would); image size and Trivy are checked in the M3.8 PR. Leaving the stage off without a model keeps a fresh setup from calling any model. |
| ADR-19 | Extraction schema records (`InvoiceExtraction`, `LineItem`, `TaxLine`, `Field`, `Evidence`, `BoundingBox`, `FieldSource`, `TaxType`, `ChargeType`, `Currency`) live in `common` (`dev.invoiceintel.common.extraction`); `common` gains `jakarta.validation-api` (annotations only, no validator) (owner decision 2026-10-30, M4.1) | Allow `validate → extract` in §4.1; a separate copy of the shape in `validate` | `validate` (§6.6) and `eval` read the extraction, and §4.1 keeps `validate` off `extract` (which brings Spring AI). One definition of the JSONB shape (`extraction.result`) avoids drift. |
| ADR-20 | One Validate job decides (owner decision 2026-11-02, M4.7): `VALIDATE` runs VAL-1..VAL-7, stores `validation_result` rows and the VAL-8 `decision` in one transaction and moves the document from `EXTRACTED` straight to `AUTO_APPROVED` or `NEEDS_REVIEW` (the handler picks among `Stage.outputs()`); a missing extraction fails the stage with `EXTRACTION_MISSING`; `VALIDATED` stays in the enum but is no longer a resting state | Two jobs as the old §5.1 diagram drew: `VALIDATE` (→ `VALIDATED`) and a new `DECIDE` stage (→ decision), with a migration widening the `stage_run`/`failed_stage` constraints | Rule results and the decision come from the same extraction and are useless apart; one transaction keeps them consistent, needs no migration and no extra reprocess entry point. |
| ADR-21 | Document detail read model in `pipeline` (M4.8): `DocumentDetailsReader` joins the `document` row, the current extraction and the current decision and rule results into `DocumentDetails`, mapping `validate` types to its own records, and `app` maps that to the response | `app` reads `extract`/`validate` stores directly | `app` may not depend on `extract` (§4.1), and only `pipeline` knows which stage run is current, so superseded outputs can't leak into the API. |
| ADR-22 | Hand labels hold real values as printed, kept private in git-ignored `data/labels/` and handled like `data/raw/` (`.claude/rules/pii.md`); the eval tokenizes PII fields and locates span text at run time (owner decision 2026-11-02, M5.1) | Pseudonymized labels (tokens and character offsets), as this section said before | The owner can't compute keyed tokens or text-layer offsets by hand, so pseudonymized labels would need a helper that runs the Text stage, and every label would break on a `TOKEN_KEYSET` rotation. `pii.md` already treats `data/labels/` as real personal data, so the risk doesn't change. |
| ADR-23 | One JobRunr job runs a document's chain: `StageJob` starts at a stage and `PipelineService` runs each following stage in the same job; `start` and `reprocess` still enqueue. Stage runs, transactions, failures and supersede checks are unchanged (owner decision 2026-11-02, M4.12) | One job per stage (enqueue the next stage after commit), as before | Every enqueue waited for a JobRunr pickup (the first one up to the 15 s poll interval, later hand-offs about 3 s), which put the CI time to decision over the 20 s of NFR-3 (p95 up to 25 s). A failed stage already stops the chain and isn't retried by JobRunr, so separate jobs bought nothing. |
| ADR-24 | The eval's in-process pipeline runner lives in `app` (owner decision 2026-11-13, option b2, M5.8a): `EvalBatch` runs a folder of originals with `PipelineService.runNow` and writes one `<sha256>.json` result per original; `eval run --results` scores them (`ResultsDocumentRunner`), so `eval` keeps no dependency on `app` and only scores and reports | `eval` drives a running app over HTTP (b1); allow `eval` → `app` and boot the context from `eval` (b3) | The pipeline needs `app`'s DataSource, JobRunr, S3 and Flyway wiring; running it there reuses the Testcontainers + WireMock integration setup and keeps §4.1 unchanged. Synchronous `runNow` makes per-document time pipeline time (NFR-3). |
| ADR-25 | Reconciliation (M6.2): the matcher reads, per order token, the rows of the latest order-history import that has the token; amounts that agree with an invoice dated outside the date tolerance get a fifth status, `DATE_MISMATCH` | Read every import (re-imports double rows); replace earlier rows of the same layout on import (needs a layout column outside §7); fold date failures into `AMOUNT_MISMATCH` or `MATCHED` | Needs no schema change and keeps imports append-only; RETAIL and DIGITAL exports have disjoint orders, so both stay readable. REC-3's four outcomes stay; a date outside tolerance is neither an amount mismatch nor a clean match, and the report needs to show it. |
| ADR-26 | Reconciliation run and report (M6.3): a run reconciles every document in a decided state (`AUTO_APPROVED`, `NEEDS_REVIEW`, `REVIEWED`, `RECONCILED`) with its current extraction and replaces all `reconciliation_match` rows in one transaction; the match rate is documents in `MATCHED` rows over all reconciled documents; the eval gets it from `reconciliation.json`, written by the app's eval batch after its last original | Only `AUTO_APPROVED`/`REVIEWED` documents; every document with a succeeded Extract run; keep old runs' rows (needs a run column outside §7); `eval` reads the table over JDBC | Documents waiting for review still belong to an order, and leaving them out would turn their orders into `ORDER_WITHOUT_INVOICE`; failed and mid-reprocess documents have no current, validated extraction. One run in the table keeps §7's columns. `eval` has no database access (ADR-24), so the batch hands it counts the same way it hands over results. |
| ADR-27 | Review UI layout (M7.1): HTMX 2.0.11 (latest 2.x, checked 2026-11-13) served from the `org.webjars.npm:htmx.org` webjar with `webjars-locator-lite` (version from the Boot BOM); shared head and nav as plain Thymeleaf fragments (`th:replace`), no layout dialect or Thymeleaf Spring Security extras (the user name comes from a `@ControllerAdvice` model attribute); CSRF token for HTMX requests from `<meta>` tags | HTMX copied into `static/`; a CDN `<script>`; HTMX 4.x; Thymeleaf Layout Dialect | Dependency version, lockfile and Dependabot cover the script like any other library; no third-party host at run time; 4.x was days old; fewer dependencies for one shared header. |
| ADR-28 | Review queue (M7.2): a server-rendered page at `/review` with sort links (`sort`, `dir` query parameters), read by `pipeline.ReviewQueueReader` in one SQL query over `document` and `decision`, capped at 100 rows | HTMX partial table swaps; client-side sorting; reading through `DocumentDetailsReader` per document; paging | The queue of a single-user tool is short; plain links keep the URL shareable and need no fragment endpoint; one query avoids N+1 reads and keeps the reader to the two tables REV-1 needs. Paging can come later if the queue outgrows 100. |
| ADR-29 | Document page overlay (M7.3): the SVG `viewBox` is the text layer page (its `width`/`height`, read by a JSONB query that leaves the words in Postgres) and the masked PNG is stretched over it, so evidence boxes are drawn in their stored unit; `pii.RedactedPageReader` is the read-only view of `REDACTED_PAGE` rows and blobs for `app`; images go out twice, under `/review/**` (session) and `/api/documents/{id}/pages/{n}/redacted` (Basic) | Scale boxes to image pixels in Java from the render DPI; store page sizes on `blob_ref`; let the browser call `/api/**` with the session; overlay with absolutely positioned `<div>`s | The DPI is config and OCR pages have no DPI, while the text layer page is the boxes' own coordinate space, so no conversion can drift; no schema change; ADR-12 keeps `/api/**` stateless Basic; SVG scales with the image and keeps boxes aligned at any width. |
| ADR-30 | Field corrections and approval (M7.4): corrections are applied by validator field path through the extraction's JSON shape (`extract.FieldCorrections`); `field_correction` gains `extraction_id`, so corrections belong to one extraction; a correction re-runs VAL-1..8 on the corrected extraction and replaces its rule results and decision, the document stays `NEEDS_REVIEW` until `approve` moves it to `REVIEWED`; PII token fields (`invoiceNumber`, `orderNumber`, `originalInvoiceRef`) can't be corrected | Per-field setters in Java; corrections keyed by document only; approval writing a new decision outcome (the `decision` constraint allows the VAL-8 outcomes only); re-tokenizing a typed real value in `pii` | The JSON shape is already the single definition of the extraction (ADR-19), so parsing reuses it and new schema fields need no code; a reprocess must not carry stale corrections onto a new extraction; rule results that match the shown values tell the reviewer whether the edit fixed the check; tokens can't be checked against a masked image and a typed value would be stored in clear. |
| ADR-31 | Label export writes pseudonymized labels (owner decision 2026-11-14, option A, M7.5): label format v1 gains the optional `pseudonymized` flag; exported labels carry the PII stage's tokens for `invoiceNumber`, `orderNumber` and `originalInvoiceRef` and `piiSpans: []`; the eval compares their token fields untokenized and leaves them out of PII recall/precision; the endpoint answers a ZIP of `<sha256>.json` plus `SKIPPED.txt` for documents a valid label can't hold | Detokenized real-value labels written to a git-ignored folder by an `ApplicationRunner` (B, needs a PII-7 spec change); dropping REV-4 (C); label format v2; exporting tokens without a marker | Reviewed documents hold only tokens and the vault is never exported (PII-7, pii.md), so a faithful printed-value label can't come out of the API; without the marker the eval would tokenize tokens again and every token field would mismatch; one optional key keeps every existing label valid. Trade-off: exported labels outlive no `TOKEN_KEYSET` rotation and add nothing to PII metrics. |
| ADR-32 | `TaxType` gains `SERVICE_TAX` (owner decision 2026-12-23, D5): pre-GST service invoices print service tax, which is neither VAT nor CST. Swachh Bharat and Krishi Kalyan cess stay `CESS`. The value is additive, so label format v1 and stored extractions stay valid and the format version doesn't change. VAL-6 treats it as a pre-GST type, like VAT and CST. |
| ADR-33 | The eval tokenizes the printed invoice and order numbers of hand labels itself, with `TOKEN_KEYSET` from its environment, through `pipeline.DocumentNumberTokens` (owner decision 2026-12-23) | The app's eval batch reading the labels and writing their tokens into the result files; `eval` depending on `pii` directly | Keeps ADR-22 and ADR-24 as they are (labels hold printed values, the batch never reads them) and needs no new dependency rule (§4.1 allows `eval` → `pipeline`). A corrected label can be scored again without another paid batch run. Cost: `eval` has the pipeline's libraries on its classpath, and the owner must keep the batch's keyset to score its results. |
| ADR-34 | PII recall and precision are computed in `app`, as a step of their own after the eval batch, which writes counts for the eval to report; the metric moves from `eval` to `pipeline.piiscore`; label text not found on its page counts as missed (owner decisions 2026-12-23) | `eval` reads `text_layer` and `pii_span` over JDBC; scoring inside the batch; reporting unlocated text outside recall | The metric needs the raw page text, which must not leave `app`, and `eval` has no database access (ADR-24, ADR-26). `pipeline` is the only module that may read both `text` and `pii`. A separate step keeps the batch away from labels and lets a corrected label be scored again without another paid batch. Counting unlocated text as missed keeps the recall bias (specs §6.3). Cost: one more owner command. |
| ADR-35 | Leak-check failures are explained by a separate, free `app` step that looks for the document's vault values in the redacted text the model was sent; the leak check itself is unchanged (owner decision 2026-12-23, M5.6) | Store or log the failed answer; add the matched field to the failure; loosen the check for city names or seller data at once | The first M5.6 run failed 6 of 20 documents with `PII_LEAK` and nothing said whether values had leaked. The answer may hold PII, so it stays discarded (PII-6, PII-8). The redacted text is already stored, so the step costs no model call and also covers documents that passed. Limit: a value the model wrote without seeing it is only reported as unexplained |
| ADR-36 | Every copy of a detected value is hidden outside seller data (`CopyFinder`), and the leak check ignores a `PERSON` or `ADDRESS` value that is readable in the seller data the model was sent (owner decision 2026-12-23, M5.6) | Better detectors only; hide copies in seller data too; exempt every type; exempt ordinary words by a list | The leak diagnosis of the first M5.6 run found values hidden in one place and readable in another, in passed documents too, which breaks PII-1. All 6 `PII_LEAK` failures involved NER names or places, most also in seller data, which is not PII (§6.1) and which the extraction needs. Limits: short numbers and state names are not spread, so they stay readable; common words an over-eager detector found are now hidden everywhere (PII precision shows the cost); a buyer value equal to seller data no longer fails the document |
| ADR-37 | The PII scoring step also reports why each expected occurrence was missed, as counts per type and reason; what counts as missed is unchanged (owner decision 2026-12-23, M5.6) | A separate step with its own property; print the missed values; stop counting seller data and state names as missed at once | The recheck after ADR-36 scored 86.9% recall on the 20 labels (target ≥ 99%), and the counts couldn't tell a real leak from text the spec keeps readable. The step already holds the labels, the page text and the spans, so it needs no new command, model call or access to the vault. Limit: the seller reasons rely on the seller tagging itself, so `SELLER_ONLY` is a sign of a mis-tagged block, not proof |
| ADR-38 | The country ("IN", "India") stays readable at the end of an address line and isn't spread by `CopyFinder` (owner decision 2026-12-24, M5.6); a buyer name found under a heading also marks the same address printed again without one | Keep hiding the country; stop spreading two-letter values; one rule per invoice template | Once right-aligned blocks were found, recall rose from 86.9% to 98.0% but precision fell from 75.0% to 59.7%: 66 of 171 wrong spans were two-letter address spans, the "IN" under each address and copies of it in ordinary text. The country identifies nobody on Indian invoices. The repeated address is wrapped differently, so it is no copy of the labelled one. Limit: a line right under a name that stands alone is hidden even if it isn't an address (recall bias) |
| ADR-39 | The company footer ("Registered Office" with its contact lines), the "For ..." line above "Authorized Signatory" and "Ship From" blocks are seller data; `PERSON` and `ADDRESS` spans are cut at seller data instead of being hidden whole (owner decision 2026-12-24, M5.6) | Keep hiding them; leave them readable without the leak-check exemption of ADR-36; hide crossing spans whole | Precision was 76.3% on the 20 labels. Of the 81 wrong spans, about 36 were in footers and signature lines, and about 10 ran from the seller's address into the buyer's, because side-by-side columns interleave in the text. Seller details are not PII (§6.1). Limits: a buyer name or place that is also in these parts no longer fails the leak check; a buyer line mistaken for seller data would become readable, so the rules need a fixed heading or caption, and a part that holds the buyer's name, contact details or address parts is never seller data, nor is any such part when a buyer block shows no sure name (fail closed). A "Ship From" block shows no company name, so only its heading and the absence of buyer details speak for it: a second address of the buyer there, with no name, would stay readable |
| ADR-40 | The eval compares `sellerAddress` without punctuation, spacing or a country ("IN", "India") at the end; every word and number must still match, in order, and two numbers are never joined (owner decision 2026-12-24, M5.6) | Keep the exact match; count shared words above a threshold; also ignore a seller name in front | In the M5.6 run 17 of 20 addresses counted as wrong, but 7 differed only in punctuation or spacing and up to 4 only in the country. A threshold would hide missing words, and a seller name in the address is a real difference. Accuracy figures from before and after this change aren't comparable |
| ADR-41 | Auto-approval starts at a score of 0.80 instead of 0.85, and three checks send a document to review whatever its score: several invoices in one PDF, hidden personal data in the seller address, reverse charge read with less confidence than the threshold. Differing document classes also always go to review. VAL-4 accepts the GSTIN of an overseas digital supplier (99, year, country code, serial number) with a valid check character, and VAL-5 treats its supplies as inter-state (owner decision 2026-12-24, M5.8) | Only lower the threshold; 0.75 with the same checks; leave out `buyerState` from the score | On the M5.6 baseline 0.85 approved 3 of 20 (1 wrong) and 0.80 alone 8 (3 wrong); with the checks and the GSTIN fix the estimate is 7 (1 wrong). 0.75 would approve 9 (1 wrong), but with 20 documents that is too close a fit. Code 99 ("Other Country") and the single all-India IGST registration are in government sources; the layout of the number is only in third-party guides (checked 2026-12-24), backed by valid check characters on 3 labelled invoices. Limits: invoices on the same page, or whose numbers the PII stage missed, aren't noticed; the rates are estimates from stored scores until the next model run |
| ADR-42 | Public samples are made by a start-up step that redacts the stored documents again, keeps only recognized words on a blank page and hides hand-labelled PII too; it writes to a git-ignored review folder and the owner publishes (M8.1). Replaces the planned `POST /api/samples/publish` | Publish the PII stage's redacted PDFs; an endpoint that writes the committed folder; mask QR codes with a detector | The PII stage masks words only, so a QR code or barcode could still hold an order number, and its stored output may come from older rules. A detector can miss a code; copying only known words can't. A published file can't be taken back, so the export never writes to the committed folder. Cost: samples lose table lines, logos and signatures |
| ADR-43 | Page images reach a model only for `VISION`/`HYBRID`, rebuilt from the text layer's readable words on a white page; the M5.7 image comparison uses `HYBRID`, not `VISION` (owner decision 2026-12-26). | Mask codes with a detector; send the masked pages as they are; draw tokens onto the masks for `VISION` | Masks cover words only, so a QR code could carry an invoice number to a remote model (PII-1). A detector can miss a code; copying known words can't. Cost: the model loses table lines and logos, and any text the text layer missed. `TEXT` runs no longer read images at all |
| ADR-44 | A block without a "Sold By" label, left of a buyer heading and starting with a company name, is seller data if the buyer's name is known and nothing in the block matches the buyer (M8.1) | Add that company's name to the seller labels; keep hiding such blocks | On 1 of the 20 labelled invoices the seller's address and PAN were hidden as the buyer's, so the model couldn't read them and its sample was refused. A fixed name helps one company and would count anywhere on the page. Checked 2026-12-27 without a model: the redacted sample PDFs of the other 19 invoices stayed identical |
| ADR-45 | Public samples hide the PAN and GSTIN of sellers who are persons (owner decision 2026-12-27, M8.1) | Publish them, as seller details aren't PII (spec §6.1); hide every seller's tax IDs | A person's PAN is their own tax ID and a GSTIN contains it; the invoice reader needs neither to follow a sample. The pipeline itself still extracts them. Cost: those samples can't show extraction of the two fields |
| ADR-46 | Accept `{"value": null}` for a field the document lacks, as `null` (M8.4) | A schema with nullable fields, a new prompt version, keep the repair retry | The generated schema marks every field as a required object, so models answer absent optional fields this way and each such document cost a second paid call. Changing the schema or prompt changes every answer and needs a new comparison; this changes no value. A required field without a value is still rejected |
| ADR-47 | An amount the invoice doesn't print (`subtotal`, `totalTax`, a line's `unitPrice`, `quantity`, `netAmount`) is `null` and sends the document to review (owner decision 2026-12-27, M8.4) | Ask the model again (before), make every required field optional | The prompt asks for null, so rejecting it cost a second paid call and invited an invented amount. Fields every invoice prints stay mandatory: a missing one more likely means the model overlooked it. Cost: an overlooked "if printed" amount is no longer asked for again, only reviewed |

---

## 17. Open questions

| # | Question |
|---|----------|
| A1 | ~~Confirm Boot 4 compatibility of Spring AI, JobRunr, springdoc and DJL at scaffold time.~~ Resolved 2026-10-28 (M0.1): all compatible; see ADR-01. |
| A2 | ~~Which NER model (size vs Indian-name recall)? Benchmark two candidates on the PII label set.~~ Resolved 2026-10-28 (M2.8): `onnx-community/distilbert-NER-ONNX` (int8 DistilBERT, CoNLL-03), PERSON word recall 88.7% / precision 91.3% on synthetic Indian names vs 81.0% / 96.6% for the multilingual DistilBERT; see ADR-15. Re-measure on the owner's labelled set (M5). |
| A3 | Which LLMs to compare in the first eval (spec R6)? |
| A4 | Does Hindi text appear often enough to need the `hin` OCR language? |
| A5 | Is the vision strategy accurate enough on redacted images, given masked regions may confuse layout understanding? |
