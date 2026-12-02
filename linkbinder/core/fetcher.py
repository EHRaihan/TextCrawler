"""HTTP fetching with polite delays, retries, and JavaScript rendering.

Static pages are fetched with ``requests``. Pages that need JavaScript are
rendered by, in order of preference: a renderer supplied by the host app
(Android WebView), the Edge/Chrome already installed on the computer run
headless (see headless.py; no extra libraries), or Playwright if a developer
has it installed. Browser profiles live in the wiped scratch folder.
"""

import random
import re
import urllib.robotparser
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

import requests
from bs4 import UnicodeDammit

from ..models import Settings
from ..security.scratch import ScratchSpace
from . import headless
from .document import make_soup
from .urls import host_key
from urllib.parse import urlsplit

RETRY_STATUS = {408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 524}

# Flags that stop Chromium-based browsers from phoning home while we render.
_PRIVATE_BROWSER_ARGS = [
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-background-networking",
    "--disable-component-update",
    "--disable-domain-reliability",
    "--disable-sync",
    "--disable-client-side-phishing-detection",
    "--disable-default-apps",
    "--disable-extensions",
    "--metrics-recording-only",
    "--disable-breakpad",
    "--disable-features=OptimizationHints,MediaRouter,Translate,AutofillServerCommunication",
]


class Cancelled(Exception):
    pass


class FetchError(Exception):
    pass


class BrowserUnavailable(Exception):
    pass


class RateLimited(FetchError):
    """The site kept answering HTTP 429 'Too Many Requests' even after slowing down."""

    def __init__(self, host: str):
        super().__init__(f"{host} is refusing requests (HTTP 429 Too Many Requests)")
        self.host = host


@dataclass
class Page:
    url: str
    final_url: str
    html: str
    rendered: bool = False


def looks_js_dependent(html: str) -> bool:
    """Heuristic: very little visible text but a JS app shell / many scripts."""
    if not html:
        return True
    soup = make_soup(html)
    scripts = len(soup.find_all("script"))
    for t in soup.find_all(["script", "style", "noscript", "template"]):
        t.decompose()
    body = soup.body or soup
    text_len = len(body.get_text(" ", strip=True))
    if text_len >= 600:
        return False
    shell = bool(soup.find(id=re.compile(r"^(root|app|__next|__nuxt|svelte|main-app)$", re.I)))
    return shell or scripts >= 3 or text_len < 150


class Fetcher:
    def __init__(
        self,
        settings: Settings,
        scratch: ScratchSpace,
        log: Callable[[str], None],
        cancel_event: threading.Event,
        renderer: Optional[Callable[[str, float], tuple]] = None,
    ):
        # ``renderer(url, timeout) -> (final_url, html)`` lets a host app supply its own
        # JavaScript-capable engine (e.g. Android's WebView) instead of Playwright.
        self.renderer = renderer
        self.settings = settings
        self.scratch = scratch
        self.log = log
        self.cancel = cancel_event
        self._last_request = 0.0
        self._browser_ctx = None
        self._pw = None
        self._browser_failed = False
        self._headless_failed = False
        self._announced_browser = False
        self._slow = {}     # host -> extra seconds between requests after HTTP 429
        self._robots = {}   # origin -> RobotFileParser (or None = allow all)

        self.session = requests.Session()
        self.session.headers.update(
            {
                "User-Agent": settings.user_agent,
                "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language": "en-US,en;q=0.9",
                "DNT": "1",
            }
        )

    # ------------------------------------------------------------------ utils
    def check_cancel(self) -> None:
        if self.cancel.is_set():
            raise Cancelled()

    def _sleep(self, seconds: float) -> None:
        end = time.monotonic() + seconds
        while True:
            remaining = end - time.monotonic()
            if remaining <= 0:
                return
            if self.cancel.wait(min(remaining, 0.2)):
                raise Cancelled()

    def _polite_wait(self, url: str = "") -> None:
        if self._last_request:
            jitter = random.uniform(0, 0.25 * self.settings.delay) if self.settings.delay > 0 else 0
            extra = self._slow.get(host_key(url), 0.0) if url else 0.0
            wait = self._last_request + self.settings.delay + jitter + extra - time.monotonic()
            if wait > 0:
                self._sleep(wait)
        self._last_request = time.monotonic()

    # ------------------------------------------------------------ public API
    def fetch(self, url: str, force_render: bool = False) -> Page:
        self.check_cancel()
        mode = self.settings.js_mode
        if mode == "always" or force_render:
            try:
                return self._render(url)
            except BrowserUnavailable as exc:
                if mode == "always" and not force_render:
                    self.log(f"  ! Browser rendering unavailable ({exc}); using static fetch.")
                if force_render:
                    raise
                return self._static(url)

        page = self._static(url)
        if mode == "auto" and looks_js_dependent(page.html):
            try:
                self.log("  · Page needs JavaScript; rendering it in the built-in browser engine…")
                rendered = self._render(page.final_url)
                rendered.url = url
                return rendered
            except BrowserUnavailable as exc:
                self.log(f"  ! Browser rendering unavailable ({exc}); keeping static HTML.")
        return page

    def can_render(self) -> bool:
        if self.renderer is not None or headless.find_browser():
            return True
        if self._browser_failed:
            return False
        try:
            import playwright  # noqa: F401
            return True
        except ImportError:
            return False

    # ---------------------------------------------------------------- static
    def _static(self, url: str) -> Page:
        attempts = max(1, self.settings.retries + 1)
        last_error: Optional[Exception] = None
        for attempt in range(1, attempts + 1):
            self.check_cancel()
            self._polite_wait(url)
            try:
                resp = self.session.get(url, timeout=self.settings.timeout, allow_redirects=True)
                if resp.status_code == 429:
                    self._note_rate_limited(url)
                if resp.status_code in RETRY_STATUS and attempt < attempts:
                    wait = self._retry_after(resp) or min(2 ** attempt, 30)
                    self.log(f"  · HTTP {resp.status_code}; retry {attempt}/{attempts - 1} in {wait:.0f}s")
                    self._sleep(wait)
                    continue
                if resp.status_code == 429:
                    raise RateLimited(host_key(url))
                if resp.status_code >= 400:
                    raise FetchError(f"HTTP {resp.status_code} for {url}")
                ctype = resp.headers.get("Content-Type", "").lower()
                if ctype and not any(t in ctype for t in ("html", "xml", "text/plain")):
                    raise FetchError(f"Unsupported content type '{ctype}' at {url}")
                return Page(url=url, final_url=resp.url, html=self._decode(resp), rendered=False)
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as exc:
                last_error = exc
                if attempt < attempts:
                    wait = min(2 ** attempt, 30)
                    self.log(f"  · Network error ({type(exc).__name__}); retry {attempt}/{attempts - 1} in {wait}s")
                    self._sleep(wait)
                    continue
            except requests.RequestException as exc:
                raise FetchError(f"{type(exc).__name__}: {exc}") from exc
        raise FetchError(f"Failed after {attempts} attempt(s): {last_error}")

    def _note_rate_limited(self, url: str) -> None:
        host = host_key(url)
        nxt = min(60.0, max(5.0, self._slow.get(host, 0.0) * 2))
        if nxt != self._slow.get(host):
            self._slow[host] = nxt
            self.log(f"  ! {host} is limiting requests (HTTP 429) — slowing down to "
                     f"{nxt + self.settings.delay:.0f}s between pages.")

    def allowed_by_robots(self, url: str) -> bool:
        """robots.txt check for pages the crawler discovers (links the user adds are always fetched)."""
        if not getattr(self.settings, "respect_robots", True):
            return True
        s = urlsplit(url)
        origin = f"{s.scheme}://{s.netloc}"
        if origin not in self._robots:
            parser = None
            try:
                r = self.session.get(origin + "/robots.txt", timeout=min(10, self.settings.timeout))
                if r.status_code == 200 and r.text.strip():
                    parser = urllib.robotparser.RobotFileParser()
                    parser.parse(r.text.splitlines())
            except requests.RequestException:
                parser = None
            self._robots[origin] = parser
        parser = self._robots[origin]
        return True if parser is None else parser.can_fetch("LinkBinder", url) and parser.can_fetch("*", url)

    @staticmethod
    def _retry_after(resp) -> Optional[float]:
        value = resp.headers.get("Retry-After")
        if value and value.strip().isdigit():
            return min(float(value), 120.0)
        return None

    @staticmethod
    def _decode(resp) -> str:
        ctype = resp.headers.get("Content-Type", "")
        if "charset=" in ctype.lower():
            try:
                return resp.content.decode(resp.encoding or "utf-8", errors="replace")
            except LookupError:
                pass
        dammit = UnicodeDammit(resp.content, is_html=True)
        if dammit.unicode_markup is not None:
            return dammit.unicode_markup
        return resp.content.decode("utf-8", errors="replace")

    # -------------------------------------------------------------- browser
    def _ensure_browser(self):
        if self._browser_ctx is not None:
            return self._browser_ctx
        if self._browser_failed:
            raise BrowserUnavailable("previous launch failed")
        try:
            from playwright.sync_api import sync_playwright
        except ImportError:
            self._browser_failed = True
            raise BrowserUnavailable("Playwright is not installed (pip install playwright)")

        profile = str(self.scratch.subdir("browser-profile"))
        self._pw = sync_playwright().start()
        last_exc = None
        for channel in ("msedge", "chrome", None):
            try:
                kwargs = dict(
                    headless=True,
                    args=_PRIVATE_BROWSER_ARGS,
                    user_agent=self.settings.user_agent,
                    java_script_enabled=True,
                    accept_downloads=False,
                )
                if channel:
                    kwargs["channel"] = channel
                ctx = self._pw.chromium.launch_persistent_context(profile, **kwargs)
                ctx.route("**/*", _block_heavy_resources)
                self._browser_ctx = ctx
                self.log(f"  · Headless browser ready ({channel or 'bundled chromium'}).")
                return ctx
            except Exception as exc:  # channel not installed, etc.
                last_exc = exc
        self._browser_failed = True
        try:
            self._pw.stop()
        except Exception:
            pass
        self._pw = None
        raise BrowserUnavailable(f"no usable Chromium/Edge/Chrome found ({last_exc})")

    def _render_external(self, url: str) -> Page:
        attempts = max(1, self.settings.retries + 1)
        last_exc = None
        for attempt in range(1, attempts + 1):
            self.check_cancel()
            self._polite_wait()
            try:
                final_url, html = self.renderer(url, self.settings.timeout)
                if html and html.strip():
                    return Page(url=url, final_url=final_url or url, html=html, rendered=True)
                last_exc = FetchError("renderer returned an empty page")
            except Cancelled:
                raise
            except Exception as exc:
                last_exc = exc
            if attempt < attempts:
                self.log(f"  · Page render failed ({last_exc}); retry {attempt}/{attempts - 1}")
                self._sleep(min(2 ** attempt, 30))
        raise FetchError(f"Could not render {url}: {last_exc}")

    def _wait_for_stable_text(self, page, timeout_ms: int) -> None:
        """Scripts often fill in the text after the network goes quiet: wait until it stops growing."""
        deadline = time.monotonic() + min(timeout_ms / 1000.0, 20.0)
        last, stable = -1, 0
        while time.monotonic() < deadline and stable < 3:
            self.check_cancel()
            page.wait_for_timeout(700)
            try:
                n = int(page.evaluate("document.body ? document.body.innerText.length : 0") or 0)
            except Exception:
                n = 0
            stable = stable + 1 if (n == last and n > 0) else 0
            last = n

    def _render_headless(self, browser: str, url: str) -> Page:
        attempts = max(1, self.settings.retries + 1)
        last_exc = None
        profile = self.scratch.subdir("browser-profile")
        if not self._announced_browser:
            self._announced_browser = True
            self.log(f"  · Using {Path(browser).stem} (headless) for JavaScript pages.")
        for attempt in range(1, attempts + 1):
            self.check_cancel()
            self._polite_wait()
            try:
                html = headless.render(browser, url, profile, self.settings.user_agent,
                                       self.settings.timeout, self.cancel)
                return Page(url=url, final_url=url, html=html, rendered=True)
            except headless.HeadlessError as exc:
                if self.cancel.is_set():
                    raise Cancelled()
                last_exc = exc
            except OSError as exc:  # browser could not be started (e.g. blocked)
                raise BrowserUnavailable(str(exc))
            if attempt < attempts:
                self.log(f"  · Browser render failed ({last_exc}); retry {attempt}/{attempts - 1}")
                self._sleep(min(2 ** attempt, 30))
        raise FetchError(f"Could not render {url}: {last_exc}")

    def _render(self, url: str) -> Page:
        if self.renderer is not None:
            return self._render_external(url)
        browser = headless.find_browser()
        if browser and not self._headless_failed:
            try:
                return self._render_headless(browser, url)
            except BrowserUnavailable as exc:
                self._headless_failed = True
                self.log(f"  ! Could not start {Path(browser).stem} ({exc}).")
        ctx = self._ensure_browser()
        attempts = max(1, self.settings.retries + 1)
        last_exc = None
        for attempt in range(1, attempts + 1):
            self.check_cancel()
            self._polite_wait()
            page = ctx.new_page()
            try:
                timeout_ms = int(self.settings.timeout * 1000)
                resp = page.goto(url, wait_until="domcontentloaded", timeout=timeout_ms)
                try:
                    page.wait_for_load_state("networkidle", timeout=min(timeout_ms, 10000))
                except Exception:
                    pass  # long-polling sites never go idle; the DOM is good enough
                self._wait_for_stable_text(page, timeout_ms)
                if resp is not None and resp.status in RETRY_STATUS and attempt < attempts:
                    self._sleep(min(2 ** attempt, 30))
                    continue
                if resp is not None and resp.status >= 400:
                    raise FetchError(f"HTTP {resp.status} for {url}")
                return Page(url=url, final_url=page.url, html=page.content(), rendered=True)
            except FetchError:
                raise
            except Exception as exc:
                last_exc = exc
                if attempt < attempts:
                    self.log(f"  · Browser load failed ({type(exc).__name__}); retry {attempt}/{attempts - 1}")
                    self._sleep(min(2 ** attempt, 30))
            finally:
                try:
                    page.close()
                except Exception:
                    pass
        raise FetchError(f"Browser failed to load {url}: {last_exc}")

    # ---------------------------------------------------------------- close
    def close(self) -> None:
        try:
            self.session.close()
        except Exception:
            pass
        if self._browser_ctx is not None:
            try:
                self._browser_ctx.close()
            except Exception:
                pass
            self._browser_ctx = None
        if self._pw is not None:
            try:
                self._pw.stop()
            except Exception:
                pass
            self._pw = None


def _block_heavy_resources(route):
    try:
        if route.request.resource_type in ("image", "media", "font"):
            route.abort()
        else:
            route.continue_()
    except Exception:
        pass
