"""URL helpers: normalisation for visited-tracking, same-site checks, user input coercion."""

import re
from typing import Optional
from urllib.parse import urljoin, urlsplit, urlunsplit

_SCHEMES = ("http", "https")


def normalize_url(url: str) -> str:
    """Canonical form used for duplicate / loop detection."""
    s = urlsplit(url.strip())
    scheme = s.scheme.lower()
    netloc = s.netloc.lower()
    if (scheme == "http" and netloc.endswith(":80")) or (scheme == "https" and netloc.endswith(":443")):
        netloc = netloc.rsplit(":", 1)[0]
    path = s.path or "/"
    if len(path) > 1 and path.endswith("/"):
        path = path.rstrip("/") or "/"
    return urlunsplit((scheme, netloc, path, s.query, ""))


def host_key(url: str) -> str:
    host = (urlsplit(url).hostname or "").lower()
    return host[4:] if host.startswith("www.") else host


def same_site(a: str, b: str) -> bool:
    return host_key(a) == host_key(b)


def absolutize(base: str, href: Optional[str]) -> Optional[str]:
    """Resolve an href against ``base``; returns None for non-navigable links."""
    if not href:
        return None
    href = href.strip()
    if not href or href.startswith("#"):
        return None
    if re.match(r"^(javascript|mailto|tel|data|sms|ftp|file):", href, re.I):
        return None
    url = urljoin(base, href)
    if urlsplit(url).scheme.lower() not in _SCHEMES:
        return None
    return url.split("#", 1)[0]


def coerce_user_url(text: str) -> Optional[str]:
    """Turn a line typed/pasted by the user into a valid http(s) URL, or None."""
    t = text.strip().strip("<>\"'")
    if not t:
        return None
    if not re.match(r"^[a-z][a-z0-9+.-]*://", t, re.I):
        t = "https://" + t
    s = urlsplit(t)
    if s.scheme.lower() not in _SCHEMES or not s.hostname:
        return None
    host = s.hostname
    if "." not in host and host != "localhost":
        return None
    return t


def path_template(url: str) -> str:
    s = urlsplit(url)
    key = s.path + (("?" + s.query) if s.query else "")
    return re.sub(r"\d+", "{n}", key)


def _dir_and_leaf(url: str):
    path = urlsplit(url).path.rstrip("/")
    if "/" not in path:
        return "", path
    d, leaf = path.rsplit("/", 1)
    return d, leaf


_SEQ_HINT = re.compile(r"\d|part|chapter|chap|page|episode|section|lesson", re.I)


def strictly_similar(candidate: str, current: str) -> bool:
    """True when ``candidate`` plausibly continues ``current`` (same series/article)."""
    if not same_site(candidate, current):
        return False
    a, b = urlsplit(candidate), urlsplit(current)
    if a.path.rstrip("/") == b.path.rstrip("/"):
        return True  # only the query (e.g. ?page=2) differs
    if path_template(candidate) == path_template(current):
        return True
    d1, leaf1 = _dir_and_leaf(candidate)
    d2, _ = _dir_and_leaf(current)
    return d1 == d2 and bool(_SEQ_HINT.search(leaf1))


def loosely_similar(candidate: str, current: str) -> bool:
    if strictly_similar(candidate, current):
        return True
    if not same_site(candidate, current):
        return False
    d1, _ = _dir_and_leaf(candidate)
    d2, _ = _dir_and_leaf(current)
    return d1 == d2 or bool(_SEQ_HINT.search(urlsplit(candidate).path))
