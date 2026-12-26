# Demo: upload, review, reconciliation

![Demo of upload, review and reconciliation](images/demo.gif)

The demo runs the whole app on three of the [published samples](../data/samples-redacted).

## What is real and what isn't

| Part | In the demo |
|------|-------------|
| Invoices | Real, irreversibly redacted (samples 06, 10 and 14) |
| Buyer name, order and invoice numbers | Made up, and printed into the samples' black boxes so the PII gate has something to find |
| Order history | Made up to fit the three invoices, plus one order without an invoice |
| OCR, PII gate, validation, review and reconciliation | The app's normal code |
| The model's answers | **Replayed** from the samples' approved JSON by a stand-in. One mistake is planted |

So the demo shows how the app handles documents, not how well a model reads them. For measured
accuracy, see the results in the [README](../README.md).

## Run it

You need Docker, Python 3 with Pillow 10.1 or later, `pdftoppm` (poppler) and `jq`. The first start
builds the app image, which takes several minutes.

1. Start the demo's own stack. It has a separate database, storage and passwords, and listens on
   port 8090, so it doesn't touch the data of `make up run`.

   ```bash
   scripts/demo/demo.sh up
   ```

2. Upload the three invoices. Two are approved automatically and one needs review.

   ```bash
   scripts/demo/demo.sh upload
   ```

3. Open <http://127.0.0.1:8090/review> and sign in as `admin`. The password is
   `APP_ADMIN_PASSWORD` in `build/demo/credentials.env`.

4. Open the document. The checks report that the total, 5130.00, fits neither the subtotal plus tax
   nor the amount in words. Change `grandTotal` to `5310.00`, choose **Save corrections**, then
   **Approve**.

5. Import the order history and reconcile.

   ```bash
   scripts/demo/demo.sh reconcile
   ```

   | Result | Why |
   |--------|-----|
   | `MATCHED`, twice | Invoice and order agree, one of them only because of the correction |
   | `AMOUNT_MISMATCH`, -50.00 | The invoice says 349.00, the made-up order 399.00 |
   | `ORDER_WITHOUT_INVOICE` | No invoice was uploaded for this order |

6. Remove the stack and its data.

   ```bash
   scripts/demo/demo.sh down
   ```

## Record the GIF again

`python3 scripts/demo/record.py` does steps 2 to 5 on a freshly started stack and writes
`docs/images/demo.gif`. It also needs Playwright for Python with Chromium, and ffmpeg.
