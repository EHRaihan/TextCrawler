"""LinkBinder mobile UI (Toga): same engine as the desktop app, phone-sized screen."""

import datetime as _dt
import tempfile
import threading
from pathlib import Path
from typing import List, Optional

import toga
from toga.constants import COLUMN, ROW
from toga.style import Pack

from linkbinder import __version__
from linkbinder.core.fetcher import Cancelled
from linkbinder.core.urls import coerce_user_url, normalize_url
from linkbinder.models import Settings
from linkbinder.pipeline import run_job
from linkbinder.security.scratch import ScratchSpace

from . import platform_io
from .renderer import WebViewRenderer

INK = "#111827"
MUTED = "#6B7280"
WHITE = "#FFFFFF"
SUBTLE = "#F9FAFB"


def _label(text, size=None, color=INK, bold=False, **kw):
    kw.setdefault("background_color", WHITE)
    style = Pack(color=color, **kw)
    if size:
        style.font_size = size
    if bold:
        style.font_weight = "bold"
    return toga.Label(text, style=style)


def _section(text):
    return _label(text.upper(), size=10, color=MUTED, bold=True, margin=(14, 0, 6, 0))


def _short(url: str, limit: int = 46) -> str:
    u = url.split("://", 1)[-1]
    return u if len(u) <= limit else u[: limit // 2 - 1] + "…" + u[-(limit // 2 - 1):]


class LinkBinderMobile(toga.App):
    def startup(self):
        ScratchSpace.purge_stale()
        self.scratch = ScratchSpace()
        self.urls: List[str] = []
        self.worker: Optional[threading.Thread] = None
        self.cancel_event: Optional[threading.Event] = None
        self.export_handle = None

        root = toga.Box(style=Pack(direction=COLUMN, margin=16, background_color=WHITE))

        root.add(_label("LinkBinder", size=22, bold=True))
        root.add(_label("Web links → one clean PDF · runs on this phone", size=11, color=MUTED,
                        margin=(2, 0, 4, 0)))

        # Links
        root.add(_section("Add links"))
        self.url_input = toga.MultilineTextInput(
            placeholder="Paste one or more links, one per line", style=Pack(height=110))
        root.add(self.url_input)
        root.add(toga.Button("Add to queue", on_press=self.on_add, style=Pack(margin_top=8)))

        root.add(_section("Queue · top = first in the PDF"))
        self.queue_box = toga.Box(style=Pack(direction=COLUMN, background_color=WHITE))
        root.add(self.queue_box)
        self.clear_btn = toga.Button("Clear queue", on_press=self.on_clear, style=Pack(margin_top=6))
        root.add(self.clear_btn)

        # Output
        root.add(_section("Output"))
        self.title_input = toga.TextInput(placeholder="Document title (optional)")
        root.add(self.title_input)
        self.page_size = toga.Selection(items=["A4", "Letter"], style=Pack(margin_top=8))
        root.add(self.page_size)
        self.toc_parts = toga.Switch("List each part in the contents", style=Pack(margin_top=8))
        root.add(self.toc_parts)

        root.add(_section("Protection"))
        self.pw_switch = toga.Switch("Encrypt PDF with a password (AES-256)", on_change=self.on_pw_toggle)
        root.add(self.pw_switch)
        self.pw_box = toga.Box(style=Pack(direction=COLUMN, background_color=WHITE))
        self.pw1 = toga.PasswordInput(placeholder="Password", style=Pack(margin_top=8))
        self.pw2 = toga.PasswordInput(placeholder="Confirm password", style=Pack(margin_top=8))
        self.pw_box.add(self.pw1, self.pw2)

        # Advanced (shown on demand)
        self.adv_switch = toga.Switch("Show custom selectors and advanced options",
                                      on_change=self.on_adv_toggle, style=Pack(margin_top=14))
        root.add(self.adv_switch)
        self.adv_box = toga.Box(style=Pack(direction=COLUMN, background_color=WHITE))
        self.sel_links = toga.TextInput(placeholder="Sub-part links selector (CSS) — auto")
        self.sel_content = toga.TextInput(placeholder="Content body selector (CSS) — auto",
                                          style=Pack(margin_top=8))
        self.sel_next = toga.TextInput(placeholder="Next-page link selector (CSS) — auto",
                                       style=Pack(margin_top=8))
        self.delay = toga.NumberInput(min=0, max=60, step=0.5, value=1.5, style=Pack(flex=1))
        self.max_pages = toga.NumberInput(min=1, max=5000, step=1, value=300, style=Pack(flex=1))
        self.adv_box.add(
            self.sel_links, self.sel_content, self.sel_next,
            toga.Box(children=[_label("Delay (s)", width=130), self.delay],
                     style=Pack(direction=ROW, margin_top=8, align_items="center", background_color=WHITE)),
            toga.Box(children=[_label("Max pages / link", width=130), self.max_pages],
                     style=Pack(direction=ROW, margin_top=8, align_items="center", background_color=WHITE)),
        )
        self.adv_anchor = toga.Box(style=Pack(direction=COLUMN, background_color=WHITE))
        root.add(self.adv_anchor)
        # password box sits right after the password switch
        self.pw_anchor = toga.Box(style=Pack(direction=COLUMN, background_color=WHITE))
        root.insert(root.children.index(self.pw_switch) + 1, self.pw_anchor)

        # Run
        self.start_btn = toga.Button("Start Extraction and Generate PDF", on_press=self.on_start,
                                     style=Pack(margin_top=18, height=52, font_weight="bold",
                                                color=WHITE, background_color=INK))
        root.add(self.start_btn)
        self.cancel_btn = toga.Button("Cancel", on_press=self.on_cancel, enabled=False, style=Pack(margin_top=6))
        root.add(self.cancel_btn)
        self.progress = toga.ProgressBar(max=1000, value=0, style=Pack(margin_top=12))
        root.add(self.progress)
        self.status = _label("Ready.", size=11, color=MUTED, margin=(6, 0, 0, 0))
        root.add(self.status)

        self.open_btn = toga.Button("Open PDF", on_press=self.on_open, enabled=False, style=Pack(flex=1))
        self.share_btn = toga.Button("Share PDF", on_press=self.on_share, enabled=False,
                                     style=Pack(flex=1, margin_left=8))
        root.add(toga.Box(children=[self.open_btn, self.share_btn],
                          style=Pack(direction=ROW, margin_top=10, background_color=WHITE)))

        root.add(_section("Activity"))
        self.log_view = toga.MultilineTextInput(readonly=True, style=Pack(height=220))
        root.add(self.log_view)

        # Built-in browser engine for JavaScript pages (Android WebView / Edge WebView2).
        self.js_switch = toga.Switch("Render JavaScript pages (recommended)", value=True,
                                     style=Pack(margin_top=14))
        root.add(self.js_switch)
        root.add(_label("Pages that build their text with JavaScript load in the box below, "
                        "on this device, before their text is extracted.", size=10, color=MUTED,
                        margin=(4, 0, 6, 0)))
        self.webview = toga.WebView(style=Pack(height=260, flex=1))
        root.add(self.webview)
        self.renderer = WebViewRenderer(self, self.webview)
        root.add(_label(f"v{__version__} · no analytics, no cloud. Temporary data is wiped after each run.",
                        size=9, color=MUTED, margin=(10, 0, 30, 0)))

        self.main_window = toga.MainWindow(title=self.formal_name)
        self.main_window.content = toga.ScrollContainer(content=root, horizontal=False,
                                                        style=Pack(background_color=WHITE))
        self.main_window.show()
        self.render_queue()

    # ------------------------------------------------------------ queue
    def render_queue(self):
        self.queue_box.clear()
        if not self.urls:
            self.queue_box.add(_label("No links yet.", size=11, color=MUTED, margin=(4, 0)))
        for i, url in enumerate(self.urls):
            row = toga.Box(style=Pack(direction=ROW, align_items="center", margin=(2, 0),
                                      background_color=SUBTLE))
            row.add(_label(f"{i + 1}. {_short(url, 30)}", size=11, flex=1, margin_left=6, background_color=SUBTLE))
            for text, fn in (("▲", self._mover(i, -1)), ("▼", self._mover(i, +1)), ("✕", self._remover(i))):
                row.add(toga.Button(text, on_press=fn, style=Pack(width=42)))
            self.queue_box.add(row)

    def _mover(self, index, delta):
        def handler(widget, **kwargs):
            j = index + delta
            if self.worker or not (0 <= j < len(self.urls)):
                return
            self.urls[index], self.urls[j] = self.urls[j], self.urls[index]
            self.render_queue()
        return handler

    def _remover(self, index):
        def handler(widget, **kwargs):
            if self.worker:
                return
            del self.urls[index]
            self.render_queue()
        return handler

    def on_add(self, widget=None, **kwargs):
        existing = {normalize_url(u) for u in self.urls}
        added, bad = 0, []
        for token in (self.url_input.value or "").split():
            url = coerce_user_url(token)
            if not url:
                bad.append(token)
                continue
            key = normalize_url(url)
            if key in existing:
                continue
            existing.add(key)
            self.urls.append(url)
            added += 1
        self.render_queue()
        msg = f"Added {added} link(s)."
        if bad:
            msg += f" Ignored {len(bad)} invalid entr{'ies' if len(bad) != 1 else 'y'}."
        self.log(msg)
        if added and not bad:
            self.url_input.value = ""

    async def on_clear(self, widget, **kwargs):
        if self.urls and await self.main_window.dialog(
                toga.ConfirmDialog("Clear queue", "Remove all links from the queue?")):
            self.urls.clear()
            self.render_queue()

    def on_pw_toggle(self, widget, **kwargs):
        if widget.value:
            self.pw_anchor.add(self.pw_box)
        else:
            self.pw_anchor.clear()
            self.pw1.value = ""
            self.pw2.value = ""

    def on_adv_toggle(self, widget, **kwargs):
        if widget.value:
            self.adv_anchor.add(self.adv_box)
        else:
            self.adv_anchor.clear()

    # -------------------------------------------------------------- run
    def log(self, msg: str):
        stamp = _dt.datetime.now().strftime("%H:%M:%S")
        lines = [f"{stamp}  {line}" for line in str(msg).splitlines() or [""]]
        current = self.log_view.value or ""
        text = (current + ("\n" if current else "") + "\n".join(lines))[-20000:]
        self.log_view.value = text
        try:
            self.log_view.scroll_to_bottom()
        except Exception:
            pass

    def _thread_log(self, msg: str):
        self.loop.call_soon_threadsafe(self.log, msg)

    def _thread_progress(self, item_idx, item_total, part_idx, part_total, msg):
        frac = 0.0
        if part_total:
            frac = min(1.0, part_idx / part_total)
        elif part_idx:
            frac = min(0.9, 1 - 0.85 ** part_idx)
        value = int(min((item_idx + frac) / max(item_total, 1), 1.0) * 950)
        self.loop.call_soon_threadsafe(self._set_progress, value, msg)

    def _set_progress(self, value, msg):
        self.progress.value = value
        self.status.text = msg

    def _set_running(self, running: bool):
        self.start_btn.enabled = not running
        self.cancel_btn.enabled = running
        self.clear_btn.enabled = not running

    async def on_start(self, widget, **kwargs):
        if (self.url_input.value or "").strip():
            self.on_add()
        if not self.urls:
            await self.main_window.dialog(toga.InfoDialog("Queue is empty", "Add at least one link first."))
            return
        password = ""
        if self.pw_switch.value:
            if not self.pw1.value:
                await self.main_window.dialog(toga.ErrorDialog("Password", "Enter a password, or turn encryption off."))
                return
            if self.pw1.value != self.pw2.value:
                await self.main_window.dialog(toga.ErrorDialog("Password", "The two passwords do not match."))
                return
            password = self.pw1.value

        work_dir = Path(tempfile.gettempdir()) / "linkbinder_out"
        settings = Settings(
            link_selector=(self.sel_links.value or "").strip(),
            content_selector=(self.sel_content.value or "").strip(),
            next_selector=(self.sel_next.value or "").strip(),
            delay=float(self.delay.value if self.delay.value is not None else 1.5),
            max_pages_per_link=int(self.max_pages.value or 300),
            js_mode="auto" if self.js_switch.value else "never",
            doc_title=(self.title_input.value or "").strip(),
            toc_include_parts=bool(self.toc_parts.value),
            page_size=self.page_size.value or "A4",
            password=password,
            output_dir=str(work_dir),
        )
        self.export_handle = None
        self.open_btn.enabled = self.share_btn.enabled = False
        self.progress.value = 0
        self.log(f"Starting: {len(self.urls)} link(s) in queue order.")
        self.cancel_event = threading.Event()
        self._set_running(True)
        urls = list(self.urls)
        self.worker = threading.Thread(target=self._run, args=(urls, settings), daemon=True)
        self.worker.start()

    def _run(self, urls, settings):
        path, error = None, ""
        try:
            renderer = self.renderer.render_blocking if settings.js_mode != "never" else None
            path = run_job(urls, settings, self.scratch, self._thread_log, self._thread_progress, self.cancel_event,
                           renderer=renderer)
        except Cancelled:
            error = "Cancelled."
        except Exception as exc:
            error = f"{type(exc).__name__}: {exc}"
        self.loop.call_soon_threadsafe(self._finished, path, error)

    def _finished(self, path: Optional[Path], error: str):
        self.worker = None
        self._set_running(False)
        self.renderer.reset()
        if not path:
            self.progress.value = 0
            self.status.text = error or "Stopped."
            self.log(error or "Stopped.")
            if error and error != "Cancelled.":
                self.loop.create_task(self.main_window.dialog(toga.ErrorDialog("Extraction failed", error)))
            return
        try:
            handle, where = platform_io.export_pdf(self, Path(path))
            Path(path).unlink(missing_ok=True)  # keep only the exported copy
            self.export_handle = handle
            self.progress.value = 1000
            self.status.text = f"Saved to {where}"
            self.log(f"PDF saved to {where}")
            self.open_btn.enabled = True
            self.share_btn.enabled = platform_io.is_android() and handle is not None
        except Exception as exc:
            self.status.text = "Could not save the PDF."
            self.log(f"Saving failed: {type(exc).__name__}: {exc}")

    def on_cancel(self, widget, **kwargs):
        if self.cancel_event:
            self.cancel_event.set()
            self.status.text = "Cancelling…"
            self.cancel_btn.enabled = False

    async def on_open(self, widget, **kwargs):
        err = platform_io.open_pdf(self, self.export_handle)
        if err:
            await self.main_window.dialog(toga.InfoDialog("Open PDF", err))

    async def on_share(self, widget, **kwargs):
        err = platform_io.share_pdf(self, self.export_handle)
        if err:
            await self.main_window.dialog(toga.InfoDialog("Share PDF", err))

    def on_exit(self):
        if self.cancel_event:
            self.cancel_event.set()
        self.scratch.wipe()
        return True


def main():
    return LinkBinderMobile("LinkBinder", "app.linkbinder.linkbinder_mobile")
