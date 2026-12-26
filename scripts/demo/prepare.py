#!/usr/bin/env python3
"""Prepares the demo's input from three published samples (data/samples-redacted/).

The samples are irreversibly redacted, so their black boxes hold nothing the PII gate could find.
This prints a made-up buyer name, order number and invoice number into some of the boxes, and
writes an order history that fits them. Nothing here comes from a real person or order.

It also writes the answers of the stand-in model: each sample's approved JSON, with one planted
mistake to correct in the review UI (WRONG_TOTAL).

Usage: prepare.py <output folder>    (needs Pillow and poppler's pdftoppm)
"""

import csv
import json
import pathlib
import re
import subprocess
import sys

from PIL import Image, ImageDraw, ImageFont

ROOT = pathlib.Path(__file__).resolve().parents[2]
DPI = 200
BLACK = 40

# Sample, made-up order and invoice number, and a point (in PDF points) inside each box to fill.
INVOICES = [
    ("06", "999-0000001-0000001", "DEMO-1001",
     {"order": (183, 362), "invoice": (506, 362),
      "names": [((496, 121), (536, 121)), ((486, 240), (526, 240))]}),
    ("10", "999-0000002-0000002", "DEMO-1002",
     {"order": (183, 362), "invoice": (506, 362),
      "names": [((511, 121), (541, 121)), ((506, 240), (538, 240))]}),
    ("14", "999-0000003-0000003", "DEMO-1003",
     {"order": (183, 321), "invoice": (521, 321),
      "names": [((486, 121), (536, 121)), ((480, 227), (529, 227))]}),
]
BUYER = ("Asha", "Demo")

# The stand-in model swaps two digits of this sample's grand total (5310.00).
WRONG_TOTAL = ("10", "5130.00")

# Lines of that sample's text the stand-in cites as evidence, so the review UI can mark them.
EVIDENCE = {"sellerName": 4, "orderNumber": 20, "invoiceNumber": 20, "invoiceDate": 22,
            "grandTotal": 27, "amountInWords": 29}

# Order ID, date, product, total. The third total differs from its invoice (349.00) and the last
# order has no invoice, so the report shows more than matches.
ORDERS = [
    ("999-0000001-0000001", "2023-10-14", "Garbage bags", "269.00"),
    ("999-0000002-0000002", "2020-08-01", "Infrared thermometer", "5310.00"),
    ("999-0000003-0000003", "2019-05-19", "Watch", "399.00"),
    ("999-0000004-0000004", "2023-11-02", "Desk lamp", "799.00"),
]


def box_at(page, point):
    """The black box around a point: walks outwards while the pixels stay black."""
    x, y = (round(v * DPI / 72) for v in point)
    if page.getpixel((x, y)) > BLACK:
        sys.exit(f"no black box at {point}: has the sample changed?")
    left, right, top, bottom = x, x, y, y
    while page.getpixel((left - 1, y)) <= BLACK:
        left -= 1
    while page.getpixel((right + 1, y)) <= BLACK:
        right += 1
    while page.getpixel((x, top - 1)) <= BLACK:
        top -= 1
    while page.getpixel((x, bottom + 1)) <= BLACK:
        bottom += 1
    return left, top, right, bottom


def fill(page, point, text):
    """Replaces a black box with black text on white, as large as fits."""
    left, top, right, bottom = box_at(page, point)
    draw = ImageDraw.Draw(page)
    draw.rectangle((left - 1, top - 1, right + 1, bottom + 1), fill=255)
    size = bottom - top
    while size > 8 and draw.textlength(text, font=ImageFont.load_default(size)) > right - left - 4:
        size -= 1
    draw.text((left + 2, (top + bottom) // 2), text, fill=0,
              font=ImageFont.load_default(size), anchor="lm")


def prepare(sample, order, invoice, boxes, out):
    source = ROOT / f"data/samples-redacted/sample-{sample}.pdf"
    image = out / f"invoice-{sample}"
    subprocess.run(
        ["pdftoppm", "-r", str(DPI), "-gray", "-singlefile", str(source), str(image)], check=True)
    with Image.open(f"{image}.pgm") as opened:
        page = opened.convert("L")
    fill(page, boxes["order"], order)
    fill(page, boxes["invoice"], invoice)
    for points in boxes["names"]:
        for point, word in zip(points, BUYER):
            fill(page, point, word)
    page.save(f"{image}.pdf", resolution=DPI, quality=95)
    pathlib.Path(f"{image}.pgm").unlink()


def field(value, confidence=0.95):
    return None if value is None else {"value": value, "confidence": confidence, "source": "LLM"}


def answer(sample):
    """The sample's approved JSON in the shape the model answers with (architecture.md 6.5)."""
    path = ROOT / f"data/samples-redacted/sample-{sample}.json"
    expected = json.loads(path.read_text())["fields"]
    result = {name: field(value) for name, value in expected.items() if name != "lineItems"}
    # The app made these tokens from the printed numbers; like a model, the stub copies them.
    for name, kind in (("orderNumber", "ORDER_NUMBER"), ("invoiceNumber", "INVOICE_NUMBER")):
        result[name] = field("{{regexExtract request.body '%s_[A-Z0-9]+'}}" % kind)
    if sample == WRONG_TOTAL[0]:
        result["grandTotal"] = field(WRONG_TOTAL[1])
        for name, line in EVIDENCE.items():
            result[name]["evidence"] = {"page": 1, "lineRefs": [f"p1:l{line}"]}
    result["lineItems"] = [
        {name: [{k: field(v) for k, v in tax.items()} for tax in value]
         if name == "taxLines" else field(value) for name, value in item.items()}
        for item in expected["lineItems"]]
    return expected["sellerName"], result


def write_answers(folder):
    folder.mkdir(parents=True, exist_ok=True)
    for sample, *_ in INVOICES:
        seller, result = answer(sample)
        mapping = {
            "request": {"method": "POST", "url": "/api/chat",
                        "bodyPatterns": [{"contains": seller}]},
            "response": {
                "status": 200, "fixedDelayMilliseconds": 800,
                "headers": {"Content-Type": "application/json"},
                "transformers": ["response-template"],
                "jsonBody": {
                    "model": "demo-stub", "done": True,
                    "message": {"role": "assistant", "content": json.dumps(result)},
                    "prompt_eval_count": 0, "eval_count": 0}}}
        (folder / f"sample-{sample}.json").write_text(json.dumps(mapping, indent=2))


def write_orders(path):
    """Uses the RETAIL layout of the mapping file, whose header must match exactly."""
    retail = (ROOT / "config/order-history-mapping.yml").read_text().split("- file:")[1]
    header = re.findall(r'- name: "(.*)"', retail)
    with path.open("w", newline="") as file:
        rows = csv.DictWriter(file, header, restval="")
        rows.writeheader()
        for order, date, product, total in ORDERS:
            rows.writerow({"Order ID": order, "Order Date": date, "Product Name": product,
                           "Original Quantity": "1", "Total Amount": total})


def main():
    out = pathlib.Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    Image.init()  # loads the JPEG support that saving a PDF needs
    for sample, order, invoice, boxes in INVOICES:
        prepare(sample, order, invoice, boxes, out)
    write_orders(out / "orders.csv")
    write_answers(out / "wiremock/mappings")


if __name__ == "__main__":
    main()
