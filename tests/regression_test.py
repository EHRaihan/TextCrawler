"""Regression tests for problems found on real sites (offline, local fixture server).

- A Wikipedia-style article whose references are full of ISBN links must stay ONE page
  (it was mistaken for a 15-part series and the app hit Special: pages -> HTTP 429).
- robots.txt is respected for discovered pages.
- A site that keeps answering HTTP 429 is flagged and the crawl stops early.

    python tests/regression_test.py
"""

import http.server
import sys
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tests"))

from smoke_test import page, para  # noqa: E402

from linkbinder.core.crawler import Crawler  # noqa: E402
from linkbinder.models import Settings  # noqa: E402
from linkbinder.security.scratch import ScratchSpace  # noqa: E402

refs = "".join(f"<li><cite>A book. <a href='/wiki/Special:BookSources/978-0-7546-34{i}-1'>978-0-7546-34{i}-1</a>"
               f"</cite></li>" for i in range(1, 16))
SITE = {
    "/wiki/Cruiser": page("Chilean cruiser", para("WIKI", 14) +
                          f"<h2>References</h2><div class='reflist'><ol class='references'>{refs}</ol></div>"),
    "/robots.txt": "User-agent: *\nDisallow: /private/\n",
    "/rb/index.html": page("Robots Book", "<p>Index.</p><ol><li><a href='/rb/ch1.html'>Chapter 1: One</a></li>"
                                          "<li><a href='/private/ch2.html'>Chapter 2: Two</a></li>"
                                          "<li><a href='/rb/ch3.html'>Chapter 3: Three</a></li></ol>"),
    "/rb/ch1.html": page("Chapter 1: One", para("RB1")),
    "/private/ch2.html": page("Chapter 2: Two", para("RB2")),
    "/rb/ch3.html": page("Chapter 3: Three", para("RB3")),
    "/limited/index.html": page("Limited Book", "<p>Index.</p><ol>" + "".join(
        f"<li><a href='/limited/ch{i}.html'>Chapter {i}: Limited</a></li>" for i in range(1, 6)) + "</ol>"),
}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/limited/ch"):
            self.send_response(429)
            self.send_header("Retry-After", "0")
            self.end_headers()
            return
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


def crawl(urls, **kw):
    s = Settings(delay=0, retries=0, timeout=10, js_mode="never", **kw)
    logs = []
    c = Crawler(s, ScratchSpace(), logs.append, lambda *a: None, threading.Event())
    try:
        return c.run(urls), c.warnings, logs
    finally:
        c.close()


def main() -> int:
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{srv.server_address[1]}"

    items, _, _ = crawl([f"{base}/wiki/Cruiser"])
    assert len(items[0].parts) == 1, f"ISBN links became parts: {[p.title for p in items[0].parts]}"
    print("OK  Wikipedia-style article stays one page")

    items, _, logs = crawl([f"{base}/rb/index.html"])
    assert [p.title for p in items[0].parts] == ["Chapter 1: One", "Chapter 3: Three"], [p.title for p in items[0].parts]
    assert any("robots.txt" in line for line in logs)
    items, _, _ = crawl([f"{base}/rb/index.html"], respect_robots=False)
    assert len(items[0].parts) == 3
    print("OK  robots.txt respected (and can be turned off)")

    items, warnings, _ = crawl([f"{base}/limited/index.html"])
    assert len(items[0].parts) < 5, len(items[0].parts)
    assert any("429" in w for w in warnings), warnings
    print("OK  HTTP 429 site flagged and stopped early")

    srv.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
