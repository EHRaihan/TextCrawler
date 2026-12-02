"""Offline end-to-end test against a tiny local website (no internet needed).

Covers: single page (Case A), sub-link hub with a 2-page chapter (Case B hub),
"Next part" chain (Case B pagination), noise removal, queue ordering,
TOC/outline, AES-256 encryption, and scratch wiping.

    python tests/smoke_test.py
"""

import http.server
import io
import sys
import tempfile
import threading
from functools import partial
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from pypdf import PdfReader  # noqa: E402

from linkbinder.models import Settings  # noqa: E402
from linkbinder.pipeline import run_job  # noqa: E402
from linkbinder.security.scratch import ScratchSpace  # noqa: E402

NOISE = """
<header class="site-header"><nav><a href="/">Home</a> <a href="/about">About</a></nav></header>
<aside class="sidebar"><h3>Popular</h3><ul><li><a href="/x">SIDEBAR_JUNK one</a></li><li><a href="/y">two</a></li></ul></aside>
<div class="advertisement">ADVERT_JUNK buy now</div>
<footer class="site-footer">FOOTER_JUNK &copy; 2026</footer>
<script>var TRACKER_JUNK = 1;</script>
"""


def page(title, body, extra=""):
    return f"""<!doctype html><html><head><meta charset="utf-8"><title>{title} | Demo Site</title></head>
<body>{NOISE}<main><article><h1>{title}</h1>{body}</article>{extra}</main>
<div id="comments" class="comments">COMMENT_JUNK great post</div></body></html>"""


def para(tag, n=6):
    return "".join(f"<p>{tag} paragraph {i}: Lorem ipsum dolor sit amet, consectetur adipiscing elit, "
                   f"sed do <b>eiusmod</b> tempor <i>incididunt</i> ut labore et dolore magna aliqua. "
                   f"Curly “quotes” and café — fine.</p>" for i in range(1, n + 1))


SITE = {
    "/single.html": page("Standalone Essay", para("ESSAY") + "<ul><li>first point</li><li>second point</li></ul>"),
    "/story/index.html": page("The Long Story", "<p>A short blurb about the story.</p>"
                              "<ol class='chapters'><li><a href='ch1.html'>Chapter 1: Arrival</a></li>"
                              "<li><a href='ch2.html'>Chapter 2: Departure</a></li>"
                              "<li><a href='ch3.html'>Chapter 3: Return</a></li></ol>"),
    "/story/ch1.html": page("Chapter 1: Arrival", para("CH1"),
                            "<div class='chapter-nav'><a href='ch2.html'>Next Chapter</a></div>"),
    "/story/ch2.html": page("Chapter 2: Departure", para("CH2A"),
                            "<div class='pagination'><a href='ch2.html?page=2'>Next page</a></div>"),
    "/story/ch2.html?page=2": page("Chapter 2: Departure", para("CH2B", 3),
                                   "<div class='chapter-nav'><a href='ch3.html'>Next Chapter</a></div>"),
    "/story/ch3.html": page("Chapter 3: Return", para("CH3")),
    "/serial/part-1.html": page("Serial - Part 1", para("SER1"),
                                "<div class='post-nav'><a href='part-2.html'>Next Part »</a></div>"),
    "/serial/part-2.html": page("Serial - Part 2", para("SER2"),
                                "<div class='post-nav'><a href='part-3.html'>Next Part »</a></div>"),
    # Text only appears after JavaScript runs (like most modern sites).
    "/jsapp.html": """<!doctype html><html><head><title>JS App</title></head><body><div id="root"></div>
<script src="/a.js"></script><script src="/b.js"></script><script>
setTimeout(function(){var r=document.getElementById('root');var h='<article><h1>Rendered By Script</h1>';
for(var i=1;i<=8;i++){h+='<p>JSONLY paragraph '+i+': this text exists only after JavaScript runs, '
+'so a plain HTTP fetch sees an empty page shell.</p>';}r.innerHTML=h+'</article>';},600);
</script></body></html>""",
    "/a.js": "", "/b.js": "",
    "/serial/part-3.html": page("Serial - Part 3", para("SER3"),
                                "<div class='post-nav'><a href='part-1.html'>Back to start</a></div>"),
}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = SITE.get(self.path)
        if body is None:
            self.send_response(404)
            self.end_headers()
            return
        data = body.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


def main() -> int:
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    # Deliberately not alphabetical: output must follow queue order.
    urls = [f"{base}/serial/part-1.html", f"{base}/single.html", f"{base}/story/index.html"]

    out_dir = Path(tempfile.mkdtemp(prefix="linkbinder_test_"))
    settings = Settings(delay=0, retries=1, timeout=10, js_mode="never", doc_title="Smoke Test",
                        toc_include_parts=True, password="correct horse", output_dir=str(out_dir))
    scratch = ScratchSpace()
    scratch.subdir("probe")  # make sure wipe has something to remove
    scratch_path = scratch.path
    logs = []
    pdf = run_job(urls, settings, scratch, logs.append, lambda *a: None, threading.Event())
    print("\n".join(logs))

    reader = PdfReader(io.BytesIO(pdf.read_bytes()))
    assert reader.is_encrypted, "PDF should be encrypted"
    assert reader.decrypt("wrong") == 0, "wrong password must fail"
    assert reader.decrypt("correct horse") != 0, "right password must work"
    text = "\n".join(p.extract_text() or "" for p in reader.pages)
    squashed = " ".join(text.split())

    order = ["SER1 paragraph 1", "SER2 paragraph 1", "SER3 paragraph 1", "ESSAY paragraph 1",
             "CH1 paragraph 1", "CH2A paragraph 1", "CH2B paragraph 1", "CH3 paragraph 1"]
    positions = [squashed.find(m) for m in order]
    missing = [m for m, p in zip(order, positions) if p < 0]
    assert not missing, f"missing content: {missing}"
    assert positions == sorted(positions), f"content out of order: {list(zip(order, positions))}"
    for junk in ("SIDEBAR_JUNK", "ADVERT_JUNK", "FOOTER_JUNK", "TRACKER_JUNK", "COMMENT_JUNK"):
        assert junk not in squashed, f"noise leaked into PDF: {junk}"
    assert squashed.count("CH1 paragraph 1") == 1, "chapter duplicated"
    assert "Contents" in squashed
    outline = [o.title for o in reader.outline if not isinstance(o, list)]
    assert len(outline) == 3, f"expected 3 top-level bookmarks, got {outline}"
    assert not scratch_path.exists(), "scratch folder was not wiped"

    print(f"\nOK - {len(reader.pages)} pages, outline: {outline}\nPDF: {pdf}")
    server.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
