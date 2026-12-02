"""Font discovery: bundled assets/fonts first, then common system fonts, then PDF built-ins.

TrueType fonts give full Unicode coverage (curly quotes, accents, Cyrillic…).
The PDF built-in fonts only cover Latin-1, so text is transliterated when they are used.
"""

import os
import re
import sys
import unicodedata
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence

from reportlab.lib.fonts import addMapping
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont

from ..resources import resource_path

SERIF_SETS: List[Sequence[str]] = [
    ("Body-Regular.ttf", "Body-Bold.ttf", "Body-Italic.ttf", "Body-BoldItalic.ttf"),
    ("georgia.ttf", "georgiab.ttf", "georgiai.ttf", "georgiaz.ttf"),
    ("Georgia.ttf", "Georgia Bold.ttf", "Georgia Italic.ttf", "Georgia Bold Italic.ttf"),
    ("DejaVuSerif.ttf", "DejaVuSerif-Bold.ttf", "DejaVuSerif-Italic.ttf", "DejaVuSerif-BoldItalic.ttf"),
    ("LiberationSerif-Regular.ttf", "LiberationSerif-Bold.ttf", "LiberationSerif-Italic.ttf", "LiberationSerif-BoldItalic.ttf"),
    ("NotoSerif-Regular.ttf", "NotoSerif-Bold.ttf", "NotoSerif-Italic.ttf", "NotoSerif-BoldItalic.ttf"),
    ("times.ttf", "timesbd.ttf", "timesi.ttf", "timesbi.ttf"),
]
SANS_SETS: List[Sequence[str]] = [
    ("Heading-Regular.ttf", "Heading-Bold.ttf"),
    ("segoeui.ttf", "segoeuib.ttf"),
    ("arial.ttf", "arialbd.ttf"),
    ("Arial.ttf", "Arial Bold.ttf"),
    ("DejaVuSans.ttf", "DejaVuSans-Bold.ttf"),
    ("LiberationSans-Regular.ttf", "LiberationSans-Bold.ttf"),
    ("NotoSans-Regular.ttf", "NotoSans-Bold.ttf"),
]
MONO_SETS: List[Sequence[str]] = [
    ("Mono-Regular.ttf",), ("consola.ttf",), ("cour.ttf",), ("Courier New.ttf",),
    ("DejaVuSansMono.ttf",), ("LiberationMono-Regular.ttf",), ("NotoSansMono-Regular.ttf",),
    ("DroidSansMono.ttf",), ("CutiveMono.ttf",),
]


@dataclass
class FontSet:
    body: str
    body_bold: str
    body_italic: str
    head: str
    head_bold: str
    mono: str
    unicode_body: bool
    unicode_head: bool
    unicode_mono: bool

    def sanitize(self, text: str, which: str = "body") -> str:
        text = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\u2063\u2064]", "", text)
        ok = {"body": self.unicode_body, "head": self.unicode_head, "mono": self.unicode_mono}[which]
        return text if ok else to_latin1(text)


_LATIN_FIX = {"\u2018": "'", "\u2019": "'", "\u201c": '"', "\u201d": '"', "\u2013": "-", "\u2014": "--",
              "\u2026": "...", "\u2022": "*", "\u00a0": " ", "\u2212": "-"}


def to_latin1(text: str) -> str:
    out = []
    for ch in text:
        if ord(ch) < 256:
            out.append(ch)
            continue
        if ch in _LATIN_FIX:
            out.append(_LATIN_FIX[ch])
            continue
        decomposed = unicodedata.normalize("NFKD", ch).encode("latin-1", "ignore").decode("latin-1")
        out.append(decomposed or "?")
    return "".join(out)


def _font_dirs() -> List[Path]:
    dirs = [resource_path("assets", "fonts")]
    if sys.platform.startswith("win"):
        dirs.append(Path(os.environ.get("WINDIR", r"C:\Windows")) / "Fonts")
        local = os.environ.get("LOCALAPPDATA")
        if local:
            dirs.append(Path(local) / "Microsoft" / "Windows" / "Fonts")
    elif sys.platform == "darwin":
        dirs += [Path("/System/Library/Fonts/Supplemental"), Path("/System/Library/Fonts"),
                 Path("/Library/Fonts"), Path.home() / "Library" / "Fonts"]
    else:  # Linux and Android (Android keeps its fonts in /system/fonts)
        dirs += [Path("/system/fonts"), Path("/product/fonts"),
                 Path("/usr/share/fonts"), Path("/usr/local/share/fonts"),
                 Path.home() / ".fonts", Path.home() / ".local" / "share" / "fonts"]
    return [d for d in dirs if d.is_dir()]


_INDEX: Optional[Dict[str, Path]] = None


def _index() -> Dict[str, Path]:
    global _INDEX
    if _INDEX is None:
        idx: Dict[str, Path] = {}
        for d in _font_dirs():
            for root, _dirs, files in os.walk(d):
                if root.count(os.sep) - str(d).count(os.sep) > 4:
                    continue
                for f in files:
                    if f.lower().endswith(".ttf"):
                        idx.setdefault(f.lower(), Path(root) / f)
        _INDEX = idx
    return _INDEX


def _register(name: str, filename: str) -> bool:
    path = _index().get(filename.lower())
    if not path:
        return False
    try:
        pdfmetrics.registerFont(TTFont(name, str(path)))
        return True
    except Exception:
        return False


_CACHE: Optional[FontSet] = None


def get_fonts() -> FontSet:
    global _CACHE
    if _CACHE is not None:
        return _CACHE

    body = ("Times-Roman", "Times-Bold", "Times-Italic")
    unicode_body = False
    for files in SERIF_SETS:
        if _register("LB-Serif", files[0]):
            b = "LB-Serif-Bold" if _register("LB-Serif-Bold", files[1]) else "LB-Serif"
            i = "LB-Serif-Italic" if _register("LB-Serif-Italic", files[2]) else "LB-Serif"
            bi = "LB-Serif-BoldItalic" if _register("LB-Serif-BoldItalic", files[3]) else b
            addMapping("LB-Serif", 0, 0, "LB-Serif")
            addMapping("LB-Serif", 1, 0, b)
            addMapping("LB-Serif", 0, 1, i)
            addMapping("LB-Serif", 1, 1, bi)
            body, unicode_body = ("LB-Serif", b, i), True
            break

    head = ("Helvetica", "Helvetica-Bold")
    unicode_head = False
    for files in SANS_SETS:
        if _register("LB-Sans", files[0]):
            hb = "LB-Sans-Bold" if _register("LB-Sans-Bold", files[1]) else "LB-Sans"
            addMapping("LB-Sans", 0, 0, "LB-Sans")
            addMapping("LB-Sans", 1, 0, hb)
            addMapping("LB-Sans", 0, 1, "LB-Sans")
            addMapping("LB-Sans", 1, 1, hb)
            head, unicode_head = ("LB-Sans", hb), True
            break
    if not unicode_head and unicode_body:
        # No sans TTF (e.g. Android): use the Unicode serif for headings rather than Latin-1 Helvetica.
        head, unicode_head = (body[0], body[1]), True

    mono, unicode_mono = "Courier", False
    for files in MONO_SETS:
        if _register("LB-Mono", files[0]):
            addMapping("LB-Mono", 0, 0, "LB-Mono")
            addMapping("LB-Mono", 1, 0, "LB-Mono")
            addMapping("LB-Mono", 0, 1, "LB-Mono")
            addMapping("LB-Mono", 1, 1, "LB-Mono")
            mono, unicode_mono = "LB-Mono", True
            break

    _CACHE = FontSet(body=body[0], body_bold=body[1], body_italic=body[2], head=head[0], head_bold=head[1],
                     mono=mono, unicode_body=unicode_body, unicode_head=unicode_head, unicode_mono=unicode_mono)
    return _CACHE
