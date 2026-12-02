"""Main-content detection, noise removal and conversion to formatted text blocks."""

import re
from dataclasses import dataclass, field
from typing import Iterable, List, Optional, Set
from xml.sax.saxutils import escape as _xml_escape

from bs4 import BeautifulSoup, NavigableString, Tag
from bs4.element import Comment, Declaration, Doctype, ProcessingInstruction

from ..models import Block
from .document import Document, make_soup
from .selectors import SelectorError, select_content_html
from .urls import absolutize, normalize_url

# Always dropped: never content.
_HARD_NOISE = [
    "script", "style", "noscript", "template", "iframe", "frame", "frameset", "object", "embed",
    "svg", "canvas", "button", "input", "select", "textarea", "option", "label", "video", "audio",
    "source", "track", "map", "link", "meta", "img", "picture",
]
# Dropped unless they hold most of the page's text (some sites wrap everything in <form>/<header>).
_SOFT_NOISE = ["nav", "header", "footer", "aside", "menu", "form", "dialog"]

NEG_RE = re.compile(
    r"(?:^|[\s_\-])(?:comments?|disqus|respond|reply|sidebar|side-bar|widgets?|footer|masthead|"
    r"header|nav|navbar|navigation|menu|breadcrumbs?|pager|pagination|share|sharing|sharedaddy|"
    r"social|related|recommend(?:ed|ations)?|promo|promoted|sponsor(?:ed)?|advert(?:isement)?|"
    r"ads?|ad-?slot|adsbygoogle|banner|popup|pop-up|modal|overlay|cookies?|consent|gdpr|newsletter|"
    r"subscribe|subscription|signup|sign-up|login|toolbar|tags?|tag-?cloud|author-?bio|about-?author|"
    r"outbrain|taboola|jp-relatedposts|post-?nav|nav-?links|skip-?link|screen-reader-text|print-?only)"
    r"(?:$|[\s_\-])",
    re.I,
)
NOISE_ROLES = {"navigation", "banner", "contentinfo", "complementary", "search", "dialog", "alertdialog", "menu", "menubar"}
POS_RE = re.compile(r"article|body|content|entry|main|post|story|chapter|text|prose|reading|novel|fiction", re.I)

KNOWN_CONTENT_SELECTORS = [
    '[itemprop="articleBody"]', "#chapter-content", ".chapter-content", ".chapter-inner", "#chapter-container",
    "#storytext", ".storytext", ".story-content", ".reading-content", ".text-content",
    ".entry-content", ".post-content", ".post-body", ".article-body", ".article-content",
    ".article__body", ".content-body", ".prose", "article", '[role="main"]', "main", "#content",
]

JUNK_LINE_RE = re.compile(
    r"^(advertisement|sponsored( content)?|share this:?|share|tweet|pin it|related posts?:?|you may also like:?|"
    r"read more|continue reading|loading\.*|click here|subscribe|print|email|comments?|leave a (comment|reply)|"
    r"previous( (page|part|chapter))?|next( (page|part|chapter))?|back to top|table of contents|"
    r"\d+ comments?|like this:?|related)$",
    re.I,
)

_BLOCK_TAGS = {
    "address", "article", "aside", "blockquote", "center", "dd", "details", "dialog", "div", "dl", "dt",
    "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header",
    "hgroup", "hr", "li", "main", "nav", "ol", "p", "pre", "section", "summary", "table", "tbody", "thead",
    "tfoot", "tr", "td", "th", "ul", "caption", "body", "html",
}
_INLINE_MARKUP = {
    "b": "b", "strong": "b", "i": "i", "em": "i", "cite": "i", "dfn": "i", "var": "i",
    "u": "u", "ins": "u", "s": "strike", "del": "strike", "strike": "strike", "sup": "super", "sub": "sub",
}
_SKIP_NODES = (Comment, Doctype, Declaration, ProcessingInstruction)

# Sentinels for <br>: HARD may split paragraphs; SOFT (inside <b>/<i>) only breaks lines.
_BR = "⁣"
_SOFT_BR = "⁤"
_WS_RE = re.compile(r"[ \t\n\r\f\v ​  ]+")
_CTRL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
_TAG_RE = re.compile(r"<[^>]+>")


def esc(text: str) -> str:
    text = _CTRL_RE.sub("", text.replace(_BR, " ").replace(_SOFT_BR, " "))
    return _xml_escape(text)


def plain(markup: str) -> str:
    """Markup -> plain text (entities left intact only for &amp;/&lt;/&gt;)."""
    t = _TAG_RE.sub("", markup)
    return t.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&nbsp;", " ")


def text_len(node) -> int:
    return len(node.get_text(" ", strip=True)) if node is not None else 0


def _attr_sig(tag: Tag) -> str:
    cls = tag.get("class") or []
    if isinstance(cls, str):
        cls = [cls]
    return " ".join(cls) + " " + (tag.get("id") or "")


def _link_density(tag: Tag) -> float:
    total = text_len(tag)
    if not total:
        return 0.0
    linked = sum(len(a.get_text(" ", strip=True)) for a in tag.find_all("a"))
    return min(1.0, linked / total)


def _is_hidden(tag: Tag) -> bool:
    if tag.attrs is None:
        return False
    if tag.has_attr("hidden") or str(tag.get("aria-hidden", "")).lower() == "true":
        return True
    style = (tag.get("style") or "").replace(" ", "").lower()
    return "display:none" in style or "visibility:hidden" in style


def _decompose_all(tags: Iterable[Tag]) -> None:
    for t in list(tags):
        if not t.decomposed:
            t.decompose()


@dataclass
class Extracted:
    title: str
    blocks: List[Block] = field(default_factory=list)

    @property
    def text_len(self) -> int:
        return sum(len(plain(b.text)) for b in self.blocks)


# --------------------------------------------------------------------- title
_TITLE_SEPS = (" | ", " - ", " – ", " — ", " :: ", " » ", " · ")


def _clean_title(t: str) -> str:
    t = " ".join((t or "").split())
    for sep in _TITLE_SEPS:
        if sep in t:
            pieces = t.split(sep)
            head = sep.join(pieces[:-1]).strip()
            if len(pieces[-1]) <= 40 and len(head) >= 4:
                return head
    return t


def extract_title(doc: Document, candidate: Optional[Tag] = None) -> str:
    soup = doc.raw_soup
    if candidate is not None:
        h = candidate.find(["h1", "h2"])
        if h and 3 <= text_len(h) <= 200:
            return " ".join(h.get_text(" ", strip=True).split())
    og = soup.find("meta", attrs={"property": "og:title"}) or soup.find("meta", attrs={"name": "twitter:title"})
    if og and og.get("content", "").strip():
        return _clean_title(og["content"])
    if soup.title and soup.title.get_text(strip=True):
        return _clean_title(soup.title.get_text())
    h1 = soup.find("h1")
    if h1 and text_len(h1):
        return " ".join(h1.get_text(" ", strip=True).split())
    tail = doc.url.rstrip("/").rsplit("/", 1)[-1]
    return tail or doc.url


# ----------------------------------------------------------- content finding
def _strip_noise(soup: BeautifulSoup) -> None:
    _decompose_all(soup.find_all(_HARD_NOISE))
    _decompose_all([t for t in soup.find_all(True) if _is_hidden(t)])
    root = soup.body or soup
    total = text_len(root)

    def guarded_remove(tag: Tag) -> None:
        if tag.decomposed or tag.name in ("html", "body"):
            return
        if total and text_len(tag) > 0.5 * total:
            return  # wraps most of the page; removing it would remove the content
        tag.decompose()

    for t in list(soup.find_all(_SOFT_NOISE)):
        guarded_remove(t)
    for t in list(soup.find_all(True)):
        if t.decomposed:
            continue
        role = str(t.get("role", "")).lower()
        if role in NOISE_ROLES or NEG_RE.search(_attr_sig(t)):
            guarded_remove(t)


def _score_candidate(soup: BeautifulSoup) -> Optional[Tag]:
    scores = {}
    nodes = {}

    def add(node, value):
        if node is None or not isinstance(node, Tag) or node.name in ("html", "[document]"):
            return
        scores[id(node)] = scores.get(id(node), 0.0) + value
        nodes[id(node)] = node

    for el in soup.find_all(["p", "pre", "blockquote", "div", "section", "article", "td"]):
        if el.name in ("p", "pre", "blockquote"):
            txt = el.get_text(" ", strip=True)
            if len(txt) < 25:
                continue
            value = 1 + min(len(txt) / 100, 3) + txt.count(",") * 0.3
            add(el.parent, value)
            add(el.parent.parent if el.parent else None, value / 2)
        else:
            direct = "".join(s for s in el.find_all(string=True, recursive=False) if not isinstance(s, _SKIP_NODES))
            n = len(direct.strip())
            if n < 80:
                continue
            value = 1 + min(n / 100, 6) + direct.count(",") * 0.3
            add(el, value)
            add(el.parent, value / 2)

    best, best_score = None, 0.0
    for key, node in nodes.items():
        s = scores[key] * (1 - _link_density(node))
        sig = _attr_sig(node)
        if POS_RE.search(sig):
            s *= 1.25
        if NEG_RE.search(sig):
            s *= 0.5
        if s > best_score:
            best, best_score = node, s
    return best


def _find_candidate(soup: BeautifulSoup) -> Tag:
    for sel in KNOWN_CONTENT_SELECTORS:
        try:
            els = [e for e in soup.select(sel) if text_len(e) >= 250]
        except Exception:
            continue
        if els:
            return max(els, key=text_len)
    return _score_candidate(soup) or soup.body or soup


def _clean_candidate(node: Tag) -> None:
    total = text_len(node)
    for t in list(node.find_all(True)):
        if t.decomposed:
            continue
        sig = _attr_sig(t)
        tl = text_len(t)
        if NEG_RE.search(sig) and tl < 0.5 * total:
            t.decompose()
            continue
        if t.name in ("ul", "ol", "div", "table", "section", "nav", "p", "dl"):
            if tl and tl < 2000 and t.find("a") is not None:
                limit = 0.6 if t.name == "p" else 0.5
                if (t.name != "p" or tl < 300) and _link_density(t) > limit:
                    t.decompose()


def _remove_links_to(soup: BeautifulSoup, base_url: str, urls: Set[str]) -> None:
    """Remove the items that link to ``urls`` (used to cut a hub's link list from its intro)."""
    for a in list(soup.find_all("a", href=True)):
        if a.decomposed:
            continue
        u = absolutize(base_url, a.get("href"))
        if u and normalize_url(u) in urls:
            holder = a.find_parent(["li", "tr", "dt", "dd", "p"]) or a
            if not holder.decomposed:
                holder.decompose()


# ------------------------------------------------------------ block building
class _BlockBuilder:
    def __init__(self) -> None:
        self.blocks: List[Block] = []
        self.list_depth = 0
        self.pending_marker = ""

    def build(self, root: Tag) -> List[Block]:
        self._walk(root, "p")
        return self.blocks

    # Inline rendering -----------------------------------------------------
    def _inline(self, node, soft: bool = False) -> str:
        if isinstance(node, _SKIP_NODES):
            return ""
        if isinstance(node, NavigableString):
            return esc(str(node))
        if not isinstance(node, Tag):
            return ""
        if node.name == "br":
            return _SOFT_BR if soft else _BR
        mark = _INLINE_MARKUP.get(node.name)
        inner = "".join(self._inline(c, soft=soft or bool(mark)) for c in node.children)
        if mark and inner.strip():
            return f"<{mark}>{inner}</{mark}>"
        if node.name in _BLOCK_TAGS:
            return f" {inner} "
        return inner

    # Block walking --------------------------------------------------------
    def _flush(self, buf: List[str], kind: str) -> None:
        if not buf:
            return
        raw = "".join(buf)
        buf.clear()
        raw = _WS_RE.sub(" ", raw)
        # Two or more <br> in a row = paragraph break; a single one = line break.
        chunks = re.split(f"(?:\\s*{_BR}\\s*){{2,}}", raw)
        for chunk in chunks:
            text = re.sub(f"\\s*[{_BR}{_SOFT_BR}]\\s*", "<br/>", chunk.strip())
            text = re.sub(r"^(?:<br/>\s*)+|(?:\s*<br/>)+$", "", text).strip()
            if not plain(text).strip():
                continue
            marker = ""
            if kind == "li":
                marker, self.pending_marker = self.pending_marker, ""
            self.blocks.append(Block(kind=kind, text=text, level=max(0, self.list_depth - 1), marker=marker))

    def _walk(self, node: Tag, kind: str) -> None:
        buf: List[str] = []
        for child in node.children:
            if isinstance(child, _SKIP_NODES):
                continue
            if isinstance(child, NavigableString):
                buf.append(esc(str(child)))
                continue
            if not isinstance(child, Tag):
                continue
            if child.name == "br":
                buf.append(_BR)
            elif child.name in _BLOCK_TAGS:
                self._flush(buf, kind)
                self._block(child, kind)
            else:
                buf.append(self._inline(child))
        self._flush(buf, kind)

    def _block(self, tag: Tag, kind: str) -> None:
        name = tag.name
        if name in ("h1", "h2", "h3", "h4", "h5", "h6"):
            text = _WS_RE.sub(" ", self._inline(tag, soft=True).replace(_SOFT_BR, " ")).strip()
            if plain(text).strip():
                self.blocks.append(Block(kind="h", text=text, level=2 if name in ("h1", "h2") else 3))
        elif name in ("ul", "ol"):
            self.list_depth += 1
            n = 0
            for child in tag.children:
                if isinstance(child, Tag) and child.name == "li":
                    n += 1
                    self.pending_marker = f"{n}." if name == "ol" else "•"
                    self._walk(child, "li")
                    self.pending_marker = ""
                elif isinstance(child, Tag):
                    self._walk(child, "li")
            self.list_depth -= 1
        elif name == "li":
            self.pending_marker = self.pending_marker or "•"
            self._walk(tag, "li")
        elif name == "blockquote":
            self._walk(tag, "quote")
        elif name == "pre":
            text = tag.get_text()
            if text.strip():
                self.blocks.append(Block(kind="pre", text=esc(text.strip("\n"))))
        elif name == "hr":
            if self.blocks and self.blocks[-1].kind != "hr":
                self.blocks.append(Block(kind="hr"))
        elif name == "table":
            self._table(tag, kind)
        elif name in ("dt",):
            self._walk(tag, kind)
            if self.blocks and self.blocks[-1].kind == kind and not self.blocks[-1].text.startswith("<b>"):
                self.blocks[-1].text = f"<b>{self.blocks[-1].text}</b>"
        else:
            self._walk(tag, kind)

    def _table(self, table: Tag, kind: str) -> None:
        for tr in table.find_all("tr"):
            if tr.find_parent("table") is not table:
                continue  # nested table: handled when its cell is walked
            cells = [c for c in tr.find_all(["td", "th"], recursive=False)]
            layout = any(c.find(["p", "div", "table", "ul", "ol", "br"]) for c in cells)
            if layout:
                for c in cells:
                    self._walk(c, kind)
            else:
                parts = [_WS_RE.sub(" ", self._inline(c, soft=True).replace(_SOFT_BR, " ")).strip() for c in cells]
                parts = [p for p in parts if plain(p).strip()]
                if parts:
                    self.blocks.append(Block(kind=kind, text="  |  ".join(parts)))


def _post_process(blocks: List[Block], title: str) -> List[Block]:
    out: List[Block] = []
    norm_title = " ".join(title.lower().split())
    for b in blocks:
        txt = " ".join(plain(b.text).split())
        if b.kind != "hr" and not txt:
            continue
        if b.kind in ("p", "li", "h") and len(txt) < 60 and JUNK_LINE_RE.match(txt.strip(" :|·-–—»«›‹>")):
            continue
        out.append(b)
    # Drop a leading heading that just repeats the page title (we print our own heading).
    while out and out[0].kind in ("h", "p") and " ".join(plain(out[0].text).lower().split()) == norm_title:
        out.pop(0)
    while out and out[0].kind == "hr":
        out.pop(0)
    while out and out[-1].kind == "hr":
        out.pop()
    return out


# -------------------------------------------------------------------- public
def extract(doc: Document, content_selector: str = "", exclude_urls: Optional[Set[str]] = None,
            log=None) -> Extracted:
    """Extract the title and the cleaned main-content blocks of ``doc``."""
    soup: Optional[BeautifulSoup] = None
    candidate: Optional[Tag] = None

    if content_selector.strip():
        try:
            html = select_content_html(doc, content_selector)
        except SelectorError as exc:
            html = None
            if log:
                log(f"  ! {exc} - falling back to automatic detection.")
        if html:
            soup = make_soup(html)
            _decompose_all(soup.find_all(_HARD_NOISE))
            candidate = soup.body or soup
        elif log and html is None:
            log("  · Content selector matched nothing on this page; using automatic detection.")

    if candidate is None:
        soup = doc.fresh_soup()
        if exclude_urls:
            _remove_links_to(soup, doc.base_url, exclude_urls)
        _strip_noise(soup)
        candidate = _find_candidate(soup)
        _clean_candidate(candidate)

    title = extract_title(doc, candidate)
    blocks = _post_process(_BlockBuilder().build(candidate), title)
    soup = None  # release the tree promptly
    return Extracted(title=title, blocks=blocks)
