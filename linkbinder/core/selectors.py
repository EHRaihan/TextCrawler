"""User-supplied CSS / XPath selector support."""

import html
from typing import List, Optional, Tuple

from .document import Document, _lxml_html
from .urls import absolutize, normalize_url


class SelectorError(ValueError):
    pass


def is_xpath(selector: str) -> bool:
    s = selector.strip()
    return s.lower().startswith("xpath:") or s.startswith(("/", "./", "(/", "(."))


def _xpath_expr(selector: str) -> str:
    s = selector.strip()
    return s[6:].strip() if s.lower().startswith("xpath:") else s


def _clean(text: str) -> str:
    return " ".join((text or "").split())


def _run_xpath(doc: Document, selector: str):
    try:
        return doc.lxml_tree.xpath(_xpath_expr(selector))
    except Exception as exc:  # lxml.etree.XPathError and friends
        raise SelectorError(f"Invalid XPath '{selector}': {exc}") from exc


def _run_css(soup, selector: str):
    try:
        return soup.select(selector.strip())
    except Exception as exc:  # soupsieve.SelectorSyntaxError
        raise SelectorError(f"Invalid CSS selector '{selector}': {exc}") from exc


def select_links(doc: Document, selector: str) -> List[Tuple[str, str]]:
    """Return [(absolute_url, link_text)] in document order, de-duplicated."""
    raw: List[Tuple[Optional[str], str]] = []
    if is_xpath(selector):
        for r in _run_xpath(doc, selector):
            if isinstance(r, str):  # e.g. //a/@href
                parent = r.getparent() if hasattr(r, "getparent") else None
                text = parent.text_content() if parent is not None else ""
                raw.append((str(r), text))
            elif isinstance(getattr(r, "tag", None), str):
                anchors = [r] if r.tag == "a" else r.xpath(".//a[@href]")
                for a in anchors:
                    raw.append((a.get("href"), a.text_content()))
    else:
        for el in _run_css(doc.raw_soup, selector):
            anchors = [el] if el.name == "a" else el.select("a[href]")
            for a in anchors:
                raw.append((a.get("href"), a.get_text(" ", strip=True)))

    out, seen = [], set()
    for href, text in raw:
        url = absolutize(doc.base_url, href)
        if not url:
            continue
        key = normalize_url(url)
        if key in seen:
            continue
        seen.add(key)
        out.append((url, _clean(text)))
    return out


def select_content_html(doc: Document, selector: str) -> Optional[str]:
    """Outer HTML of every (outermost) element matched by ``selector``."""
    chunks: List[str] = []
    if is_xpath(selector):
        matches = _run_xpath(doc, selector)
        elements = [m for m in matches if isinstance(getattr(m, "tag", None), str)]
        ids = {id(e) for e in elements}
        for m in matches:
            if isinstance(m, str):
                chunks.append("<p>" + html.escape(str(m)) + "</p>")
                continue
            if not isinstance(getattr(m, "tag", None), str):
                continue
            if any(id(anc) in ids for anc in m.iterancestors()):
                continue  # nested inside another match
            chunks.append(_lxml_html.tostring(m, encoding="unicode"))
    else:
        soup = doc.fresh_soup()
        matches = _run_css(soup, selector)
        ids = {id(e) for e in matches}
        for m in matches:
            if any(id(p) in ids for p in m.parents):
                continue
            chunks.append(str(m))
    if not chunks:
        return None
    return "<html><body><div>" + "\n".join(chunks) + "</div></body></html>"
