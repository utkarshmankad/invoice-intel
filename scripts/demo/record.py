#!/usr/bin/env python3
"""Records docs/images/demo.gif from the running demo stack (scripts/demo/demo.sh up).

Every frame is real: the terminal frames show what demo.sh printed, the others are screenshots of
the review UI. Only the captions and the terminal window are drawn by this script. Run it on a
fresh stack, since a document can be approved only once.

Needs Playwright for Python with Chromium, and ffmpeg.
"""

import html
import pathlib
import re
import subprocess
import tempfile

from playwright.sync_api import sync_playwright

ROOT = pathlib.Path(__file__).resolve().parents[2]
BASE = "http://127.0.0.1:8090"
OUT = ROOT / "docs/images/demo.gif"
SIZE = {"width": 1200, "height": 750}
CAPTION_HEIGHT = 50
WRONG, RIGHT = "5130", "5310.00"

INTRO = """Real invoices, irreversibly redacted (data/samples-redacted)
Made-up buyer, order numbers and order history

The model's answers are replayed from the samples' approved
JSON, with one mistake planted for the review step"""

PAGE = """<body style="margin:0;background:#111827;font:25px/1.7 Menlo,monospace;color:#e5e7eb">
<pre style="margin:0;padding:28px;font:inherit;white-space:pre-wrap">%s</pre></body>"""
CAPTION = """<body style="margin:0;height:%dpx;display:flex;align-items:center;padding:0 24px;
background:#1d4ed8;color:#fff;font:600 19px system-ui">%%s</body>""" % CAPTION_HEIGHT


def password():
    text = (ROOT / "build/demo/credentials.env").read_text()
    return re.search(r"APP_ADMIN_PASSWORD='(.*)'", text).group(1)


def demo(command):
    done = subprocess.run(["scripts/demo/demo.sh", command], cwd=ROOT, text=True,
                          capture_output=True, check=True)
    return done.stdout.rstrip()


class Recorder:
    def __init__(self, browser, folder):
        self.folder = folder
        self.frames = []
        self.app = browser.new_page(
            viewport={"width": SIZE["width"], "height": SIZE["height"] - CAPTION_HEIGHT})
        self.terminal = browser.new_page(viewport=self.app.viewport_size)
        self.caption = browser.new_page(
            viewport={"width": SIZE["width"], "height": CAPTION_HEIGHT})
        self.lines = ""

    def shot(self, page, caption, seconds):
        n = len(self.frames)
        self.caption.set_content(CAPTION % html.escape(caption))
        self.caption.screenshot(path=self.folder / f"{n}-caption.png")
        page.screenshot(path=self.folder / f"{n}-page.png")
        frame = self.folder / f"{n}.png"
        subprocess.run(
            ["ffmpeg", "-loglevel", "error", "-i", self.folder / f"{n}-caption.png",
             "-i", self.folder / f"{n}-page.png", "-filter_complex", "vstack", frame], check=True)
        self.frames.append((frame, seconds))

    def run(self, command, caption):
        prompt = f"$ scripts/demo/demo.sh {command}"
        self.terminal.set_content(PAGE % html.escape(prompt))
        self.shot(self.terminal, caption, 1.5)
        output = demo(command)
        self.terminal.set_content(PAGE % html.escape(f"{prompt}\n{output}"))
        self.shot(self.terminal, caption, 5)

    def save(self):
        listing = self.folder / "frames.txt"
        lines = [f"file '{frame}'\nduration {seconds}" for frame, seconds in self.frames]
        listing.write_text("\n".join([*lines, f"file '{self.frames[-1][0]}'"]))
        subprocess.run(
            ["ffmpeg", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", listing,
             "-filter_complex", "split[a][b];[a]palettegen=max_colors=96:stats_mode=full[p];"
             "[b][p]paletteuse=dither=none", "-fps_mode", "passthrough", OUT], check=True)


def record(rec):
    app = rec.app
    rec.terminal.set_content(PAGE % html.escape(INTRO))
    rec.shot(rec.terminal, "Invoice Intel: upload, review, reconciliation", 6)
    rec.run("upload", "1. Upload: names and numbers are replaced before the model sees the text")

    app.goto(f"{BASE}/login")
    app.fill("input[name=username]", "admin")
    app.fill("input[name=password]", password())
    app.click("button[type=submit]")
    app.goto(f"{BASE}/review")
    rec.shot(app, "2. Review: only the invoice whose amounts don't add up needs a person", 4)

    app.click("main a[href*='/review/']")
    rec.shot(app, "The failed checks say what to look at; personal data stays covered", 6)

    total = app.locator(".field-row[data-field=grandTotal] input")
    assert total.input_value().startswith(WRONG), "the planted mistake is missing"
    total.scroll_into_view_if_needed()
    total.focus()
    rec.shot(app, "The planted mistake: 5130 instead of 5310", 4)
    total.fill(RIGHT)
    rec.shot(app, "Correct the total, save, and approve", 3)
    app.click("text=Save corrections")
    app.click("button.approve")
    app.wait_for_load_state()
    rec.shot(app, "Approved after the correction", 3)

    rec.run("reconcile", "3. Reconciliation: invoices against the order history")


def main():
    OUT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as folder, sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        rec = Recorder(browser, pathlib.Path(folder))
        record(rec)
        rec.save()
        browser.close()
    print(f"{OUT.relative_to(ROOT)}: {OUT.stat().st_size // 1024} KB")


if __name__ == "__main__":
    main()
