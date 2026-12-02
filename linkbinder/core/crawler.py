"""Queue processing: strictly top-to-bottom, auto-detecting single pages, hubs and chains."""

import threading
from typing import Callable, List, Optional, Set, Tuple

from ..models import ItemResult, Part, Settings
from ..security.scratch import ScratchSpace
from .detect import Hub, detect_hub, find_next, strip_part_suffix
from .document import Document
from .extractor import Extracted, extract
from .fetcher import Cancelled, Fetcher, RateLimited
from .urls import normalize_url

# progress(item_index, item_total, part_index, part_total_or_None, message)
ProgressFn = Callable[[int, int, int, Optional[int], str], None]

MIN_USEFUL_TEXT = 200        # below this we retry with a headless browser (auto mode)
HUB_INTRO_MIN_TEXT = 1000    # hub page's own text worth keeping as an "Introduction"
CONTENT_PAGE_MIN_TEXT = 1500  # a page this long with only 2-3 part links is a chapter, not an index
MAX_HUB_INDEX_PAGES = 50
MAX_CHAIN_PER_PART = 100


class Crawler:
    def __init__(self, settings: Settings, scratch: ScratchSpace, log: Callable[[str], None],
                 progress: ProgressFn, cancel_event: threading.Event, renderer=None):
        self.s = settings
        self.log = log
        self.progress = progress
        self.cancel = cancel_event
        self.fetcher = Fetcher(settings, scratch, log, cancel_event, renderer=renderer)
        self._pages = 0
        self._item_idx = 0
        self._item_total = 0
        self._rl_in_row = 0
        self.warnings: List[str] = []  # flagged problems shown to the user after the run

    # ------------------------------------------------------------------ API
    def run(self, urls: List[str]) -> List[ItemResult]:
        results: List[ItemResult] = []
        self._item_total = len(urls)
        for i, url in enumerate(urls):
            self.fetcher.check_cancel()
            self._item_idx = i
            self._pages = 0
            self._rl_in_row = 0
            self.log(f"[{i + 1}/{len(urls)}] {url}")
            self.progress(i, len(urls), 0, None, f"Link {i + 1} of {len(urls)} — loading")
            try:
                item = self._process(url)
            except Cancelled:
                raise
            except RateLimited as exc:
                self._warn(f"{exc.host} refused to send pages (HTTP 429 Too Many Requests). Wait a while, or raise "
                           f"the delay between requests, then try again.")
                item = ItemResult(url=url, title=url, error=str(exc))
            except Exception as exc:
                self.log(f"  ✗ Failed: {exc}")
                item = ItemResult(url=url, title=url, error=str(exc))
            n_parts = len(item.parts)
            if not item.error:
                self.log(f"  ✓ Done: “{item.title}” — {n_parts} part{'s' if n_parts != 1 else ''}")
            results.append(item)
        self.progress(len(urls), len(urls), 0, None, "All links processed")
        return results

    def close(self) -> None:
        self.fetcher.close()

    # ------------------------------------------------------------- helpers
    def _report(self, part_idx: int, part_total: Optional[int], msg: str) -> None:
        self.progress(self._item_idx, self._item_total, part_idx, part_total,
                      f"Link {self._item_idx + 1} of {self._item_total} — {msg}")

    def _warn(self, msg: str) -> None:
        if msg not in self.warnings:
            self.warnings.append(msg)
        self.log(f"  ⚠ {msg}")

    def _budget_left(self) -> bool:
        return self._pages < self.s.max_pages_per_link

    def _load(self, url: str, visited: Set[str]) -> Tuple[Document, Extracted]:
        """Fetch + extract, falling back to a headless browser when little text comes back."""
        try:
            page = self.fetcher.fetch(url)
            self._rl_in_row = 0
        except RateLimited:
            self._rl_in_row += 1
            raise
        self._pages += 1
        visited.add(normalize_url(url))
        visited.add(normalize_url(page.final_url))
        doc = Document(page.final_url, page.html, rendered=page.rendered)
        ex = extract(doc, self.s.content_selector, log=self.log)
        if (ex.text_len < MIN_USEFUL_TEXT and not page.rendered and self.s.js_mode == "auto"
                and self.fetcher.can_render()):
            self.log("  · Little text found; retrying with the headless browser…")
            try:
                page = self.fetcher.fetch(url, force_render=True)
                doc2 = Document(page.final_url, page.html, rendered=True)
                ex2 = extract(doc2, self.s.content_selector, log=self.log)
                if ex2.text_len > ex.text_len:
                    visited.add(normalize_url(page.final_url))
                    return doc2, ex2
            except Cancelled:
                raise
            except Exception as exc:
                self.log(f"  ! Browser retry failed: {exc}")
        return doc, ex

    # ------------------------------------------------------------ pipeline
    def _process(self, url: str) -> ItemResult:
        visited: Set[str] = set()
        doc, ex = self._load(url, visited)
        hub = detect_hub(doc, self.s.link_selector, log=self.log)

        is_hub = False
        if hub:
            if hub.by_selector:
                is_hub = True
            elif hub.self_listed:
                self.log("  · This page is one part of a listed series; following the chain from here.")
            # A long article is only an index when its links clearly say "Chapter/Part N".
            elif ex.text_len >= CONTENT_PAGE_MIN_TEXT and (len(hub.links) <= 3 or not hub.part_words):
                is_hub = False  # chapter page with prev/next chapter links
            else:
                is_hub = True

        if is_hub:
            return self._process_hub(url, doc, ex, hub)
        return self._process_chain(url, doc, ex, visited)

    def _process_hub(self, url: str, doc: Document, ex: Extracted, hub: Hub) -> ItemResult:
        visited: Set[str] = {normalize_url(url), normalize_url(doc.url)}
        links = list(hub.links)
        known = {normalize_url(u) for u, _ in links}

        # The index itself may be paginated (chapters 1-50 on page 1, 51-100 on page 2…)
        index_doc, pages = doc, 1
        while pages < MAX_HUB_INDEX_PAGES and self._budget_left():
            nxt = find_next(index_doc, "", visited, known)
            if not nxt or not self.fetcher.allowed_by_robots(nxt):
                break
            self._report(0, None, f"reading index page {pages + 1}")
            page = self.fetcher.fetch(nxt)
            self._pages += 1
            visited.add(normalize_url(nxt))
            visited.add(normalize_url(page.final_url))
            nd = Document(page.final_url, page.html, rendered=page.rendered)
            more = detect_hub(nd, self.s.link_selector)
            if not more:
                break
            added = 0
            for u, t in more.links:
                k = normalize_url(u)
                if k not in known:
                    known.add(k)
                    links.append((u, t))
                    added += 1
            if not added:
                break
            index_doc, pages = nd, pages + 1

        title = ex.title
        self.log(f"  · Multi-part index detected: {len(links)} part link(s).")
        item = ItemResult(url=url, title=title)

        intro = extract(doc, self.s.content_selector, exclude_urls=known) if not self.s.content_selector else ex
        if intro.text_len >= HUB_INTRO_MIN_TEXT:
            item.parts.append(Part(title=title, url=doc.url, blocks=intro.blocks, is_intro=True))

        total = len(links)
        for j, (u, label) in enumerate(links):
            self.fetcher.check_cancel()
            if normalize_url(u) in visited:
                continue
            if not self._budget_left():
                self.log(f"  ! Reached the limit of {self.s.max_pages_per_link} pages for this link; stopping.")
                break
            if not self.fetcher.allowed_by_robots(u):
                self.log(f"  · Skipped (the site's robots.txt asks crawlers not to open it): {u}")
                continue
            self._report(j, total, f"part {j + 1} of {total}")
            self.log(f"  → Part {j + 1}/{total}: {label or u}")
            try:
                item.parts.append(self._load_part(u, label, visited, known))
            except Cancelled:
                raise
            except RateLimited as exc:
                item.parts.append(Part(title=label or u, url=u, error=str(exc)))
                if self._rl_in_row >= 2:
                    self._warn(f"{exc.host} keeps refusing requests (HTTP 429 Too Many Requests), so this link was "
                               f"stopped early. Wait a while, or raise the delay between requests, then try again.")
                    break
            except Exception as exc:
                self.log(f"    ✗ {exc}")
                item.parts.append(Part(title=label or u, url=u, error=str(exc)))
        return item

    def _load_part(self, url: str, label: str, visited: Set[str], hub_links: Set[str]) -> Part:
        doc, ex = self._load(url, visited)
        use_label = label and len(label) >= 4 and not label.strip().isdigit()
        part = Part(title=label if use_label else (ex.title or label or url), url=doc.url, blocks=list(ex.blocks))
        if not ex.blocks:
            self.log("    ! No readable text found on this page.")
        # A single part can itself span several pages ("page 1 2 3" inside a chapter).
        cur, cur_title, hops = doc, ex.title, 0
        while hops < MAX_CHAIN_PER_PART and self._budget_left():
            nxt = find_next(cur, self.s.next_selector, visited, hub_links, cur_title, log=self.log)
            if not nxt or not self.fetcher.allowed_by_robots(nxt):
                break
            hops += 1
            self.log(f"    → continuation page {hops + 1}")
            cur, ex2 = self._load(nxt, visited)
            cur_title = ex2.title
            part.blocks.extend(ex2.blocks)
        return part

    def _process_chain(self, url: str, doc: Document, ex: Extracted, visited: Set[str]) -> ItemResult:
        item = ItemResult(url=url, title=ex.title)
        item.parts.append(Part(title=ex.title, url=doc.url, blocks=list(ex.blocks)))
        if not ex.blocks:
            self.log("  ! No readable text found on this page.")
        cur, cur_title, n = doc, ex.title, 1
        while self._budget_left():
            self.fetcher.check_cancel()
            nxt = find_next(cur, self.s.next_selector, visited, set(), cur_title, log=self.log)
            if not nxt or not self.fetcher.allowed_by_robots(nxt):
                break
            n += 1
            self._report(n - 1, None, f"part {n}")
            self.log(f"  → Next part {n}: {nxt}")
            try:
                cur, ex2 = self._load(nxt, visited)
            except Cancelled:
                raise
            except Exception as exc:
                self.log(f"    ✗ {exc}")
                item.parts.append(Part(title=f"Part {n}", url=nxt, error=str(exc)))
                if isinstance(exc, RateLimited):
                    self._warn(f"{exc.host} refused more pages (HTTP 429 Too Many Requests); the chain was cut short.")
                break
            cur_title = ex2.title
            item.parts.append(Part(title=ex2.title, url=cur.url, blocks=list(ex2.blocks)))
        else:
            self.log(f"  ! Reached the limit of {self.s.max_pages_per_link} pages for this link; stopping.")
        if len(item.parts) == 1:
            self.log("  · Single page (no sub-parts or next-page links found).")
        else:
            item.title = strip_part_suffix(item.title)
        return item
