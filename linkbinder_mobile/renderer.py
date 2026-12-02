"""JavaScript page rendering with the platform's own web engine (Android WebView,
Edge WebView2 on Windows, WebKit on macOS) through Toga's WebView widget.

The crawler runs in a worker thread; WebView must be driven from the UI thread,
so ``render_blocking`` hops onto the app's event loop and waits for the result.
"""

import asyncio
import json
import time
from typing import Tuple

import toga

_MARK = "window.__linkbinder_old_page"


class WebViewRenderer:
    def __init__(self, app: toga.App, webview: toga.WebView):
        self.app = app
        self.webview = webview

    async def _js(self, expr: str):
        value = await self.webview.evaluate_javascript(expr)
        # Some backends hand back the raw JSON text of the result; normalise it.
        if isinstance(value, str) and (value[:1] in ('"', "{", "[") or value in ("true", "false", "null")):
            try:
                return json.loads(value)
            except (TypeError, ValueError):
                return value
        return value

    async def render(self, url: str, timeout: float) -> Tuple[str, str]:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + max(10.0, timeout)
        try:
            await self._js(f"{_MARK} = true; 1")  # mark the page that is currently loaded
        except Exception:
            pass
        self.webview.url = url

        # 1. wait until the *new* document exists and has finished loading
        while loop.time() < deadline:
            await asyncio.sleep(0.5)
            try:
                ready = await self._js(f"(typeof {_MARK} === 'undefined') && document.readyState === 'complete'")
            except Exception:
                ready = False
            if ready is True or ready == "true":
                break

        # 2. wait for JavaScript to finish filling in the page: text length stops changing
        last, stable = -1, 0
        while loop.time() < deadline and stable < 3:
            await asyncio.sleep(0.8)
            try:
                n = int(await self._js("document.body ? document.body.innerText.length : 0") or 0)
            except Exception:
                n = 0
            stable = stable + 1 if (n == last and n > 0) else 0
            last = n

        html = await self._js("document.documentElement.outerHTML")
        final = await self._js("location.href")
        if not isinstance(html, str) or not html.strip():
            raise RuntimeError("page did not render")
        return (final if isinstance(final, str) else url), "<!doctype html>" + html

    def render_blocking(self, url: str, timeout: float) -> Tuple[str, str]:
        """Called from the worker thread."""
        future = asyncio.run_coroutine_threadsafe(self.render(url, timeout), self.app.loop)
        try:
            return future.result(max(10.0, timeout) + 20)
        except Exception:
            future.cancel()
            raise

    def reset(self) -> None:
        """Leave the last page and drop cookies/cache so nothing lingers between runs."""
        try:
            self.webview.url = "about:blank"
        except Exception:
            pass
        try:
            native = self.webview._impl.native
            native.clearCache(True)
            native.clearHistory()
            from java import jclass
            jclass("android.webkit.CookieManager").getInstance().removeAllCookies(None)
            jclass("android.webkit.WebStorage").getInstance().deleteAllData()
        except Exception:
            pass  # not Android, or nothing to clear
