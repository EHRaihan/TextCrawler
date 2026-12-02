"""Built-in diagnostics:  LinkBinder.exe --selftest report.txt

Checks, inside the packaged app, that HTML parsing, extraction, PDF layout and
AES-256 encryption all work on this machine. No network access is used.
"""

import io
import os
import tempfile
import traceback
from pathlib import Path


def run_selftest(report_path: str) -> int:
    lines = []
    ok = True

    def check(name, fn):
        nonlocal ok
        try:
            lines.append(f"PASS  {name}: {fn()}")
        except Exception:
            ok = False
            lines.append(f"FAIL  {name}\n{traceback.format_exc()}")

    from .core import document

    check("HTML parser", lambda: document.PARSER + ("" if document.HAVE_LXML else " (lxml unavailable; XPath disabled)"))

    def extraction():
        from .core.document import Document
        from .core.extractor import extract
        html = ("<html><head><title>T | Site</title></head><body><nav><a href='/'>Home NAVJUNK</a></nav>"
                "<article><h1>Hello</h1>" + "<p>Body text with <b>bold</b>, enough words to count.</p>" * 12
                + "</article><footer>FOOTJUNK</footer></body></html>")
        ex = extract(Document("https://example.com/a", html))
        text = " ".join(b.text for b in ex.blocks)
        assert ex.title == "Hello" and "NAVJUNK" not in text and "FOOTJUNK" not in text and "<b>bold</b>" in text
        return f"{len(ex.blocks)} blocks"

    check("Extraction", extraction)

    def crypto():
        from pypdf._crypt_providers import crypt_provider
        assert crypt_provider[0] != "local_crypt_fallback", "no AES provider"
        return f"{crypt_provider[0]} {crypt_provider[1]}"

    check("AES provider", crypto)

    def pdf():
        from pypdf import PdfReader
        from .models import Block, ItemResult, Part, Settings
        from .pdf.fonts import get_fonts
        from .pdf.generator import build_pdf
        items = [ItemResult(url="https://example.com", title="Test “Ünïcode”",
                            parts=[Part(title="P", url="u", blocks=[Block("p", "Hello <i>world</i> café")])])]
        out = Path(tempfile.mkdtemp(prefix="linkbinder_selftest_")) / "t.pdf"
        build_pdf(items, out, Settings(password="pw-123456"))
        r = PdfReader(io.BytesIO(out.read_bytes()))
        assert r.is_encrypted and r.decrypt("pw-123456") != 0
        assert "café" in r.pages[-1].extract_text()
        out.unlink()
        out.parent.rmdir()
        f = get_fonts()
        return f"{len(r.pages)} pages, encrypted, fonts={f.body}/{f.head} unicode={f.unicode_body}"

    check("PDF + encryption", pdf)

    def browser():
        from .core import headless
        if not headless.find_browser():
            try:
                import playwright  # noqa: F401
            except ImportError:
                return "no Edge/Chrome found (static pages only)"
        import http.server
        import threading
        from .core.document import Document
        from .core.extractor import extract
        from .core.fetcher import Fetcher
        from .models import Settings
        from .security.scratch import ScratchSpace

        page = (b"<!doctype html><html><body><div id='root'></div><script>setTimeout(function(){"
                b"document.getElementById('root').innerHTML='<article><h1>JS</h1>'+"
                b"'<p>JSRENDERED text that only exists after scripts run, long enough to count.</p>'.repeat(6)"
                b"+'</article>';},500);</script></body></html>")

        class H(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.end_headers()
                self.wfile.write(page)

            def log_message(self, *a):
                pass

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        scratch = ScratchSpace()
        f = Fetcher(Settings(delay=0, js_mode="always", retries=0), scratch, lambda m: None, threading.Event())
        try:
            p = f.fetch(f"http://127.0.0.1:{srv.server_address[1]}/")
            text = " ".join(b.text for b in extract(Document(p.final_url, p.html)).blocks)
            assert p.rendered and "JSRENDERED" in text, "JavaScript content was not rendered"
        finally:
            f.close()
            scratch.wipe()
            srv.shutdown()
        used = headless.find_browser()
        return f"rendered a JavaScript page with {os.path.basename(used) if used else 'Playwright'}"

    check("JS rendering", browser)

    lines.append("RESULT: " + ("ALL PASSED" if ok else "FAILURES"))
    Path(report_path).write_text("\n".join(lines), encoding="utf-8")
    return 0 if ok else 1
