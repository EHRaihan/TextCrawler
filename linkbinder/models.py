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
    # Output
    doc_title: str = ""
    toc_include_parts: bool = False
    page_size: str = "A4"  # "A4" | "Letter"
    password: str = ""
    output_dir: str = ""
