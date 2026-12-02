"""A fetched HTML page with lazily-built parse trees."""

from typing import Optional

from bs4 import BeautifulSoup, Comment

from .urls import absolutize

# lxml is fast and enables XPath, but it is a native extension that some locked-down
# Windows machines (Smart App Control / WDAC) refuse to load. Fall back gracefully.
try:
    import lxml.html as _lxml_html
    HAVE_LXML = True
except ImportError:  # includes "DLL load failed"
    _lxml_html = None
    HAVE_LXML = False

PARSER = "lxml" if HAVE_LXML else "html.parser"


def make_soup(html) -> BeautifulSoup:
    return BeautifulSoup(html, PARSER)

_DROP_ALWAYS = ["script", "style", "noscript", "template"]


class Document:
    def __init__(self, url: str, html: str, rendered: bool = False):
        self.url = url
        self.html = html or ""
        self.rendered = rendered
        self._raw: Optional[BeautifulSoup] = None
        self._tree = None
        self._base: Optional[str] = None

    def fresh_soup(self) -> BeautifulSoup:
        """A new, mutable parse tree (extraction mutates it heavily)."""
        soup = make_soup(self.html)
        for t in soup.find_all(_DROP_ALWAYS):
            if not t.decomposed:
                t.decompose()
        for c in soup.find_all(string=lambda s: isinstance(s, Comment)):
            c.extract()
        return soup

    @property
    def raw_soup(self) -> BeautifulSoup:
        """Read-only tree with scripts/styles removed; used for link discovery."""
        if self._raw is None:
            self._raw = self.fresh_soup()
        return self._raw

    @property
    def lxml_tree(self):
        if not HAVE_LXML:
            raise RuntimeError("XPath selectors need the lxml library, which could not be loaded on this "
                               "computer. Use a CSS selector instead.")
        if self._tree is None:
            parser = _lxml_html.HTMLParser(encoding="utf-8")
            data = self.html.encode("utf-8", "replace") if self.html.strip() else b"<html></html>"
            self._tree = _lxml_html.document_fromstring(data, parser=parser)
        return self._tree

    @property
    def base_url(self) -> str:
        if self._base is None:
            base = self.url
            tag = self.raw_soup.find("base", href=True)
            if tag:
                resolved = absolutize(self.url, tag.get("href"))
                if resolved:
                    base = resolved
            self._base = base
        return self._base

    def release(self) -> None:
        """Drop parse trees and raw HTML so they can be garbage collected."""
        self._raw = None
        self._tree = None
        self.html = ""
