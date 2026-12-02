"""Plain data containers shared by the crawler and the PDF generator."""

from dataclasses import dataclass, field
from typing import List, Optional

DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)


@dataclass
class Block:
    """One block of extracted content.

    ``text`` is ReportLab paragraph mini-markup: XML-escaped text that may
    contain only <b>, <i>, <u>, <strike>, <super>, <sub> and <br/>.
    """

    kind: str  # "p" | "h" | "li" | "quote" | "pre" | "hr"
    text: str = ""
    level: int = 0
    marker: str = ""


@dataclass
class Part:
    title: str
    url: str
    blocks: List[Block] = field(default_factory=list)
    error: Optional[str] = None
    is_intro: bool = False


@dataclass
class ItemResult:
    """Everything extracted for one link in the user's queue."""

    url: str
    title: str
    parts: List[Part] = field(default_factory=list)
    error: Optional[str] = None


@dataclass
class Settings:
    # Optional user selectors (CSS, or XPath when starting with "/" or "xpath:")
    link_selector: str = ""
    content_selector: str = ""
    next_selector: str = ""
    # Network behaviour
    delay: float = 1.5
    retries: int = 3
    timeout: float = 30.0
    js_mode: str = "auto"  # "auto" | "always" | "never"
    user_agent: str = DEFAULT_USER_AGENT
    max_pages_per_link: int = 300
    respect_robots: bool = True  # skip discovered pages a site's robots.txt disallows
    # Output
    doc_title: str = ""
    toc_include_parts: bool = False
    page_size: str = "A4"  # see PAGE_SIZES
    password: str = ""
    output_dir: str = ""
    # PDF customisation (same set as the Android app)
    author: str = ""
    cover_page: bool = True
    table_of_contents: bool = True
    new_page_per_link: bool = True
    show_source_url: bool = True
    show_part_headings: bool = True
    orientation: str = "portrait"          # "portrait" | "landscape"
    margin_mm: float = 25.4
    font: str = "serif"                    # "serif" | "sans" | "mono"
    font_size: float = 11.0
    line_spacing: float = 1.45
    align: str = "justified"               # "justified" | "left"
    paragraph_style: str = "spaced"        # "spaced" | "indented"
    theme: str = "white"                   # "white" | "sepia" | "dark"
    page_numbers: bool = True
    number_position: str = "bottom_center"  # "bottom_center" | "bottom_right" | "top_right"
    number_format: str = "n"               # "n" | "page_n" | "n_of_total" | "page_n_of_total"
    running_header: str = "none"           # "none" | "document" | "section"
    watermark: str = ""
    watermark_opacity: float = 0.08
    allow_printing: bool = True
    allow_copying: bool = True


# (label, width_pt, height_pt)
PAGE_SIZES = {
    "A4": ("A4", 595.28, 841.89),
    "Letter": ("US Letter", 612.0, 792.0),
    "A5": ("A5", 419.53, 595.28),
    "Legal": ("US Legal", 612.0, 1008.0),
    "B5": ("B5", 498.9, 708.66),
    "6x9": ("6 × 9 in (book)", 432.0, 648.0),
}

THEMES = {  # background, text, muted
    "white": ("#FFFFFF", "#111827", "#6B7280"),
    "sepia": ("#F6EFDF", "#3B2F22", "#7C6A55"),
    "dark": ("#14161A", "#E5E7EB", "#9CA3AF"),
}

NUMBER_FORMATS = {
    "n": "{n}",
    "page_n": "Page {n}",
    "n_of_total": "{n} / {total}",
    "page_n_of_total": "Page {n} of {total}",
}
