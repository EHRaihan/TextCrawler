"""Book-style PDF assembly with user customisation (same option set as the Android app).

Cover, clickable table of contents, one section per queue link, page size /
orientation / margins, font family / size / line spacing / alignment /
paragraph style, page colour themes, page numbers ("Page X of Y"), running
header, watermark, metadata, and AES-256 with print/copy permissions.

The PDF is built entirely in memory; it only touches disk once, already
encrypted when a password is set.
"""

import datetime as _dt
import io
import math
import re
from pathlib import Path
from typing import Callable, Dict, List
from xml.sax.saxutils import escape

from reportlab.lib import colors
from reportlab.lib.enums import TA_JUSTIFY, TA_LEFT
from reportlab.lib.styles import ParagraphStyle
from reportlab.pdfgen import canvas as rl_canvas
from reportlab.platypus import (BaseDocTemplate, CondPageBreak, Frame, NextPageTemplate, PageBreak, PageTemplate,
                                Paragraph, Spacer)
from reportlab.platypus.flowables import HRFlowable
from reportlab.platypus.tableofcontents import TableOfContents

from ..models import NUMBER_FORMATS, PAGE_SIZES, THEMES, Block, ItemResult, Settings
from ..security.encryption import encrypt_pdf_bytes, write_atomic
from .fonts import FontSet, get_fonts

_TAG_RE = re.compile(r"<[^>]+>")


class TocHeading(Paragraph):
    """A heading that registers itself in the TOC and PDF outline, and never splits."""

    def __init__(self, text, style, *, key: str, level: int, outline: str, in_toc: bool, section: str = ""):
        super().__init__(text, style)
        self.toc_key = key
        self.toc_level = level
        self.toc_outline = outline
        self.toc_in_toc = in_toc
        self.toc_text = text
        self.section = section

    def split(self, availWidth, availHeight):
        return []  # move the whole heading to the next page instead of splitting it


def _make_canvas(s: Settings, fonts: FontSet, doc_title: str, theme):
    """Canvas that draws page numbers/headers after layout, so 'Page X of Y' knows Y."""
    _, text_hex, muted_hex = theme
    muted = colors.HexColor(muted_hex)
    fmt = NUMBER_FORMATS.get(s.number_format, "{n}")

    class NumberedCanvas(rl_canvas.Canvas):
        def __init__(self, *a, **kw):
            super().__init__(*a, **kw)
            self._saved = []
            self.lb_section = ""
            self.lb_is_cover = False

        def showPage(self):
            self._saved.append(dict(self.__dict__))
            self._startPage()

        def save(self):
            total = len(self._saved)
            for state in self._saved:
                self.__dict__.update(state)
                if not self.lb_is_cover:
                    self._chrome(total)
                super().showPage()
            super().save()

        def _chrome(self, total: int):
            w, h = self._pagesize
            m = s.margin_mm * 72 / 25.4
            self.saveState()
            self.setFont(fonts.head, max(7.0, min(10.0, s.font_size * 0.78)))
            self.setFillColor(muted)
            top_y, bottom_y = h - m * 0.55, m * 0.45
            number_top = s.number_position == "top_right"
            if s.running_header != "none":
                text = doc_title if s.running_header == "document" else self.lb_section
                if text:
                    avail = (w - 2 * m) - (60 if number_top else 0)
                    while text and self.stringWidth(text) > avail:
                        text = text[:-2] + "…" if len(text) > 2 else ""
                    if number_top:
                        self.drawString(m, top_y, text)
                    else:
                        self.drawCentredString(w / 2, top_y, text)
            if s.page_numbers:
                label = fmt.format(n=self._pageNumber, total=total)
                if s.number_position == "bottom_right":
                    self.drawRightString(w - m, bottom_y, label)
                elif number_top:
                    self.drawRightString(w - m, top_y, label)
                else:
                    self.drawCentredString(w / 2, bottom_y, label)
            self.restoreState()

    return NumberedCanvas


class _Doc(BaseDocTemplate):
    def __init__(self, buf, s: Settings, theme, **kw):
        super().__init__(buf, **kw)
        self.s = s
        self.bg, self.fg, self.muted = (colors.HexColor(c) for c in theme)
        frame = Frame(self.leftMargin, self.bottomMargin, self.width, self.height, id="body",
                      leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
        cover = PageTemplate(id="cover", frames=[frame], onPage=self._cover_page)
        main = PageTemplate(id="main", frames=[frame], onPage=self._page)
        # The first template is used for page 1: the cover only when there is one.
        self.addPageTemplates([cover, main] if s.cover_page else [main, cover])

    def _background(self, canv):
        if self.s.theme != "white":
            canv.saveState()
            canv.setFillColor(self.bg)
            canv.rect(0, 0, self.pagesize[0], self.pagesize[1], stroke=0, fill=1)
            canv.restoreState()

    def _cover_page(self, canv, doc):
        canv.lb_is_cover = True
        self._background(canv)

    def _page(self, canv, doc):
        canv.lb_is_cover = False
        self._background(canv)
        text = self.s.watermark.strip()
        if text:
            w, h = self.pagesize
            canv.saveState()
            canv.setFillColor(self.fg)
            canv.setFillAlpha(max(0.02, min(0.5, self.s.watermark_opacity)))
            canv.translate(w / 2, h / 2)
            canv.rotate(math.degrees(math.atan2(h, w)))
            font = "Helvetica-Bold"
            size = 72 * (math.hypot(w, h) * 0.6) / max(1.0, canv.stringWidth(text, font, 72))
            canv.setFont(font, max(18, min(160, size)))
            canv.drawCentredString(0, -size / 3, text)
            canv.restoreState()

    def afterFlowable(self, flowable):
        if isinstance(flowable, TocHeading):
            key = flowable.toc_key
            if flowable.toc_level == 0:
                self.canv.lb_section = flowable.section
            self.canv.bookmarkPage(key)
            self.canv.addOutlineEntry(flowable.toc_outline, key, level=flowable.toc_level, closed=False)
            if flowable.toc_in_toc:
                self.notify("TOCEntry", (flowable.toc_level, flowable.toc_text, self.page, key))


def _body_fonts(f: FontSet, choice: str):
    """(regular, bold, italic, which-sanitizer) for the chosen body font."""
    if choice == "sans":
        return f.head, f.head_bold, f.head, "head"
    if choice == "mono":
        return f.mono, f.mono, f.mono, "mono"
    return f.body, f.body_bold, f.body_italic, "body"


def _styles(f: FontSet, s: Settings, theme) -> Dict[str, ParagraphStyle]:
    _, fg_hex, muted_hex = theme
    ink, muted = colors.HexColor(fg_hex), colors.HexColor(muted_hex)
    fs = max(6.0, min(28.0, s.font_size))
    lead = fs * max(1.0, min(2.5, s.line_spacing))
    reg, _bold, ital, _ = _body_fonts(f, s.font)
    indented = s.paragraph_style == "indented"
    body = ParagraphStyle(
        "body", fontName=reg, fontSize=fs, leading=lead, textColor=ink,
        alignment=TA_JUSTIFY if s.align == "justified" else TA_LEFT,
        spaceAfter=fs * (0.12 if indented else 0.7), firstLineIndent=fs * 1.8 if indented else 0,
        allowWidows=0, allowOrphans=0,
    )
    return {
        "body": body,
        "cover_title": ParagraphStyle("cover_title", fontName=f.head_bold, fontSize=fs * 2.7, leading=fs * 3.2,
                                      textColor=ink, alignment=TA_LEFT, spaceAfter=14),
        "cover_meta": ParagraphStyle("cover_meta", fontName=f.head, fontSize=fs, leading=fs * 1.5, textColor=muted),
        "toc_title": ParagraphStyle("toc_title", fontName=f.head_bold, fontSize=fs * 1.8, leading=fs * 2.3,
                                    textColor=ink, spaceAfter=18),
        "item_title": ParagraphStyle("item_title", fontName=f.head_bold, fontSize=fs * 2, leading=fs * 2.5,
                                     textColor=ink, spaceAfter=6),
        "source": ParagraphStyle("source", fontName=f.head, fontSize=fs * 0.75, leading=fs * 1.1, textColor=muted,
                                 spaceAfter=fs * 2),
        "part": ParagraphStyle("part", fontName=f.head_bold, fontSize=fs * 1.36, leading=fs * 1.8, textColor=ink,
                               spaceBefore=fs * 1.4, spaceAfter=fs * 0.9),
        "h2": ParagraphStyle("h2", fontName=f.head_bold, fontSize=fs * 1.18, leading=fs * 1.6, textColor=ink,
                             spaceBefore=fs * 0.9, spaceAfter=fs * 0.5),
        "h3": ParagraphStyle("h3", fontName=f.head_bold, fontSize=fs * 1.05, leading=fs * 1.45, textColor=ink,
                             spaceBefore=fs * 0.7, spaceAfter=fs * 0.35),
        "quote": ParagraphStyle("quote", parent=body, fontName=ital, leftIndent=fs * 2.2, rightIndent=fs * 2.2,
                                textColor=muted, alignment=TA_LEFT, firstLineIndent=0),
        "pre": ParagraphStyle("pre", fontName=f.mono, fontSize=fs * 0.78, leading=fs * 1.05, textColor=ink,
                              borderPadding=6, leftIndent=6, rightIndent=6, spaceBefore=4, spaceAfter=10,
                              alignment=TA_LEFT),
        "note": ParagraphStyle("note", fontName=ital, fontSize=fs * 0.9, leading=fs * 1.3, textColor=muted,
                               spaceAfter=8),
        "toc0": ParagraphStyle("toc0", fontName=reg, fontSize=fs * 1.04, leading=fs * 1.55, textColor=ink,
                               leftIndent=0, firstLineIndent=0, spaceBefore=3),
        "toc1": ParagraphStyle("toc1", fontName=reg, fontSize=fs * 0.9, leading=fs * 1.3, textColor=muted,
                               leftIndent=fs * 1.6, firstLineIndent=0),
    }


class _Builder:
    def __init__(self, fonts: FontSet, styles: Dict[str, ParagraphStyle], s: Settings, theme):
        self.f = fonts
        self.st = styles
        self.s = s
        self.which = _body_fonts(fonts, s.font)[3]
        self.rule = colors.HexColor(theme[2])
        self._li_styles: Dict[int, ParagraphStyle] = {}

    def para(self, markup: str, style: ParagraphStyle, which: str = "", **kw) -> Paragraph:
        markup = self.f.sanitize(markup, which or self.which)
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
            fs = self.st["body"].fontSize
            indent = fs * 1.6 + fs * 1.4 * level
            self._li_styles[level] = ParagraphStyle(
                f"li{level}", parent=self.st["body"], alignment=TA_LEFT, leftIndent=indent, firstLineIndent=0,
                bulletIndent=indent - fs * 1.2, bulletFontName=self.st["body"].fontName, spaceAfter=fs * 0.3)
        return self._li_styles[level]

    def hr(self, width="25%"):
        return HRFlowable(width=width, thickness=0.6, color=self.rule, spaceBefore=8, spaceAfter=12, hAlign="CENTER")

    def blocks(self, blocks: List[Block]) -> list:
        out = []
        for b in blocks:
            if b.kind == "p":
                out.append(self.para(b.text, self.st["body"]))
            elif b.kind == "h":
                out.append(CondPageBreak(self.st["body"].leading * 4))
                out.append(self.para(b.text, self.st["h2" if b.level <= 2 else "h3"], "head"))
            elif b.kind == "li":
                marker = self.f.sanitize(escape(b.marker or "•"), self.which)
                out.append(self.para(b.text, self.li_style(b.level), bulletText=marker))
            elif b.kind == "quote":
                out.append(self.para(b.text, self.st["quote"]))
            elif b.kind == "pre":
                lines = [re.sub(r"^( +)", lambda m: "&nbsp;" * len(m.group(1)), ln) for ln in b.text.split("\n")]
                out.append(self.para("<br/>".join(lines), self.st["pre"], "mono"))
            elif b.kind == "hr":
                out.append(self.hr())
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


def page_size_for(s: Settings):
    _, w, h = PAGE_SIZES.get(s.page_size, PAGE_SIZES["A4"])
    return (h, w) if s.orientation == "landscape" else (w, h)


def build_pdf(items: List[ItemResult], out_path: Path, settings: Settings,
              log: Callable[[str], None] = lambda m: None) -> Path:
    s = settings
    fonts = get_fonts()
    if not fonts.unicode_body:
        log("  ! No TrueType font found; using built-in PDF fonts (non-Latin characters are transliterated).")
    theme = THEMES.get(s.theme, THEMES["white"])
    st = _styles(fonts, s, theme)
    b = _Builder(fonts, st, s, theme)

    title = s.doc_title.strip() or "Compiled Reading"
    pw, ph = page_size_for(s)
    margin = max(18.0, min(min(pw, ph) / 4, s.margin_mm * 72 / 25.4))
    buf = io.BytesIO()
    doc = _Doc(buf, s, theme, pagesize=(pw, ph), leftMargin=margin, rightMargin=margin,
               topMargin=margin, bottomMargin=margin, title=title, author=s.author.strip(),
               subject="Compiled locally from web pages", creator="LinkBinder")

    story: list = []
    if s.cover_page:
        n_parts = sum(max(1, len(i.parts)) for i in items)
        meta = []
        if s.author.strip():
            meta.append(f"by {s.author.strip()}")
        meta.append(f"{len(items)} source link{'s' if len(items) != 1 else ''} · {n_parts} section"
                    f"{'s' if n_parts != 1 else ''}")
        meta.append(f"Compiled {_dt.date.today():%B %d, %Y}")
        story += [
            Spacer(1, (ph - 2 * margin) * 0.28),
            b.para(escape(title), st["cover_title"], "head"),
            HRFlowable(width="18%", thickness=1.2, color=colors.HexColor(theme[1]), spaceBefore=2, spaceAfter=16,
                       hAlign="LEFT"),
            *[b.para(escape(line), st["cover_meta"], "head") for line in meta],
            NextPageTemplate("main"),
            PageBreak(),
        ]

    if s.table_of_contents:
        toc = TableOfContents(dotsMinLevel=0)
        toc.levelStyles = [st["toc0"], st["toc1"]]
        story += [b.para("Contents", st["toc_title"], "head"), toc]

    # True while the next flowable would land at the top of a fresh page.
    at_page_start = not s.table_of_contents

    for idx, item in enumerate(items, start=1):
        if s.new_page_per_link or idx == 1:
            if not at_page_start:
                story.append(PageBreak())
        else:
            story.append(Spacer(1, st["body"].fontSize * 3))
            story.append(CondPageBreak(st["body"].leading * 6))
        at_page_start = False
        heading = fonts.sanitize(escape(item.title or item.url), "head")
        story.append(TocHeading(heading, st["item_title"], key=f"item-{idx}", level=0,
                                outline=f"{idx}. {item.title or item.url}", in_toc=True,
                                section=item.title or item.url))
        if s.show_source_url:
            story.append(b.para(escape(item.url), st["source"], "head"))
        else:
            story.append(Spacer(1, st["body"].fontSize * 1.2))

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
                if s.show_part_headings:
                    story.append(CondPageBreak(st["body"].leading * 5))
                    story.append(TocHeading(fonts.sanitize(escape(label), "head"), st["part"],
                                            key=f"item-{idx}-part-{pidx}", level=1, outline=label,
                                            in_toc=s.table_of_contents and s.toc_include_parts))
                elif pidx > 1:
                    story.append(b.hr("12%"))
            if part.error:
                story.append(b.para(escape(f"This part could not be retrieved ({part.url}): {part.error}"),
                                    st["note"]))
            elif not part.blocks:
                story.append(b.para(escape(f"No readable text was found at {part.url}."), st["note"]))
            else:
                story.extend(b.blocks(part.blocks))

    doc.multiBuild(story, canvasmaker=_make_canvas(s, fonts, title, theme))
    data = buf.getvalue()
    buf.close()
    story.clear()

    restricted = not s.allow_printing or not s.allow_copying
    if s.password or restricted:
        log("Encrypting PDF with AES-256…" if s.password else "Applying print/copy restrictions…")
        data = encrypt_pdf_bytes(data, s.password, allow_printing=s.allow_printing, allow_copying=s.allow_copying)
    write_atomic(Path(out_path), data)
    return Path(out_path)
