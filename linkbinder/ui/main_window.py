"""Main window: link input, ordered queue, selector/settings panels, run controls and log."""

import datetime as _dt
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import List, Optional

from PySide6.QtCore import QSize, Qt, QTimer, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QFontMetrics
from PySide6.QtWidgets import (QAbstractItemView, QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFormLayout,
                               QFrame, QHBoxLayout, QLabel, QLineEdit, QListWidget, QListWidgetItem, QMainWindow,
                               QMessageBox, QPlainTextEdit, QProgressBar, QPushButton, QScrollArea, QSizePolicy,
                               QSpinBox, QSplitter, QToolButton, QVBoxLayout, QWidget)

from .. import __app_name__, __version__
from ..core.urls import coerce_user_url, normalize_url
from ..models import DEFAULT_USER_AGENT, PAGE_SIZES, Settings
from ..pipeline import default_output_dir
from ..security.scratch import ScratchSpace
from .worker import ExtractionWorker

URL_ROLE = Qt.ItemDataRole.UserRole


# ---------------------------------------------------------------- widgets
class ElidedLabel(QLabel):
    def __init__(self, text: str = "", parent=None):
        super().__init__(parent)
        self._full = text
        self.setToolTip(text)
        self.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        self.setMinimumWidth(40)
        self._refresh()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._refresh()

    def _refresh(self):
        fm = QFontMetrics(self.font())
        super().setText(fm.elidedText(self._full, Qt.TextElideMode.ElideMiddle, max(10, self.width() - 4)))


class QueueRow(QWidget):
    move_up = Signal()
    move_down = Signal()
    remove = Signal()

    def __init__(self, url: str, number: int, parent=None):
        super().__init__(parent)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(8, 4, 4, 4)
        lay.setSpacing(6)
        self.num = QLabel(f"{number}.")
        self.num.setObjectName("rowNum")
        self.num.setFixedWidth(30)
        lay.addWidget(self.num)
        lay.addWidget(ElidedLabel(url), 1)
        for text, tip, sig in (("▲", "Move up", self.move_up), ("▼", "Move down", self.move_down),
                               ("✕", "Remove from queue", self.remove)):
            b = QToolButton()
            b.setObjectName("rowBtn")
            b.setText(text)
            b.setToolTip(tip)
            b.setCursor(Qt.CursorShape.PointingHandCursor)
            b.clicked.connect(sig.emit)
            lay.addWidget(b)

    def set_number(self, n: int):
        self.num.setText(f"{n}.")


class QueueList(QListWidget):
    order_changed = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setDragDropMode(QAbstractItemView.DragDropMode.InternalMove)
        self.setDefaultDropAction(Qt.DropAction.MoveAction)
        self.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.setVerticalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
        self.setSpacing(0)

    def dropEvent(self, event):
        super().dropEvent(event)
        QTimer.singleShot(0, self.order_changed.emit)


class Collapsible(QWidget):
    def __init__(self, title: str, content: QWidget, expanded: bool = False, parent=None):
        super().__init__(parent)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(6)
        self.btn = QToolButton()
        self.btn.setObjectName("collapser")
        self.btn.setText(title)
        self.btn.setCheckable(True)
        self.btn.setChecked(expanded)
        self.btn.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonTextBesideIcon)
        self.btn.setArrowType(Qt.ArrowType.DownArrow if expanded else Qt.ArrowType.RightArrow)
        self.btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn.toggled.connect(self._toggle)
        self.content = content
        content.setVisible(expanded)
        lay.addWidget(self.btn)
        lay.addWidget(content)

    def _toggle(self, on: bool):
        self.btn.setArrowType(Qt.ArrowType.DownArrow if on else Qt.ArrowType.RightArrow)
        self.content.setVisible(on)


def _card() -> QFrame:
    f = QFrame()
    f.setObjectName("card")
    return f


def _section(text: str) -> QLabel:
    lab = QLabel(text.upper())
    lab.setObjectName("section")
    return lab


def _hint(text: str) -> QLabel:
    lab = QLabel(text)
    lab.setObjectName("hint")
    lab.setWordWrap(True)
    return lab


# ------------------------------------------------------------------ window
class MainWindow(QMainWindow):
    def __init__(self, scratch: ScratchSpace):
        super().__init__()
        self.scratch = scratch
        self.worker: Optional[ExtractionWorker] = None
        self.last_pdf: Optional[Path] = None

        self.setWindowTitle(f"{__app_name__}")
        self.resize(1180, 800)
        self.setMinimumSize(900, 620)

        root = QWidget()
        outer = QVBoxLayout(root)
        outer.setContentsMargins(24, 20, 24, 20)
        outer.setSpacing(14)

        # Header
        header = QHBoxLayout()
        title = QLabel(__app_name__)
        title.setObjectName("appTitle")
        sub = QLabel("Compile ordered web links into one clean PDF  ·  runs entirely on this computer")
        sub.setObjectName("muted")
        header.addWidget(title)
        header.addSpacing(12)
        header.addWidget(sub, 1, Qt.AlignmentFlag.AlignBottom)
        ver = QLabel(f"v{__version__}")
        ver.setObjectName("muted")
        header.addWidget(ver, 0, Qt.AlignmentFlag.AlignBottom)
        outer.addLayout(header)

        splitter = QSplitter(Qt.Orientation.Horizontal)
        splitter.setChildrenCollapsible(False)
        splitter.addWidget(self._build_queue_panel())
        splitter.addWidget(self._build_settings_panel())
        splitter.setStretchFactor(0, 3)
        splitter.setStretchFactor(1, 2)
        splitter.setSizes([680, 460])
        outer.addWidget(splitter, 1)
        outer.addWidget(self._build_run_panel())
        self.setCentralWidget(root)
        self._refresh_queue()
        self._load_options()
        self._set_running(False)

    # ------------------------------------------------------------ panels
    def _build_queue_panel(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(0, 0, 10, 0)
        lay.setSpacing(8)

        lay.addWidget(_section("Add links"))
        self.url_input = QPlainTextEdit()
        self.url_input.setPlaceholderText("Paste one or more URLs — one per line (or separated by spaces).")
        self.url_input.setFixedHeight(96)
        lay.addWidget(self.url_input)
        row = QHBoxLayout()
        add_btn = QPushButton("Add to queue")
        add_btn.clicked.connect(self._add_urls)
        row.addWidget(add_btn)
        row.addStretch(1)
        lay.addLayout(row)

        lay.addSpacing(6)
        qhead = QHBoxLayout()
        qhead.addWidget(_section("Queue — top to bottom = order in the PDF"))
        qhead.addStretch(1)
        self.count_label = QLabel("")
        self.count_label.setObjectName("muted")
        qhead.addWidget(self.count_label)
        lay.addLayout(qhead)

        self.queue = QueueList()
        self.queue.order_changed.connect(self._refresh_queue)
        lay.addWidget(self.queue, 1)

        qbtns = QHBoxLayout()
        qbtns.addWidget(_hint("Drag rows or use ▲ ▼ to reorder."), 1)
        self.clear_btn = QPushButton("Clear queue")
        self.clear_btn.clicked.connect(self._clear_queue)
        qbtns.addWidget(self.clear_btn)
        lay.addLayout(qbtns)
        return w

    def _build_settings_panel(self) -> QWidget:
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        inner = QWidget()
        lay = QVBoxLayout(inner)
        lay.setContentsMargins(10, 0, 4, 0)
        lay.setSpacing(12)

        # Output
        lay.addWidget(_section("Output"))
        out_form = QFormLayout()
        out_form.setLabelAlignment(Qt.AlignmentFlag.AlignLeft)
        out_form.setHorizontalSpacing(12)
        out_form.setVerticalSpacing(8)
        self.doc_title = QLineEdit()
        self.doc_title.setPlaceholderText("Compiled Reading")
        out_form.addRow("Document title", self.doc_title)

        folder_row = QHBoxLayout()
        self.out_dir = QLineEdit(str(default_output_dir()))
        browse = QPushButton("Browse…")
        browse.clicked.connect(self._choose_dir)
        folder_row.addWidget(self.out_dir, 1)
        folder_row.addWidget(browse)
        out_form.addRow("Save to folder", folder_row)

        lay.addLayout(out_form)
        lay.addWidget(Collapsible("PDF layout & style", self._build_pdf_options(), expanded=False))

        # Password
        lay.addSpacing(4)
        lay.addWidget(_section("Protection"))
        self.pw_enable = QCheckBox("Encrypt PDF with a password (AES-256)")
        self.pw_enable.toggled.connect(self._toggle_pw)
        lay.addWidget(self.pw_enable)
        pw_form = QFormLayout()
        pw_form.setHorizontalSpacing(12)
        self.pw1 = QLineEdit()
        self.pw1.setEchoMode(QLineEdit.EchoMode.Password)
        self.pw2 = QLineEdit()
        self.pw2.setEchoMode(QLineEdit.EchoMode.Password)
        pw_form.addRow("Password", self.pw1)
        pw_form.addRow("Confirm", self.pw2)
        lay.addLayout(pw_form)
        self._toggle_pw(False)
        self.allow_print = QCheckBox("Allow printing")
        self.allow_print.setChecked(True)
        self.allow_copy = QCheckBox("Allow copying text")
        self.allow_copy.setChecked(True)
        lay.addWidget(self.allow_print)
        lay.addWidget(self.allow_copy)
        lay.addWidget(_hint("Blocking printing/copying is enforced by PDF readers that respect it; "
                            "it works with or without a password."))

        # Selectors (collapsible)
        sel = QWidget()
        sform = QFormLayout(sel)
        sform.setContentsMargins(0, 0, 0, 0)
        sform.setVerticalSpacing(8)
        self.sel_links = QLineEdit()
        self.sel_links.setPlaceholderText("auto  ·  e.g. ul.chapter-list a")
        self.sel_content = QLineEdit()
        self.sel_content.setPlaceholderText("auto  ·  e.g. div.entry-content")
        self.sel_next = QLineEdit()
        self.sel_next.setPlaceholderText("auto  ·  e.g. a.next  or  //a[contains(., 'Next')]")
        sform.addRow("Sub-part links", self.sel_links)
        sform.addRow("Content body", self.sel_content)
        sform.addRow("Next-page link", self.sel_next)
        sform.addRow(_hint("CSS selectors, or XPath when starting with / or xpath:. "
                           "Leave blank and the app detects everything automatically."))
        lay.addWidget(Collapsible("Custom selectors (optional)", sel, expanded=False))

        # Advanced (collapsible)
        adv = QWidget()
        aform = QFormLayout(adv)
        aform.setContentsMargins(0, 0, 0, 0)
        aform.setVerticalSpacing(8)
        self.delay = QDoubleSpinBox()
        self.delay.setRange(0.0, 60.0)
        self.delay.setSingleStep(0.5)
        self.delay.setValue(1.5)
        self.delay.setSuffix(" s")
        self.retries = QSpinBox()
        self.retries.setRange(0, 10)
        self.retries.setValue(3)
        self.timeout = QSpinBox()
        self.timeout.setRange(5, 180)
        self.timeout.setValue(30)
        self.timeout.setSuffix(" s")
        self.max_pages = QSpinBox()
        self.max_pages.setRange(1, 5000)
        self.max_pages.setValue(300)
        self.js_mode = QComboBox()
        self.js_mode.addItem("Auto (render when needed)", "auto")
        self.js_mode.addItem("Always use headless browser", "always")
        self.js_mode.addItem("Never (static HTML only)", "never")
        self.user_agent = QLineEdit(DEFAULT_USER_AGENT)
        self.user_agent.setCursorPosition(0)
        aform.addRow("Delay between requests", self.delay)
        aform.addRow("Retries on errors", self.retries)
        aform.addRow("Timeout", self.timeout)
        aform.addRow("Max pages per link", self.max_pages)
        aform.addRow("JavaScript pages", self.js_mode)
        self.respect_robots = QCheckBox("Respect robots.txt (skip pages sites ask crawlers not to open)")
        self.respect_robots.setChecked(True)
        aform.addRow("", self.respect_robots)
        aform.addRow("User-Agent", self.user_agent)
        lay.addWidget(Collapsible("Advanced", adv, expanded=False))

        lay.addStretch(1)
        privacy = _hint("Privacy: no analytics, telemetry or cloud. Pages are fetched directly from their "
                        "sites; text is held in memory and temporary files are wiped after each run.")
        lay.addWidget(privacy)
        scroll.setWidget(inner)
        return scroll

    def _build_run_panel(self) -> QWidget:
        card = _card()
        lay = QVBoxLayout(card)
        lay.setContentsMargins(16, 14, 16, 14)
        lay.setSpacing(10)

        top = QHBoxLayout()
        self.start_btn = QPushButton("Start Extraction && Generate PDF")
        self.start_btn.setObjectName("primary")
        self.start_btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.start_btn.clicked.connect(self._start)
        self.cancel_btn = QPushButton("Cancel")
        self.cancel_btn.clicked.connect(self._cancel)
        top.addWidget(self.start_btn)
        top.addWidget(self.cancel_btn)
        top.addSpacing(12)
        self.status = QLabel("Ready.")
        self.status.setObjectName("muted")
        top.addWidget(self.status, 1)
        self.open_btn = QPushButton("Open PDF")
        self.open_btn.clicked.connect(self._open_pdf)
        self.saveas_btn = QPushButton("Save As…")
        self.saveas_btn.clicked.connect(self._save_as)
        self.folder_btn = QPushButton("Show in folder")
        self.folder_btn.clicked.connect(self._show_in_folder)
        for b in (self.open_btn, self.saveas_btn, self.folder_btn):
            b.setEnabled(False)
            top.addWidget(b)
        lay.addLayout(top)

        self.progress = QProgressBar()
        self.progress.setRange(0, 1000)
        self.progress.setValue(0)
        self.progress.setTextVisible(False)
        lay.addWidget(self.progress)

        log_bar = QHBoxLayout()
        self.log_toggle = QToolButton()
        self.log_toggle.setObjectName("collapser")
        self.log_toggle.setText("Details of this run")
        self.log_toggle.setCheckable(True)
        self.log_toggle.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonTextBesideIcon)
        self.log_toggle.setArrowType(Qt.ArrowType.RightArrow)
        self.log_toggle.toggled.connect(self._toggle_log)
        log_bar.addWidget(self.log_toggle)
        self.log_count = QLabel("")
        self.log_count.setObjectName("muted")
        log_bar.addWidget(self.log_count, 1)
        self.log_clear = QPushButton("Clear")
        self.log_clear.clicked.connect(self._clear_log)
        log_bar.addWidget(self.log_clear)
        lay.addLayout(log_bar)

        self.log_view = QPlainTextEdit()
        self.log_view.setObjectName("log")
        self.log_view.setReadOnly(True)
        self.log_view.setMaximumBlockCount(5000)
        self.log_view.setFixedHeight(170)
        self.log_view.setVisible(False)
        lay.addWidget(self.log_view)
        return card

    def _toggle_log(self, on: bool):
        self.log_toggle.setArrowType(Qt.ArrowType.DownArrow if on else Qt.ArrowType.RightArrow)
        self.log_view.setVisible(on)

    def _clear_log(self):
        self.log_view.clear()
        self.log_count.setText("")

    # ------------------------------------------------------------ PDF options
    def _combo(self, items) -> QComboBox:
        c = QComboBox()
        for label, value in items:
            c.addItem(label, value)
        return c

    def _build_pdf_options(self) -> QWidget:
        w = QWidget()
        f = QFormLayout(w)
        f.setContentsMargins(0, 0, 0, 0)
        f.setVerticalSpacing(8)
        f.setHorizontalSpacing(12)

        def head(text):
            lab = _section(text)
            f.addRow(lab)

        head("Document")
        self.opt_author = QLineEdit()
        self.opt_author.setPlaceholderText("optional")
        f.addRow("Author", self.opt_author)
        self.opt_cover = QCheckBox("Cover page")
        self.opt_toc = QCheckBox("Table of contents (clickable)")
        self.toc_parts = QCheckBox("List every part in the contents")
        self.opt_newpage = QCheckBox("Start each link on a new page")
        self.opt_parthead = QCheckBox("Show part headings (Chapter 1, Part 2…)")
        self.opt_source = QCheckBox("Show source link under each title")
        for cb in (self.opt_cover, self.opt_toc, self.toc_parts, self.opt_newpage, self.opt_parthead, self.opt_source):
            f.addRow("", cb)
        self.opt_toc.toggled.connect(self.toc_parts.setEnabled)

        head("Page")
        self.page_size = self._combo([(label, key) for key, (label, _w, _h) in PAGE_SIZES.items()])
        f.addRow("Paper size", self.page_size)
        self.opt_orientation = self._combo([("Portrait", "portrait"), ("Landscape", "landscape")])
        f.addRow("Orientation", self.opt_orientation)
        self.opt_margin = QDoubleSpinBox()
        self.opt_margin.setRange(6, 50)
        self.opt_margin.setSingleStep(1)
        self.opt_margin.setSuffix(" mm")
        f.addRow("Margins", self.opt_margin)

        head("Text")
        self.opt_font = self._combo([("Serif (book)", "serif"), ("Sans-serif", "sans"), ("Monospace", "mono")])
        f.addRow("Font", self.opt_font)
        self.opt_font_size = QDoubleSpinBox()
        self.opt_font_size.setRange(6, 28)
        self.opt_font_size.setSingleStep(0.5)
        self.opt_font_size.setSuffix(" pt")
        f.addRow("Font size", self.opt_font_size)
        self.opt_spacing = QDoubleSpinBox()
        self.opt_spacing.setRange(1.0, 2.5)
        self.opt_spacing.setSingleStep(0.05)
        self.opt_spacing.setSuffix(" ×")
        f.addRow("Line spacing", self.opt_spacing)
        self.opt_align = self._combo([("Justified", "justified"), ("Left-aligned", "left")])
        f.addRow("Alignment", self.opt_align)
        self.opt_para = self._combo([("Space between paragraphs", "spaced"), ("First-line indent", "indented")])
        f.addRow("Paragraphs", self.opt_para)
        self.opt_theme = self._combo([("White", "white"), ("Sepia", "sepia"), ("Dark", "dark")])
        f.addRow("Page colour", self.opt_theme)

        head("Header & footer")
        self.opt_pagenum = QCheckBox("Page numbers")
        f.addRow("", self.opt_pagenum)
        self.opt_numpos = self._combo([("Bottom centre", "bottom_center"), ("Bottom right", "bottom_right"),
                                       ("Top right", "top_right")])
        f.addRow("Number position", self.opt_numpos)
        self.opt_numfmt = self._combo([("3", "n"), ("Page 3", "page_n"), ("3 / 20", "n_of_total"),
                                       ("Page 3 of 20", "page_n_of_total")])
        f.addRow("Number style", self.opt_numfmt)
        self.opt_pagenum.toggled.connect(self.opt_numpos.setEnabled)
        self.opt_pagenum.toggled.connect(self.opt_numfmt.setEnabled)
        self.opt_header = self._combo([("None", "none"), ("Document title", "document"),
                                       ("Current section title", "section")])
        f.addRow("Running header", self.opt_header)

        head("Watermark")
        self.opt_watermark = QLineEdit()
        self.opt_watermark.setPlaceholderText("e.g. CONFIDENTIAL (empty = none)")
        f.addRow("Text", self.opt_watermark)
        self.opt_wm_opacity = QSpinBox()
        self.opt_wm_opacity.setRange(2, 40)
        self.opt_wm_opacity.setSuffix(" %")
        f.addRow("Opacity", self.opt_wm_opacity)

        reset = QPushButton("Reset style to defaults")
        reset.clicked.connect(lambda: self._apply_options(Settings()))
        f.addRow("", reset)
        return w

    def _set_combo(self, combo: QComboBox, value):
        i = combo.findData(value)
        if i >= 0:
            combo.setCurrentIndex(i)

    def _apply_options(self, s: Settings):
        self.opt_author.setText(s.author)
        self.opt_cover.setChecked(s.cover_page)
        self.opt_toc.setChecked(s.table_of_contents)
        self.toc_parts.setChecked(s.toc_include_parts)
        self.toc_parts.setEnabled(s.table_of_contents)
        self.opt_newpage.setChecked(s.new_page_per_link)
        self.opt_parthead.setChecked(s.show_part_headings)
        self.opt_source.setChecked(s.show_source_url)
        self._set_combo(self.page_size, s.page_size)
        self._set_combo(self.opt_orientation, s.orientation)
        self.opt_margin.setValue(s.margin_mm)
        self._set_combo(self.opt_font, s.font)
        self.opt_font_size.setValue(s.font_size)
        self.opt_spacing.setValue(s.line_spacing)
        self._set_combo(self.opt_align, s.align)
        self._set_combo(self.opt_para, s.paragraph_style)
        self._set_combo(self.opt_theme, s.theme)
        self.opt_pagenum.setChecked(s.page_numbers)
        self.opt_numpos.setEnabled(s.page_numbers)
        self.opt_numfmt.setEnabled(s.page_numbers)
        self._set_combo(self.opt_numpos, s.number_position)
        self._set_combo(self.opt_numfmt, s.number_format)
        self._set_combo(self.opt_header, s.running_header)
        self.opt_watermark.setText(s.watermark)
        self.opt_wm_opacity.setValue(int(round(s.watermark_opacity * 100)))
        self.allow_print.setChecked(s.allow_printing)
        self.allow_copy.setChecked(s.allow_copying)

    def _option_values(self) -> dict:
        return dict(
            author=self.opt_author.text().strip(), cover_page=self.opt_cover.isChecked(),
            table_of_contents=self.opt_toc.isChecked(), toc_include_parts=self.toc_parts.isChecked(),
            new_page_per_link=self.opt_newpage.isChecked(), show_part_headings=self.opt_parthead.isChecked(),
            show_source_url=self.opt_source.isChecked(), page_size=self.page_size.currentData(),
            orientation=self.opt_orientation.currentData(), margin_mm=self.opt_margin.value(),
            font=self.opt_font.currentData(), font_size=self.opt_font_size.value(),
            line_spacing=self.opt_spacing.value(), align=self.opt_align.currentData(),
            paragraph_style=self.opt_para.currentData(), theme=self.opt_theme.currentData(),
            page_numbers=self.opt_pagenum.isChecked(), number_position=self.opt_numpos.currentData(),
            number_format=self.opt_numfmt.currentData(), running_header=self.opt_header.currentData(),
            watermark=self.opt_watermark.text().strip(), watermark_opacity=self.opt_wm_opacity.value() / 100.0,
            allow_printing=self.allow_print.isChecked(), allow_copying=self.allow_copy.isChecked(),
        )

    @staticmethod
    def _options_file() -> Path:
        base = os.environ.get("APPDATA") or str(Path.home() / ".config")
        return Path(base) / "LinkBinder" / "pdf_options.json"

    def _load_options(self):
        s = Settings()
        try:
            data = json.loads(self._options_file().read_text(encoding="utf-8"))
            for k, v in data.items():
                if hasattr(s, k) and k not in ("password", "output_dir"):
                    setattr(s, k, v)
        except (OSError, ValueError):
            pass
        self._apply_options(s)

    def _save_options(self):
        """PDF style only: never the queue, selectors or password."""
        try:
            f = self._options_file()
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(json.dumps(self._option_values(), indent=1), encoding="utf-8")
        except OSError:
            pass

    # ------------------------------------------------------------ queue ops
    def _queue_urls(self) -> List[str]:
        return [self.queue.item(i).data(URL_ROLE) for i in range(self.queue.count())]

    def _add_urls(self):
        raw = self.url_input.toPlainText().split()
        existing = {normalize_url(u) for u in self._queue_urls()}
        added, bad, dup = 0, [], 0
        for token in raw:
            url = coerce_user_url(token)
            if not url:
                bad.append(token)
                continue
            key = normalize_url(url)
            if key in existing:
                dup += 1
                continue
            existing.add(key)
            item = QListWidgetItem()
            item.setData(URL_ROLE, url)
            item.setSizeHint(QSize(100, 36))
            self.queue.addItem(item)
            added += 1
        self._refresh_queue()
        msgs = []
        if added:
            msgs.append(f"Added {added} link{'s' if added != 1 else ''}.")
        if dup:
            msgs.append(f"Skipped {dup} duplicate{'s' if dup != 1 else ''}.")
        if bad:
            msgs.append(f"Ignored {len(bad)} invalid entr{'ies' if len(bad) != 1 else 'y'}: " + ", ".join(bad[:3])
                        + ("…" if len(bad) > 3 else ""))
        if msgs:
            self._log(" ".join(msgs))
        if added and not bad:
            self.url_input.clear()

    def _refresh_queue(self):
        for i in range(self.queue.count()):
            item = self.queue.item(i)
            w = self.queue.itemWidget(item)
            if isinstance(w, QueueRow):
                w.set_number(i + 1)
                continue
            row = QueueRow(item.data(URL_ROLE), i + 1)
            row.move_up.connect(lambda it=item: self._move(it, -1))
            row.move_down.connect(lambda it=item: self._move(it, +1))
            row.remove.connect(lambda it=item: self._remove(it))
            self.queue.setItemWidget(item, row)
        n = self.queue.count()
        self.count_label.setText(f"{n} link{'s' if n != 1 else ''}" if n else "empty")

    def _move(self, item: QListWidgetItem, delta: int):
        if self.worker is not None:
            return
        row = self.queue.row(item)
        new = row + delta
        if row < 0 or new < 0 or new >= self.queue.count():
            return
        url = item.data(URL_ROLE)
        self.queue.takeItem(row)
        fresh = QListWidgetItem()
        fresh.setData(URL_ROLE, url)
        fresh.setSizeHint(QSize(100, 36))
        self.queue.insertItem(new, fresh)
        self._refresh_queue()
        self.queue.setCurrentItem(fresh)

    def _remove(self, item: QListWidgetItem):
        if self.worker is not None:
            return
        row = self.queue.row(item)
        if row >= 0:
            self.queue.takeItem(row)
            self._refresh_queue()

    def _clear_queue(self):
        if self.queue.count() and QMessageBox.question(self, "Clear queue", "Remove all links from the queue?") \
                == QMessageBox.StandardButton.Yes:
            self.queue.clear()
            self._refresh_queue()

    # ------------------------------------------------------------- helpers
    def _toggle_pw(self, on: bool):
        self.pw1.setEnabled(on)
        self.pw2.setEnabled(on)
        if not on:
            self.pw1.clear()
            self.pw2.clear()

    def _choose_dir(self):
        d = QFileDialog.getExistingDirectory(self, "Choose output folder", self.out_dir.text() or str(Path.home()))
        if d:
            self.out_dir.setText(d)

    def _log(self, msg: str):
        stamp = _dt.datetime.now().strftime("%H:%M:%S")
        for line in str(msg).splitlines() or [""]:
            self.log_view.appendPlainText(f"{stamp}  {line}")
        self.log_count.setText(f"{self.log_view.blockCount()} lines")

    def _set_running(self, running: bool):
        self.start_btn.setEnabled(not running)
        self.cancel_btn.setEnabled(running)
        self.clear_btn.setEnabled(not running)
        self.queue.setDragEnabled(not running)
        self.url_input.setReadOnly(running)

    def _collect_settings(self) -> Optional[Settings]:
        password = ""
        if self.pw_enable.isChecked():
            if not self.pw1.text():
                QMessageBox.warning(self, "Password", "Enter a password, or turn encryption off.")
                return None
            if self.pw1.text() != self.pw2.text():
                QMessageBox.warning(self, "Password", "The two passwords do not match.")
                return None
            password = self.pw1.text()
            if len(password) < 8 and QMessageBox.question(
                    self, "Weak password",
                    "This password is shorter than 8 characters and could be guessed. Use it anyway?") \
                    != QMessageBox.StandardButton.Yes:
                return None
        out_dir = self.out_dir.text().strip() or str(default_output_dir())
        try:
            Path(out_dir).mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            QMessageBox.warning(self, "Output folder", f"Cannot use that folder:\n{exc}")
            return None
        return Settings(
            link_selector=self.sel_links.text().strip(),
            content_selector=self.sel_content.text().strip(),
            next_selector=self.sel_next.text().strip(),
            delay=self.delay.value(),
            retries=self.retries.value(),
            timeout=float(self.timeout.value()),
            js_mode=self.js_mode.currentData(),
            user_agent=self.user_agent.text().strip() or DEFAULT_USER_AGENT,
            max_pages_per_link=self.max_pages.value(),
            respect_robots=self.respect_robots.isChecked(),
            doc_title=self.doc_title.text().strip(),
            password=password,
            output_dir=out_dir,
            **self._option_values(),
        )

    # ------------------------------------------------------------- running
    def _start(self):
        if self.url_input.toPlainText().strip():
            self._add_urls()
        urls = self._queue_urls()
        if not urls:
            QMessageBox.information(self, "Queue is empty", "Add at least one link to the queue first.")
            return
        settings = self._collect_settings()
        if settings is None:
            return
        self._save_options()
        self._clear_log()
        self.last_pdf = None
        for b in (self.open_btn, self.saveas_btn, self.folder_btn):
            b.setEnabled(False)
        self.progress.setValue(0)
        self._log(f"Starting: {len(urls)} link(s) in queue order.")
        self.worker = ExtractionWorker(urls, settings, self.scratch, self)
        self.worker.log.connect(self._log)
        self.worker.progress.connect(self._on_progress)
        self.worker.done.connect(self._on_done)
        self.worker.warnings.connect(self._on_warnings)
        self.worker.finished.connect(self._on_thread_finished)
        self._set_running(True)
        self.worker.start()

    def _cancel(self):
        if self.worker is not None:
            self.status.setText("Cancelling…")
            self.cancel_btn.setEnabled(False)
            self.worker.cancel()

    def _on_progress(self, value: int, msg: str):
        self.progress.setValue(value)
        self.status.setText(msg)

    def _on_done(self, path: str, error: str):
        if path:
            self.last_pdf = Path(path)
            self.status.setText(f"Finished — {self.last_pdf.name}")
            for b in (self.open_btn, self.saveas_btn, self.folder_btn):
                b.setEnabled(True)
        else:
            self.status.setText(error or "Stopped.")
            self.progress.setValue(0)
            if error and error != "Cancelled.":
                QMessageBox.warning(self, "Extraction failed", error)
            self._log(error or "Stopped.")

    def _on_warnings(self, items: list):
        QMessageBox.information(self, "Heads-up", "\n\n".join(f"• {w}" for w in items))

    def _on_thread_finished(self):
        if self.worker is not None:
            self.worker.deleteLater()
        self.worker = None
        self._set_running(False)

    # --------------------------------------------------------- result actions
    def _open_pdf(self):
        if self.last_pdf and self.last_pdf.exists():
            QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.last_pdf)))

    def _save_as(self):
        if not (self.last_pdf and self.last_pdf.exists()):
            return
        target, _ = QFileDialog.getSaveFileName(self, "Save PDF as", str(self.last_pdf), "PDF files (*.pdf)")
        if not target:
            return
        if not target.lower().endswith(".pdf"):
            target += ".pdf"
        try:
            if Path(target).resolve() != self.last_pdf.resolve():
                shutil.copy2(self.last_pdf, target)
            self._log(f"Saved a copy to {target}")
        except OSError as exc:
            QMessageBox.warning(self, "Save As", f"Could not save:\n{exc}")

    def _show_in_folder(self):
        if not (self.last_pdf and self.last_pdf.exists()):
            return
        p = str(self.last_pdf)
        try:
            if sys.platform.startswith("win"):
                subprocess.Popen(["explorer", "/select,", os.path.normpath(p)])
            elif sys.platform == "darwin":
                subprocess.Popen(["open", "-R", p])
            else:
                QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.last_pdf.parent)))
        except OSError:
            QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.last_pdf.parent)))

    # ------------------------------------------------------------------ exit
    def closeEvent(self, event):
        if self.worker is not None and self.worker.isRunning():
            if QMessageBox.question(self, "Extraction running",
                                    "An extraction is still running. Stop it and quit?") \
                    != QMessageBox.StandardButton.Yes:
                event.ignore()
                return
            self.worker.cancel()
            self.worker.wait(15000)
        self.pw1.clear()
        self.pw2.clear()
        self.scratch.wipe()
        event.accept()
