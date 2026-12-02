"""Background thread that runs the job and reports back through Qt signals."""

import threading
import traceback
from typing import List, Optional

from PySide6.QtCore import QThread, Signal

from ..core.fetcher import Cancelled
from ..models import Settings
from ..pipeline import run_job
from ..security.scratch import ScratchSpace


class ExtractionWorker(QThread):
    log = Signal(str)
    progress = Signal(int, str)   # 0..1000, status text
    done = Signal(str, str)       # pdf path ("" on failure), error message ("" on success)
    warnings = Signal(list)       # flagged problems (rate limits, limits reached)

    def __init__(self, urls: List[str], settings: Settings, scratch: ScratchSpace, parent=None):
        super().__init__(parent)
        self.urls = list(urls)
        self.settings = settings
        self.scratch = scratch
        self.cancel_event = threading.Event()

    def cancel(self) -> None:
        self.cancel_event.set()

    def _progress(self, item_idx: int, item_total: int, part_idx: int, part_total: Optional[int], msg: str):
        if item_total <= 0:
            self.progress.emit(0, msg)
            return
        frac = 0.0
        if part_total:
            frac = min(1.0, part_idx / part_total)
        elif part_idx:
            frac = min(0.9, 1 - 0.85 ** part_idx)  # unknown-length chain: creep forward
        value = (item_idx + frac) / item_total
        self.progress.emit(int(min(value, 1.0) * 950), msg)  # last 5% = PDF build

    def run(self) -> None:
        try:
            found: list = []
            try:
                path = run_job(self.urls, self.settings, self.scratch, self.log.emit, self._progress,
                               self.cancel_event, warnings_out=found)
            finally:
                if found:
                    self.warnings.emit(found)
            self.progress.emit(1000, "Done")
            self.done.emit(str(path), "")
        except Cancelled:
            self.done.emit("", "Cancelled.")
        except Exception as exc:
            self.log.emit(traceback.format_exc().rstrip())
            self.done.emit("", f"{type(exc).__name__}: {exc}")
