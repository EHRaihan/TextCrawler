"""Main window: link input, ordered queue, selector/settings panels, run controls and log."""

import datetime as _dt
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
from ..models import DEFAULT_USER_AGENT, Settings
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

        self.page_size = QComboBox()
        self.page_size.addItems(["A4", "Letter"])
        out_form.addRow("Page size", self.page_size)
        self.toc_parts = QCheckBox("List individual parts in the table of contents")
        out_form.addRow("", self.toc_parts)
        lay.addLayout(out_form)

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

        self.log_view = QPlainTextEdit()
        self.log_view.setObjectName("log")
        self.log_view.setReadOnly(True)
        self.log_view.setMaximumBlockCount(5000)
        self.log_view.setFixedHeight(150)
        self.log_view.setPlaceholderText("Activity log")
        lay.addWidget(self.log_view)
        return card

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
            doc_title=self.doc_title.text().strip(),
            toc_include_parts=self.toc_parts.isChecked(),
            page_size=self.page_size.currentText(),
            password=password,
            output_dir=out_dir,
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
        self.last_pdf = None
        for b in (self.open_btn, self.saveas_btn, self.folder_btn):
            b.setEnabled(False)
        self.progress.setValue(0)
        self._log(f"Starting: {len(urls)} link(s) in queue order.")
        self.worker = ExtractionWorker(urls, settings, self.scratch, self)
        self.worker.log.connect(self._log)
        self.worker.progress.connect(self._on_progress)
        self.worker.done.connect(self._on_done)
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
