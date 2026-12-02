"""Resource path resolution that works both from source and inside a PyInstaller bundle."""

import sys
from pathlib import Path


def base_dir() -> Path:
    """Directory that holds the bundled `assets/` folder.

    When frozen by PyInstaller, data files are unpacked to ``sys._MEIPASS``.
    When running from source it is the project root (parent of this package).
    """
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent


def resource_path(*parts: str) -> Path:
    return base_dir().joinpath(*parts)
