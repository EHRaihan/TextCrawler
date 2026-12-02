"""Ephemeral, isolated scratch storage that is overwritten and deleted after use.

Scraped text and the PDF itself are kept in memory; the scratch folder only
holds the headless browser's profile/cache (when JS rendering is used). It is
wiped after every job, on app exit, and stale folders from a crash are purged
at the next start.
"""

import os
import shutil
import stat
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Optional

PREFIX = "linkbinder_scratch_"
_CHUNK = 1024 * 1024


def _overwrite_file(path: Path) -> None:
    try:
        size = path.stat().st_size
        os.chmod(path, stat.S_IWRITE | stat.S_IREAD)
        with open(path, "r+b", buffering=0) as fh:
            remaining = size
            while remaining > 0:
                n = min(_CHUNK, remaining)
                fh.write(os.urandom(n))
                remaining -= n
            fh.flush()
            os.fsync(fh.fileno())
            fh.truncate(0)
        # Rename before unlinking so the original file name does not linger in the directory.
        scrambled = path.with_name(os.urandom(8).hex())
        os.replace(path, scrambled)
        scrambled.unlink()
    except OSError:
        try:
            path.unlink()
        except OSError:
            pass


def secure_wipe_tree(root: Path) -> bool:
    """Overwrite every file under ``root`` with random bytes, then delete it all."""
    if not root.exists():
        return True
    for dirpath, _dirs, files in os.walk(root, topdown=False):
        for name in files:
            _overwrite_file(Path(dirpath) / name)

    def _onerror(func, p, _exc):
        try:
            os.chmod(p, stat.S_IWRITE)
            func(p)
        except OSError:
            pass

    if sys.version_info >= (3, 12):
        shutil.rmtree(root, onexc=_onerror)
    else:
        shutil.rmtree(root, onerror=_onerror)
    return not root.exists()


class ScratchSpace:
    def __init__(self) -> None:
        self._path: Optional[Path] = None
        self._lock = threading.Lock()

    @property
    def path(self) -> Path:
        with self._lock:
            if self._path is None or not self._path.exists():
                # mkdtemp creates the folder readable/writable only by the current user.
                self._path = Path(tempfile.mkdtemp(prefix=PREFIX))
            return self._path

    def subdir(self, name: str) -> Path:
        p = self.path / name
        p.mkdir(parents=True, exist_ok=True)
        return p

    def wipe(self) -> None:
        with self._lock:
            target, self._path = self._path, None
        if target is None:
            return
        # Browser processes may hold files briefly after closing (Windows), so retry.
        for _ in range(10):
            if secure_wipe_tree(target):
                return
            time.sleep(0.3)

    @staticmethod
    def purge_stale(max_age_hours: float = 6.0) -> int:
        """Remove scratch folders left behind by a crashed session."""
        removed = 0
        cutoff = time.time() - max_age_hours * 3600
        tmp = Path(tempfile.gettempdir())
        for p in tmp.glob(PREFIX + "*"):
            try:
                if p.is_dir() and p.stat().st_mtime < cutoff:
                    if secure_wipe_tree(p):
                        removed += 1
            except OSError:
                continue
        return removed
