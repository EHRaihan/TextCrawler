"""UI-independent job runner: crawl the queue, build the PDF, wipe scratch data."""

import datetime as _dt
import gc
import re
import threading
from pathlib import Path
from typing import Callable, List, Optional

from .core.crawler import Crawler, ProgressFn
from .models import Settings
from .pdf.generator import build_pdf
from .security.scratch import ScratchSpace


def default_output_dir() -> Path:
    docs = Path.home() / "Documents"
    return (docs if docs.is_dir() else Path.home()) / "LinkBinder"


def output_path_for(settings: Settings) -> Path:
    folder = Path(settings.output_dir) if settings.output_dir else default_output_dir()
    base = re.sub(r"[^\w\- ]+", "", settings.doc_title or "").strip().replace(" ", "_")[:60] or "Compiled"
    return folder / f"{base}_{_dt.datetime.now():%Y%m%d_%H%M%S}.pdf"


def run_job(urls: List[str], settings: Settings, scratch: ScratchSpace, log: Callable[[str], None],
            progress: ProgressFn, cancel: threading.Event, renderer=None,
            warnings_out: Optional[List[str]] = None) -> Path:
    crawler = Crawler(settings, scratch, log, progress, cancel, renderer=renderer)
    items = []
    try:
        try:
            items = crawler.run(urls)
        finally:
            if warnings_out is not None:
                warnings_out.extend(crawler.warnings)
        if cancel.is_set():
            from .core.fetcher import Cancelled
            raise Cancelled()
        progress(len(urls), len(urls), 0, None, "Building PDF…")
        log("Building PDF…")
        out = output_path_for(settings)
        build_pdf(items, out, settings, log=log)
        log(f"PDF saved: {out}")
        return out
    finally:
        crawler.close()
        items.clear()
        settings.password = ""
        scratch.wipe()
        gc.collect()
        log("Temporary data wiped.")
