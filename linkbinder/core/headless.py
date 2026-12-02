"""JavaScript rendering with the Edge/Chrome already installed on the computer.

Chromium browsers can run headless from the command line and print the finished
page (`--dump-dom`). `--virtual-time-budget` fast-forwards the page's timers so
scripts that fill in content after a delay have run before the DOM is printed.
This needs no extra libraries (no Playwright / Node.js), which keeps the app small.
The browser profile lives in the wiped scratch folder.
"""

import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import List, Optional

# Keep the browser from contacting Google/Microsoft services while it renders.
PRIVATE_ARGS = [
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
    "--disable-crash-reporter",
    "--disable-features=OptimizationHints,MediaRouter,Translate,AutofillServerCommunication,"
    "msEdgeShopping,msImplicitSignin,EdgeCollections",
    "--mute-audio",
    "--hide-scrollbars",
    "--blink-settings=imagesEnabled=false",
]


def _candidates() -> List[str]:
    paths: List[str] = []
    if sys.platform.startswith("win"):
        roots = [os.environ.get(k) for k in ("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA")]
        for root in filter(None, roots):
            paths += [
                os.path.join(root, "Microsoft", "Edge", "Application", "msedge.exe"),
                os.path.join(root, "Google", "Chrome", "Application", "chrome.exe"),
                os.path.join(root, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"),
                os.path.join(root, "Chromium", "Application", "chrome.exe"),
            ]
    elif sys.platform == "darwin":
        for app in ("Google Chrome", "Microsoft Edge", "Chromium", "Brave Browser"):
            for base in ("/Applications", str(Path.home() / "Applications")):
                paths.append(f"{base}/{app}.app/Contents/MacOS/{app}")
    else:
        for name in ("google-chrome", "google-chrome-stable", "chromium", "chromium-browser",
                     "microsoft-edge", "microsoft-edge-stable", "brave-browser"):
            found = shutil.which(name)
            if found:
                paths.append(found)
    return paths


_FOUND: Optional[str] = None
_SEARCHED = False


def find_browser() -> Optional[str]:
    global _FOUND, _SEARCHED
    if not _SEARCHED:
        _SEARCHED = True
        _FOUND = next((p for p in _candidates() if os.path.isfile(p)), None)
    return _FOUND


class HeadlessError(Exception):
    pass


def render(browser: str, url: str, profile_dir: Path, user_agent: str, timeout: float,
           cancel: threading.Event, js_budget_ms: int = 8000) -> str:
    """Load ``url`` headless, let its JavaScript run, and return the resulting HTML."""
    args = [
        browser,
        "--headless=new",
        "--disable-gpu",
        f"--user-data-dir={profile_dir}",
        f"--user-agent={user_agent}",
        f"--virtual-time-budget={js_budget_ms}",
        f"--timeout={int(timeout * 1000)}",
        "--dump-dom",
        *PRIVATE_ARGS,
        url,
    ]
    flags = 0
    if sys.platform.startswith("win"):
        flags = subprocess.CREATE_NO_WINDOW  # no console flash from the windowed app
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            stdin=subprocess.DEVNULL, creationflags=flags)
    chunks: List[bytes] = []
    reader = threading.Thread(target=lambda: chunks.append(proc.stdout.read()), daemon=True)
    reader.start()
    deadline = time.monotonic() + timeout + 15
    try:
        while proc.poll() is None:
            if cancel.is_set():
                raise HeadlessError("cancelled")
            if time.monotonic() > deadline:
                raise HeadlessError(f"timed out after {timeout + 15:.0f}s")
            time.sleep(0.1)
        reader.join(5)
    finally:
        if proc.poll() is None:
            proc.kill()
            try:
                proc.wait(5)
            except Exception:
                pass
    html = b"".join(chunks).decode("utf-8", errors="replace")
    if "<" not in html:
        raise HeadlessError(f"browser returned no page (exit code {proc.returncode})")
    return html
