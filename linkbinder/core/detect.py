"""Structure detection: multi-part hubs (lists of Part 1..N links) and "Next" pagination."""

import re
from collections import defaultdict
from dataclasses import dataclass, field
from typing import List, Optional, Set, Tuple
from urllib.parse import urlsplit

from bs4 import Tag

from .document import Document
from .selectors import SelectorError, select_links
from .urls import (absolutize, is_likely_page, loosely_similar, normalize_url, path_template, same_site,
                   strictly_similar)

_PART_WORDS = (
    r"(?:part|chapter|chap\.?|ch\.?|episode|ep\.?|section|lesson|book|volume|vol\.?|installment|"
    r"instalment|act|unit|module|kapitel|capitulo|capítulo|chapitre|partie|teil|parte)"
)
_NUM = r"(\d{1,4}|(?-i:[IVXLCDM]{1,7})|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)"
PART_SEARCH = re.compile(r"\b" + _PART_WORDS + r"\s*[#:.\-–—]?\s*" + _NUM + r"\b", re.I)
# "1. Title" / "2) Title" -- but not ISBNs, dates or numbers like "978-0-7546-3404-1".
LEAD_NUM_RE = re.compile(r"^\s*(\d{1,4})\s*[.):]\s+[^\W\d_]")
# Links inside these are never chapter lists (Wikipedia references, footnotes, navboxes...).
_NOT_CONTENT_RE = re.compile(r"reference|reflist|refbegin|footnote|citation|navbox|catlinks|"
                             r"mw-references|infobox|sistersitebox|authority-control|comment", re.I)

_WORD_NUMS = {w: i for i, w in enumerate(
    "zero one two three four five six seven eight nine ten eleven twelve".split())}
_ROMAN = {"I": 1, "V": 5, "X": 10, "L": 50, "C": 100, "D": 500, "M": 1000}

_NEXT_STRONG = re.compile(
    r"^(?:next\s+(?:page|part|chapter|episode|section|lesson|installment|instalment)|"
    r"continue\s+to\s+(?:the\s+)?next\s+(?:page|part|chapter)|"
    r"(?:read|go\s+to)\s+(?:the\s+)?next\s+(?:page|part|chapter|episode)|"
    r"(?:page|part|chapter)\s+suivante?|nächste\s+seite|siguiente|próximo|weiter)$",
    re.I,
)
_ARROWS = "»›→⟩>▶►⇒⟶❯〉"
_PAGER_RE = re.compile(r"pag(?:e|er|ing|ination)|page-?nav|pagenav|wp-pagenavi|nav-?links|chapter-?nav|"
                       r"chap-?nav|next-?prev|prev-?next", re.I)
_CONTAINERS = ("ul", "ol", "table", "div", "section", "article", "main", "nav", "dl", "aside", "body")


def _roman_to_int(s: str) -> Optional[int]:
    total, prev = 0, 0
    for ch in reversed(s.upper()):
        v = _ROMAN.get(ch)
        if v is None:
            return None
        total = total - v if v < prev else total + v
        prev = max(prev, v)
    return total or None


def parse_num(text: str) -> Optional[int]:
    if not text:
        return None
    m = PART_SEARCH.search(text)
    if m:
        tok = m.group(1)
        if tok.isdigit():
            return int(tok)
        if tok.lower() in _WORD_NUMS:
            return _WORD_NUMS[tok.lower()]
        return _roman_to_int(tok)
    m = LEAD_NUM_RE.match(text)
    if m:
        return int(m.group(1))
    return None


def strip_part_suffix(title: str) -> str:
    """'My Story - Part 1' -> 'My Story' (series title for a chained item)."""
    m = PART_SEARCH.search(title or "")
    if not m or m.start() < 3:
        return title
    head = title[:m.start()].rstrip(" -–—:|,(#")
    return head if len(head) >= 3 else title


def _text_of(a: Tag) -> str:
    t = " ".join(a.get_text(" ", strip=True).split())
    return t or (a.get("title") or a.get("aria-label") or "").strip()


def _sig(tag: Tag) -> str:
    cls = tag.get("class") or []
    if isinstance(cls, str):
        cls = [cls]
    return (" ".join(cls) + " " + (tag.get("id") or "")).lower()


@dataclass
class Hub:
    links: List[Tuple[str, str]] = field(default_factory=list)  # (url, label) in reading order
    self_listed: bool = False
    by_selector: bool = False
    part_words: bool = False  # most links say "Chapter/Part N" (strong signal)


def _in_non_content(a: Tag) -> bool:
    for p in a.parents:
        if isinstance(p, Tag) and p.name not in ("html", "[document]"):
            if p.name in ("cite", "sup") or _NOT_CONTENT_RE.search(_sig(p)):
                return True
    return False


def _anchors(doc: Document, skip_layout: bool = True):
    out = []
    for a in doc.raw_soup.find_all("a", href=True):
        if skip_layout and a.find_parent(["header", "footer"]):
            continue
        u = absolutize(doc.base_url, a.get("href"))
        if not u or not same_site(u, doc.url) or not is_likely_page(u) or _in_non_content(a):
            continue
        out.append((a, u, _text_of(a)))
    return out


def _container(a: Tag, depth: int) -> Optional[Tag]:
    found = 0
    for p in a.parents:
        if isinstance(p, Tag) and p.name in _CONTAINERS:
            found += 1
            if found == depth:
                return p
    return None


def _largest_cohesive_group(cands):
    for depth in (1, 2, 3):
        groups = defaultdict(list)
        for item in cands:
            c = _container(item[0], depth)
            if c is not None:
                groups[id(c)].append(item)
        if groups:
            best = max(groups.values(), key=len)
            if len(best) >= 2:
                return best
    return []


def _url_sequence_group(anchors):
    groups = defaultdict(list)
    for a, u, t in anchors:
        if not t or t.isdigit() or len(t) < 2 or _is_next_label(t) or _is_prev_label(t):
            continue
        nums = re.findall(r"\d+", _path_query(u))
        if not nums:
            continue
        groups[path_template(u)].append((a, u, t, int(nums[-1])))
    best = []
    for items in groups.values():
        uniq = sorted({n for *_, n in items})
        if len(uniq) < 3:
            continue
        diffs = [b - a for a, b in zip(uniq, uniq[1:])]
        if sum(1 for d in diffs if d == 1) / len(diffs) < 0.6:
            continue
        if len(items) > len(best):
            best = items
    return [(a, u, t) for a, u, t, _ in best]


def _path_query(u: str) -> str:
    s = urlsplit(u)
    return s.path + (("?" + s.query) if s.query else "")


def detect_hub(doc: Document, selector: str = "", log=None) -> Optional[Hub]:
    """Find a list of sequential sub-part links on ``doc``. Returns None if there is none."""
    page_keys = {normalize_url(doc.url)}

    if selector.strip():
        try:
            links = select_links(doc, selector)
        except SelectorError as exc:
            if log:
                log(f"  ! {exc} - falling back to automatic detection.")
            links = None
        if links is not None:
            self_listed = any(normalize_url(u) in page_keys for u, _ in links)
            links = [(u, t) for u, t in links if normalize_url(u) not in page_keys]
            return Hub(links=links, self_listed=self_listed, by_selector=True) if links else None

    anchors = _anchors(doc)
    cands = [(a, u, t) for a, u, t in anchors
             if t and len(t) <= 150 and (PART_SEARCH.search(t) or LEAD_NUM_RE.match(t))
             and not _is_next_label(t) and not _is_prev_label(t)]
    group = _largest_cohesive_group(cands)
    if len(group) < 2:
        group = _url_sequence_group(anchors)
        if len(group) < 3:
            return None

    links, seen, self_listed = [], set(), False
    for _a, u, t in group:
        key = normalize_url(u)
        if key in page_keys:
            self_listed = True
            continue
        if key in seen:
            continue
        seen.add(key)
        links.append((u, t))
    if len(links) < 1:
        return None

    # Some sites list newest first; restore reading order when numbers clearly descend.
    nums = [parse_num(t) for _, t in links]
    known = [n for n in nums if n is not None]
    if len(known) >= max(2, int(0.7 * len(links))):
        down = sum(1 for x, y in zip(known, known[1:]) if y < x)
        up = sum(1 for x, y in zip(known, known[1:]) if y > x)
        if down > up:
            links.reverse()
    part_words = sum(1 for _a, _u, t in group if PART_SEARCH.search(t)) * 2 >= len(group)
    return Hub(links=links, self_listed=self_listed, part_words=part_words)


# ---------------------------------------------------------------- pagination
def _norm_label(text: str) -> str:
    t = text.strip().lower()
    t = t.strip(_ARROWS + "<«‹←⟨◀◄⇐ \t:|·-–—.")
    return " ".join(t.split())


def _is_next_label(text: str) -> bool:
    lab = _norm_label(text)
    return lab == "next" or bool(_NEXT_STRONG.match(lab)) or (lab == "" and any(c in text for c in _ARROWS))


def _is_prev_label(text: str) -> bool:
    lab = _norm_label(text)
    return lab.startswith(("prev", "previous", "back", "older", "newer")) or (
        lab == "" and any(c in text for c in "«‹←⟨◀◄⇐<"))


def find_next(doc: Document, selector: str, visited: Set[str], stop: Set[str],
              current_title: str = "", log=None) -> Optional[str]:
    """Return the URL of the next page/part in a chain, or None when the chain ends."""
    here = normalize_url(doc.url)

    def acceptable(u: Optional[str], require_same_site: bool = True) -> bool:
        if not u:
            return False
        key = normalize_url(u)
        if key == here or key in visited or key in stop:
            return False
        return same_site(u, doc.url) or not require_same_site

    # 1. Explicit user selector
    if selector.strip():
        try:
            links = select_links(doc, selector)
        except SelectorError as exc:
            links = []
            if log:
                log(f"  ! {exc}")
        for u, _ in links:
            if acceptable(u, require_same_site=False):
                return u
        return None  # the user told us what "next" looks like; don't guess beyond it

    soup = doc.raw_soup
    # 2. rel="next"
    for tag in soup.find_all(["link", "a"], rel=True):
        rels = tag.get("rel") or []
        rels = rels if isinstance(rels, list) else str(rels).split()
        if "next" in [r.lower() for r in rels]:
            u = absolutize(doc.base_url, tag.get("href"))
            if acceptable(u) and loosely_similar(u, doc.url):
                return u

    # 3. Labelled links
    strong, weak = [], []
    for a in soup.find_all("a", href=True):
        u = absolutize(doc.base_url, a.get("href"))
        if not acceptable(u):
            continue
        text = _text_of(a)
        label = _norm_label(text)
        aria = _norm_label(a.get("aria-label") or a.get("title") or "")
        in_pager = any(_PAGER_RE.search(_sig(p)) for p in a.parents if isinstance(p, Tag) and p.name not in ("html", "body"))
        sig = _sig(a) + " " + (_sig(a.parent) if isinstance(a.parent, Tag) else "")
        if _NEXT_STRONG.match(label) or _NEXT_STRONG.match(aria):
            strong.append(u)
        elif label == "next" or aria in ("next", "next page"):
            (strong if in_pager else weak).append(u)
        elif label == "" and any(c in text for c in _ARROWS) and not any(c in text for c in "«‹←"):
            (strong if in_pager and strictly_similar(u, doc.url) else weak).append(u)
        elif re.search(r"(?:^|[\s_\-])next(?:$|[\s_\-])|next-?(?:page|link|chapter|part)", sig) and not _is_prev_label(text):
            weak.append(u)
    for u in strong:
        return u
    for u in weak:
        if strictly_similar(u, doc.url):
            return u

    # 4. "Part N" -> link to "Part N+1"
    cur = parse_num(current_title)
    if cur is not None:
        for a, u, t in _anchors(doc, skip_layout=False):
            if acceptable(u) and len(t) <= 150 and parse_num(t) == cur + 1 and PART_SEARCH.search(t):
                return u
    return None
