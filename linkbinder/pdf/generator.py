"""Book-style PDF assembly: cover, clickable table of contents, one section per queue link.

The PDF is built entirely in memory; it only touches disk once, already
encrypted when a password is set.
"""

import datetime as _dt
import io
import re
from pathlib import Path
from typing import Callable, Dict, List, Optional
from xml.sax.saxutils import escape

from reportlab.lib import colors
from reportlab.lib.enums import TA_CENTER, TA_JUSTIFY, TA_LEFT
from reportlab.lib.pagesizes import A4, LETTER
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import inch
from reportlab.platypus import (BaseDocTemplate, CondPageBreak, Frame, NextPageTemplate, PageBreak, PageTemplate,
                                Paragraph, Spacer)
from reportlab.platypus.flowables import HRFlowable
from reportlab.platypus.tableofcontents import TableOfContents

from ..models import Block, ItemResult, Settings
from ..security.encryption import encrypt_pdf_bytes, write_atomic
from .fonts import FontSet, get_fonts

INK = colors.HexColor("#111827")
MUTED = colors.HexColor("#6B7280")
RULE = colors.HexColor("#E5E7EB")
_TAG_RE = re.compile(r"<[^>]+>")


class TocHeading(Paragraph):
    """A heading that registers itself in the TOC and PDF outline, and never splits."""

    def __init__(self, text, style, *, key: str, level: int, outline: str, in_toc: bool):
        super().__init__(text, style)
        self.toc_key = key
        self.toc_level = level
        self.toc_outline = outline
        self.toc_in_toc = in_toc
        self.toc_text = text

    def split(self, availWidth, availHeight):
        return []  # move whole heading to the next page instead of splitting it


class _Doc(BaseDocTemplate):
    def __init__(self, buf, fonts: FontSet, **kw):
        super().__init__(buf, **kw)
        self.fonts = fonts
        frame = Frame(self.leftMargin, self.bottomMargin, self.width, self.height, id="body",
                      leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
        self.addPageTemplates([
            PageTemplate(id="cover", frames=[frame]),
            PageTemplate(id="main", frames=[frame], onPage=self._decorate),
        ])

    def _decorate(self, canv, doc):
        canv.saveState()
        canv.setFont(self.fonts.head, 8.5)
        canv.setFillColor(MUTED)
        canv.drawCentredString(doc.pagesize[0] / 2.0, 0.55 * inch, str(canv.getPageNumber()))
        canv.restoreState()

    def afterFlowable(self, flowable):
        if isinstance(flowable, TocHeading):
            key = flowable.toc_key
            self.canv.bookmarkPage(key)
            self.canv.addOutlineEntry(flowable.toc_outline, key, level=flowable.toc_level, closed=False)
            if flowable.toc_in_toc:
                self.notify("TOCEntry", (flowable.toc_level, flowable.toc_text, self.page, key))


def _styles(f: FontSet) -> Dict[str, ParagraphStyle]:
    body = ParagraphStyle("body", fontName=f.body, fontSize=11, leading=16.5, textColor=INK,
                          alignment=TA_JUSTIFY, spaceAfter=7.5, allowWidows=0, allowOrphans=0)
    return {
        "body": body,
        "cover_title": ParagraphStyle("cover_title", fontName=f.head_bold, fontSize=30, leading=36,
                                      textColor=INK, alignment=TA_LEFT, spaceAfter=14),
        "cover_meta": ParagraphStyle("cover_meta", fontName=f.head, fontSize=11, leading=16, textColor=MUTED),
        "toc_title": ParagraphStyle("toc_title", fontName=f.head_bold, fontSize=20, leading=26,
                                    textColor=INK, spaceAfter=18),
        "item_title": ParagraphStyle("item_title", fontName=f.head_bold, fontSize=22, leading=28,
                                     textColor=INK, spaceAfter=6),
        "source": ParagraphStyle("source", fontName=f.head, fontSize=8.5, leading=12, textColor=MUTED,
                                 spaceAfter=22),
        "part": ParagraphStyle("part", fontName=f.head_bold, fontSize=15, leading=20, textColor=INK,
                               spaceBefore=16, spaceAfter=10),
        "h2": ParagraphStyle("h2", fontName=f.head_bold, fontSize=13, leading=18, textColor=INK,
                             spaceBefore=10, spaceAfter=6),
        "h3": ParagraphStyle("h3", fontName=f.head_bold, fontSize=11.5, leading=16, textColor=INK,
                             spaceBefore=8, spaceAfter=4),
        "quote": ParagraphStyle("quote", parent=body, fontName=f.body_italic, leftIndent=24, rightIndent=24,
                                textColor=colors.HexColor("#374151"), alignment=TA_LEFT),
        "pre": ParagraphStyle("pre", fontName=f.mono, fontSize=8.5, leading=11.5, textColor=INK,
                              backColor=colors.HexColor("#F9FAFB"), borderPadding=6, leftIndent=6,
                              rightIndent=6, spaceBefore=4, spaceAfter=10, alignment=TA_LEFT),
        "note": ParagraphStyle("note", fontName=f.body_italic, fontSize=10, leading=14, textColor=MUTED,
                               spaceAfter=8),
        "toc0": ParagraphStyle("toc0", fontName=f.body, fontSize=11.5, leading=17, textColor=INK,
                               leftIndent=0, firstLineIndent=0, spaceBefore=3),
        "toc1": ParagraphStyle("toc1", fontName=f.body, fontSize=10, leading=14, textColor=MUTED,
                               leftIndent=18, firstLineIndent=0),
    }


class _Builder:
    def __init__(self, fonts: FontSet, styles: Dict[str, ParagraphStyle]):
        self.f = fonts
        self.st = styles
        self._li_styles: Dict[int, ParagraphStyle] = {}

    def para(self, markup: str, style: ParagraphStyle, which: str = "body", **kw) -> Paragraph:
        markup = self.f.sanitize(markup, which)
        try:
            return Paragraph(markup, style, **kw)
        except Exception:
            text = _TAG_RE.sub("", markup)
            try:
                return Paragraph(text, style, **kw)
            except Exception:
                return Paragraph(escape(text.replace("&", " ")), style, **kw)

    def li_style(self, level: int) -> ParagraphStyle:
        if level not in self._li_styles:
            indent = 18 + 16 * level
            self._li_styles[level] = ParagraphStyle(
                f"li{level}", parent=self.st["body"], alignment=TA_LEFT, leftIndent=indent,
                bulletIndent=indent - 13, bulletFontName=self.f.body, spaceAfter=3.5)
        return self._li_styles[level]

    def blocks(self, blocks: List[Block]) -> list:
        out = []
        for b in blocks:
            if b.kind == "p":
                out.append(self.para(b.text, self.st["body"]))
            elif b.kind == "h":
                out.append(CondPageBreak(0.9 * inch))
                out.append(self.para(b.text, self.st["h2" if b.level <= 2 else "h3"], "head"))
            elif b.kind == "li":
                marker = self.f.sanitize(escape(b.marker or "•"))
                out.append(self.para(b.text, self.li_style(b.level), bulletText=marker))
            elif b.kind == "quote":
                out.append(self.para(b.text, self.st["quote"]))
            elif b.kind == "pre":
                lines = [re.sub(r"^( +)", lambda m: "&nbsp;" * len(m.group(1)), ln) for ln in b.text.split("\n")]
                out.append(self.para("<br/>".join(lines), self.st["pre"], "mono"))
            elif b.kind == "hr":
                out.append(HRFlowable(width="25%", thickness=0.6, color=RULE, spaceBefore=8, spaceAfter=12,
                                      hAlign="CENTER"))
        return out


def _part_labels(item: ItemResult) -> List[str]:
    parts = item.parts
    titles = [(p.title or "").strip() for p in parts]
    non_intro = [t for p, t in zip(parts, titles) if not p.is_intro]
    distinct = (len(set(non_intro)) == len(non_intro)
                and all(t and t != item.title for t in non_intro))
    labels, n = [], 0
    for p, t in zip(parts, titles):
        if p.is_intro:
            labels.append("Introduction")
            continue
        n += 1
        labels.append(t if distinct else f"Part {n}")
    return labels


def build_pdf(items: List[ItemResult], out_path: Path, settings: Settings,
              log: Callable[[str], None] = lambda m: None) -> Path:
    fonts = get_fonts()
    if not fonts.unicode_body:
        log("  ! No TrueType font found; using built-in PDF fonts (non-Latin characters are transliterated).")
    st = _styles(fonts)
    b = _Builder(fonts, st)

    title = settings.doc_title.strip() or "Compiled Reading"
    pagesize = LETTER if settings.page_size.lower() == "letter" else A4
    buf = io.BytesIO()
    doc = _Doc(buf, fonts, pagesize=pagesize, leftMargin=1.0 * inch, rightMargin=1.0 * inch,
               topMargin=1.0 * inch, bottomMargin=1.0 * inch, title=title, author="",
               subject="Compiled locally from web pages", creator="LinkBinder")

    story: list = []
    # Cover
    n_parts = sum(len(i.parts) for i in items)
    story += [
        Spacer(1, 2.4 * inch),
        b.para(escape(title), st["cover_title"], "head"),
        HRFlowable(width="18%", thickness=1.2, color=INK, spaceBefore=2, spaceAfter=16, hAlign="LEFT"),
        b.para(escape(f"{len(items)} source link{'s' if len(items) != 1 else ''} · {n_parts} section"
                      f"{'s' if n_parts != 1 else ''}"), st["cover_meta"], "head"),
        b.para(escape(f"Compiled {_dt.date.today():%B %d, %Y}"), st["cover_meta"], "head"),
        NextPageTemplate("main"),
        PageBreak(),
    ]
    # Table of contents
    toc = TableOfContents(dotsMinLevel=0)
    toc.levelStyles = [st["toc0"], st["toc1"]]
    story += [b.para("Contents", st["toc_title"], "head"), toc]

    for idx, item in enumerate(items, start=1):
        story.append(PageBreak())
        heading = fonts.sanitize(escape(item.title or item.url), "head")
        story.append(TocHeading(heading, st["item_title"], key=f"item-{idx}", level=0,
                                outline=f"{idx}. {item.title or item.url}", in_toc=True))
        story.append(b.para(escape(item.url), st["source"], "head"))

        if item.error:
            story.append(b.para(escape(f"This link could not be retrieved: {item.error}"), st["note"]))
            continue
        if not item.parts:
            story.append(b.para("No readable text was found at this link.", st["note"]))
            continue

        labels = _part_labels(item)
        multi = len(item.parts) > 1
        for pidx, (part, label) in enumerate(zip(item.parts, labels), start=1):
            if multi:
                story.append(CondPageBreak(1.4 * inch))
                story.append(TocHeading(fonts.sanitize(escape(label), "head"), st["part"],
                                        key=f"item-{idx}-part-{pidx}", level=1, outline=label,
                                        in_toc=settings.toc_include_parts))
            if part.error:
                story.append(b.para(escape(f"This part could not be retrieved ({part.url}): {part.error}"),
                                    st["note"]))
            elif not part.blocks:
                story.append(b.para(escape(f"No readable text was found at {part.url}."), st["note"]))
            else:
                story.extend(b.blocks(part.blocks))

    doc.multiBuild(story)
    data = buf.getvalue()
    buf.close()
    story.clear()

    if settings.password:
        log("Encrypting PDF with AES-256…")
        data = encrypt_pdf_bytes(data, settings.password)
    write_atomic(Path(out_path), data)
    return Path(out_path)
