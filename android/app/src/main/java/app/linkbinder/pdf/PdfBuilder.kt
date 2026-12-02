package app.linkbinder.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.text.LineBreaker
import android.text.Html
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.LeadingMarginSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import app.linkbinder.engine.Extractor
import app.linkbinder.model.Block
import app.linkbinder.model.FontChoice
import app.linkbinder.model.ItemResult
import app.linkbinder.model.NumberPosition
import app.linkbinder.model.Orientation
import app.linkbinder.model.ParagraphStyle
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.RunningHeader
import app.linkbinder.model.TextAlign
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Outline (bookmark) and link positions use PDF coordinates: points from the bottom of the page. */
data class OutlineEntry(val title: String, val level: Int, val page: Int, val top: Float)
/** A clickable area: jumps to [targetPage] inside the PDF, or opens [uri] when it's set. */
data class LinkSpec(val page: Int, val left: Float, val bottom: Float, val right: Float, val top: Float,
                    val targetPage: Int, val targetTop: Float, val uri: String? = null)

/** A web link inside the text (underlined; made clickable by PdfFinisher). */
class WebLink(val url: String) : UnderlineSpan()
class BuiltPdf(val bytes: ByteArray, val pageCount: Int, val title: String,
               val outline: List<OutlineEntry>, val links: List<LinkSpec>)

/** Lays out and draws the whole book with Android's PdfDocument + StaticLayout. */
class PdfBuilder(private val o: PdfOptions) {
    private val pw: Float
    private val ph: Float
    init {
        val w = o.pageSize.widthPt; val h = o.pageSize.heightPt
        if (o.orientation == Orientation.LANDSCAPE) { pw = h; ph = w } else { pw = w; ph = h }
    }
    private val margin = (o.marginMm * 72f / 25.4f).coerceIn(18f, minOf(pw, ph) / 4f)
    private val cw = pw - 2 * margin
    private val ch = ph - 2 * margin
    // Strictly black text on white paper.
    private val ink = 0xFF111111.toInt()
    private val muted = 0xFF555555.toInt()
    private val docTitle = o.title.ifBlank { "Compiled Reading" }

    private val baseFace: Typeface = when (o.font) {
        FontChoice.SERIF -> Typeface.SERIF; FontChoice.SANS -> Typeface.SANS_SERIF; FontChoice.MONO -> Typeface.MONOSPACE
        FontChoice.CUSTOM -> loadCustomFont(o.customFontPath) ?: Typeface.SERIF
    }
    private val headFace: Typeface =
        if (o.font == FontChoice.SERIF) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else Typeface.create(baseFace, Typeface.BOLD)

    private fun paint(size: Float, face: Typeface, color: Int) =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { textSize = size; typeface = face; this.color = color }

    private val fs = o.fontSize
    private val body = paint(fs, baseFace, ink)
    private val quote = paint(fs, Typeface.create(baseFace, Typeface.ITALIC), muted)
    private val note = paint(fs * 0.9f, Typeface.create(baseFace, Typeface.ITALIC), muted)
    private val mono = paint(fs * 0.85f, Typeface.MONOSPACE, ink)
    private val h2 = paint(fs * 1.25f, headFace, ink)
    private val h3 = paint(fs * 1.1f, headFace, ink)
    private val itemTitle = paint(fs * 2f, headFace, ink)
    private val partTitle = paint(fs * 1.4f, headFace, ink)
    private val source = paint(fs * 0.72f, Typeface.SANS_SERIF, muted)
    private val small = paint((fs * 0.78f).coerceIn(7f, 10f), Typeface.SANS_SERIF, muted)
    private val tocMain = paint(fs * 1.02f, baseFace, ink)
    private val tocSub = paint(fs * 0.9f, baseFace, muted)
    private val paraGap = if (o.paragraphStyle == ParagraphStyle.SPACED) fs * 0.7f else fs * 0.12f
    private val firstIndent = if (o.paragraphStyle == ParagraphStyle.INDENTED) (fs * 1.8f).roundToInt() else 0
    private val keepLines = fs * o.lineSpacing * 3f

    // ------------------------------------------------------------ layout model
    private enum class Kind { COVER, TOC, CONTENT }
    private sealed interface Op
    private class TextOp(val layout: StaticLayout, val x: Float, val y: Float, val from: Int, val to: Int) : Op
    private class RuleOp(val x1: Float, val y: Float, val x2: Float, val width: Float) : Op
    private class PageSpec(val kind: Kind, val section: String) { val ops = mutableListOf<Op>() }
    private class TocEntry(val title: String, val level: Int, val contentPage: Int, val contentY: Float) {
        var tocPage = 0; var y = 0f; var layout: StaticLayout? = null; var x = 0f
    }

    private inner class Flow(private val kind: Kind) {
        val pages = mutableListOf<PageSpec>()
        var y = 0f
        var section = ""
        fun newPage() { pages += PageSpec(kind, section); y = 0f }
        private fun ensure() { if (pages.isEmpty()) newPage() }
        private fun remaining() = ch - y
        fun gap(h: Float) { if (pages.isNotEmpty() && y > 0f) y += h }

        /** Places a layout, splitting it across pages if needed. Returns (pageIndex, y) of its first line. */
        fun add(l: StaticLayout, x: Float = 0f, keepNext: Float = 0f): Pair<Int, Float> {
            ensure()
            val h = l.height.toFloat()
            if (h + keepNext <= remaining()) {
                val at = pages.lastIndex to y
                pages.last().ops += TextOp(l, x, y, 0, l.lineCount); y += h
                return at
            }
            if ((keepNext > 0f || l.lineCount <= 2) && y > 0f) newPage()
            if (h <= remaining()) {
                val at = pages.lastIndex to y
                pages.last().ops += TextOp(l, x, y, 0, l.lineCount); y += h
                return at
            }
            var first: Pair<Int, Float>? = null
            var start = 0
            while (start < l.lineCount) {
                val top = l.getLineTop(start)
                var end = start
                while (end < l.lineCount && l.getLineBottom(end) - top <= remaining()) end++
                if (end - start < 2 && y > 0f && l.lineCount - start > 1) { newPage(); continue }   // orphan
                if (end == start) end = start + 1
                if (end < l.lineCount && l.lineCount - end == 1 && end - start > 2) end--           // widow
                if (first == null) first = pages.lastIndex to y
                pages.last().ops += TextOp(l, x, y, start, end)
                y += (l.getLineBottom(end - 1) - top).toFloat()
                start = end
                if (start < l.lineCount) newPage()
            }
            return first ?: (pages.lastIndex to y)
        }

        fun rule(widthFraction: Float = 0.25f) {
            ensure()
            if (remaining() < fs * 3) { newPage(); return }
            y += fs * 0.8f
            val w = cw * widthFraction
            pages.last().ops += RuleOp((cw - w) / 2, y, (cw + w) / 2, 0.6f)
            y += fs * 0.8f
        }
    }

    // ------------------------------------------------------------ text helpers
    private fun layout(text: CharSequence, p: TextPaint, width: Float = cw, justify: Boolean = o.align == TextAlign.JUSTIFIED,
                       spacing: Float = o.lineSpacing): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, p, width.roundToInt().coerceAtLeast(20))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, spacing)
            .setIncludePad(false)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(if (o.hyphenate) Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE)
            .setJustificationMode(if (justify) LineBreaker.JUSTIFICATION_MODE_INTER_WORD else LineBreaker.JUSTIFICATION_MODE_NONE)
            .build()

    private fun rich(html: String): SpannableStringBuilder {
        val s = SpannableStringBuilder(Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY))
        // Html's URLSpans draw in the (unset) link colour; swap them for plain underlines we can make clickable.
        for (u in s.getSpans(0, s.length, URLSpan::class.java)) {
            val a = s.getSpanStart(u); val b = s.getSpanEnd(u)
            s.removeSpan(u)
            if (o.webLinks && a < b) s.setSpan(WebLink(u.url), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        while (s.isNotEmpty() && s[s.length - 1].isWhitespace()) s.delete(s.length - 1, s.length)
        while (s.isNotEmpty() && s[0].isWhitespace()) s.delete(0, 1)
        return s
    }

    private fun heading(text: String, p: TextPaint) = layout(text, p, justify = false, spacing = 1.15f)

    private fun addBlocks(flow: Flow, blocks: List<Block>) {
        for (b in blocks) when (b.kind) {
            Block.Kind.P -> {
                val s = rich(b.html)
                if (firstIndent > 0) s.setSpan(LeadingMarginSpan.Standard(firstIndent, 0), 0, s.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
                flow.gap(paraGap); flow.add(layout(s, body))
            }
            Block.Kind.H -> { flow.gap(fs * 0.9f); flow.add(heading(Extractor.plain(b.html), if (b.level <= 2) h2 else h3), keepNext = keepLines) }
            Block.Kind.LI -> {
                val indent = fs * 1.4f + fs * 1.4f * b.level
                val prefix = "${b.marker.ifEmpty { "•" }} "
                val s = SpannableStringBuilder(prefix).append(rich(b.html))
                s.setSpan(LeadingMarginSpan.Standard(0, body.measureText(prefix).roundToInt()), 0, s.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
                flow.gap(fs * 0.3f); flow.add(layout(s, body, cw - indent, justify = false), x = indent)
            }
            Block.Kind.QUOTE -> { flow.gap(paraGap); flow.add(layout(rich(b.html), quote, cw - 2 * fs * 2f, justify = false), x = fs * 2f) }
            Block.Kind.PRE -> { flow.gap(paraGap); flow.add(layout(Extractor.plain(b.html), mono, justify = false, spacing = 1.2f)) }
            Block.Kind.HR -> flow.rule()
        }
    }

    private fun partLabels(item: ItemResult): List<String> {
        val nonIntro = item.parts.filter { !it.isIntro }.map { it.title.trim() }
        val distinct = nonIntro.toSet().size == nonIntro.size && nonIntro.all { it.isNotEmpty() && it != item.title }
        var n = 0
        return item.parts.map { p ->
            if (p.isIntro) "Introduction" else { n++; if (distinct) p.title.trim() else "Part $n" }
        }
    }

    // ------------------------------------------------------------ build
    private inner class Plan(val all: List<PageSpec>, val toc: List<TocEntry>, val offset: Int, val tocStart: Int,
                             val outline: List<OutlineEntry>, val links: List<LinkSpec>)

    private fun plan(items: List<ItemResult>): Plan {
        val content = Flow(Kind.CONTENT)
        val toc = mutableListOf<TocEntry>()
        val outlineRel = mutableListOf<TocEntry>()

        for ((idx, item) in items.withIndex()) {
            content.section = item.title
            if (o.newPagePerLink || idx == 0) content.newPage() else content.gap(fs * 3f)
            val (pg, y) = content.add(heading(item.title, itemTitle), keepNext = keepLines)
            TocEntry(item.title, 0, pg, y).also { toc += it; outlineRel += it }
            if (o.showSourceUrl) { content.gap(fs * 0.3f); content.add(layout(item.url, source, justify = false, spacing = 1.2f)) }
            content.gap(fs * 1.4f)
            if (item.error != null) { content.add(layout("This link could not be retrieved: ${item.error}", note, justify = false)); continue }
            if (item.parts.isEmpty()) { content.add(layout("No readable text was found at this link.", note, justify = false)); continue }
            val labels = partLabels(item)
            val multi = item.parts.size > 1
            for ((pi, part) in item.parts.withIndex()) {
                if (multi) {
                    if (o.showPartHeadings) {
                        content.gap(fs * 1.6f)
                        val (pp, py) = content.add(heading(labels[pi], partTitle), keepNext = keepLines)
                        val e = TocEntry(labels[pi], 1, pp, py)
                        outlineRel += e
                        if (o.tocListsParts) toc += e
                    } else if (pi > 0) content.rule(0.12f)
                }
                when {
                    part.error != null -> content.add(layout("This part could not be retrieved (${part.url}): ${part.error}", note, justify = false))
                    part.blocks.isEmpty() -> content.add(layout("No readable text was found at ${part.url}.", note, justify = false))
                    else -> addBlocks(content, part.blocks)
                }
            }
        }
        if (content.pages.isEmpty()) content.newPage()

        // Table of contents: its length doesn't depend on the page numbers, so lay it out first.
        val tocFlow = Flow(Kind.TOC)
        val numberCol = fs * 3.2f
        if (o.tableOfContents) {
            tocFlow.newPage()
            tocFlow.add(heading("Contents", paint(fs * 1.7f, headFace, ink)))
            tocFlow.gap(fs * 1.2f)
            for (e in toc) {
                val indent = if (e.level == 0) 0f else fs * 1.6f
                val l = layout(e.title, if (e.level == 0) tocMain else tocSub, cw - indent - numberCol - fs, justify = false, spacing = 1.2f)
                tocFlow.gap(if (e.level == 0) fs * 0.55f else fs * 0.2f)
                val (p, y) = tocFlow.add(l, x = indent)
                e.tocPage = p; e.y = y; e.layout = l; e.x = indent
            }
        }

        val offset = (if (o.coverPage) 1 else 0) + tocFlow.pages.size
        val all = buildList {
            if (o.coverPage) add(PageSpec(Kind.COVER, ""))
            addAll(tocFlow.pages)
            addAll(content.pages)
        }
        val tocStart = if (o.coverPage) 1 else 0

        val outline = if (!o.bookmarks) emptyList() else outlineRel.map { OutlineEntry(it.title, it.level, offset + it.contentPage, ph - (margin + it.contentY) + fs) }
        val links = mutableListOf<LinkSpec>()
        if (o.tableOfContents && o.clickableToc) links += toc.map { e ->
            val l = e.layout!!
            LinkSpec(tocStart + e.tocPage, margin + e.x, ph - (margin + e.y + l.height), margin + cw, ph - (margin + e.y),
                offset + e.contentPage, ph - (margin + e.contentY) + fs)
        }

        if (o.webLinks) content.pages.forEachIndexed { ci, page ->
            for (op in page.ops) if (op is TextOp) webLinkAreas(op, offset + ci, links)
        }
        return Plan(all, toc, offset, tocStart, outline, links)
    }

    /** Rectangles (one per line) of the web links inside a placed piece of text. */
    private fun webLinkAreas(op: TextOp, page: Int, out: MutableList<LinkSpec>) {
        val l = op.layout
        val text = l.text as? Spanned ?: return
        val spans = text.getSpans(0, text.length, WebLink::class.java)
        if (spans.isEmpty()) return
        val top0 = l.getLineTop(op.from)
        for (span in spans) {
            val s = text.getSpanStart(span); val e = text.getSpanEnd(span)
            for (line in op.from until op.to) {
                val ls = l.getLineStart(line); val le = l.getLineEnd(line)
                if (e <= ls || s >= le) continue
                val x1 = l.getPrimaryHorizontal(max(s, ls))
                val x2 = if (e >= le) l.getLineRight(line) else l.getPrimaryHorizontal(e)
                val top = op.y + l.getLineTop(line) - top0
                val bottom = op.y + l.getLineBottom(line) - top0
                out += LinkSpec(page, margin + op.x + min(x1, x2), ph - (margin + bottom), margin + op.x + max(x1, x2),
                    ph - (margin + top), -1, 0f, span.url)
            }
        }
    }

    private fun drawPage(c: Canvas, plan: Plan, i: Int, items: List<ItemResult>) {
        val spec = plan.all[i]
        c.drawColor(0xFFFFFFFF.toInt())
        if (spec.kind != Kind.COVER && o.watermark.isNotBlank()) drawWatermark(c)
        when (spec.kind) {
            Kind.COVER -> drawCover(c, items)
            else -> spec.ops.forEach { draw(c, it) }
        }
        if (spec.kind == Kind.TOC) {
            plan.toc.filter { plan.tocStart + it.tocPage == i }.forEach { drawTocNumber(c, it, plan.offset + it.contentPage + 1) }
        }
        if (spec.kind != Kind.COVER) drawChrome(c, spec, i + 1, plan.all.size)
    }

    fun build(items: List<ItemResult>): BuiltPdf {
        val plan = plan(items)
        val pdf = PdfDocument()
        try {
            for (i in plan.all.indices) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw.roundToInt(), ph.roundToInt(), i + 1).create())
                drawPage(page.canvas, plan, i, items)
                pdf.finishPage(page)
            }
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return BuiltPdf(out.toByteArray(), plan.all.size, docTitle, plan.outline, plan.links)
        } finally {
            pdf.close()
        }
    }

    /** Draws page [page] of the book for [items] into a bitmap [widthPx] wide: the live preview. */
    fun preview(items: List<ItemResult>, widthPx: Int, page: Int = 0): Bitmap {
        val plan = plan(items)
        val w = widthPx.coerceIn(50, 2400)
        val bmp = Bitmap.createBitmap(w, (w * ph / pw).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(w / pw, w / pw)
        drawPage(c, plan, page.coerceIn(0, plan.all.lastIndex), items)
        return bmp
    }

    // ------------------------------------------------------------ drawing
    private fun draw(c: Canvas, op: Op) {
        when (op) {
            is TextOp -> {
                val top = op.layout.getLineTop(op.from).toFloat()
                val bottom = op.layout.getLineBottom(op.to - 1).toFloat()
                c.save()
                c.translate(margin + op.x, margin + op.y - top)
                c.clipRect(-2f, top, op.layout.width + 2f, bottom)
                op.layout.draw(c)
                c.restore()
            }
            is RuleOp -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; strokeWidth = op.width; alpha = 120 }
                c.drawLine(margin + op.x1, margin + op.y, margin + op.x2, margin + op.y, p)
            }
        }
    }

    private fun drawCover(c: Canvas, items: List<ItemResult>) {
        val title = layout(docTitle, paint(fs * 2.7f, headFace, ink), justify = false, spacing = 1.1f)
        var y = margin + ch * 0.30f
        c.save(); c.translate(margin, y); title.draw(c); c.restore()
        y += title.height + fs * 1.2f
        c.drawRect(margin, y, margin + cw * 0.18f, y + 1.6f, Paint().apply { color = ink })
        y += fs * 2f
        val sections = items.sumOf { maxOf(1, it.parts.size) }
        val meta = paint(fs * 1.0f, Typeface.SANS_SERIF, muted)
        val lines = buildList {
            if (o.author.isNotBlank()) add("by ${o.author}")
            add("${items.size} source link${if (items.size == 1) "" else "s"} · $sections section${if (sections == 1) "" else "s"}")
            add("Compiled ${DateFormat.getDateInstance(DateFormat.LONG).format(Date())}")
        }
        for (line in lines) { c.drawText(line, margin, y, meta); y += fs * 1.6f }
    }

    private fun drawTocNumber(c: Canvas, e: TocEntry, number: Int) {
        val l = e.layout ?: return
        val p = if (e.level == 0) tocMain else tocSub
        val last = l.lineCount - 1
        val baseline = margin + e.y + l.getLineBaseline(last)
        val num = number.toString()
        val numX = margin + cw - p.measureText(num)
        c.drawText(num, numX, baseline, p)
        // dot leader between the end of the title and the number
        val startX = margin + e.x + l.getLineRight(last) + fs * 0.5f
        val endX = numX - fs * 0.5f
        val dot = ". "
        val step = p.measureText(dot)
        if (endX - startX > step * 2) {
            val dots = Paint(p).apply { color = muted }
            var x = endX - step
            while (x >= startX) { c.drawText(".", x, baseline, dots); x -= step }
        }
    }

    private fun drawChrome(c: Canvas, spec: PageSpec, n: Int, total: Int) {
        val topY = margin * 0.55f
        val bottomY = ph - margin * 0.45f
        val numberTop = o.numberPosition == NumberPosition.TOP_RIGHT
        if (spec.kind == Kind.CONTENT && o.runningHeader != RunningHeader.NONE) {
            val text = if (o.runningHeader == RunningHeader.DOCUMENT_TITLE) docTitle else spec.section
            val avail = if (numberTop) cw - fs * 6 else cw
            val shown = TextUtils.ellipsize(text, small, avail, TextUtils.TruncateAt.END).toString()
            if (numberTop) c.drawText(shown, margin, topY, small)
            else c.drawText(shown, (pw - small.measureText(shown)) / 2, topY, small)
        }
        if (!o.pageNumbers) return
        val label = o.numberFormat.format(n, total)
        val w = small.measureText(label)
        when (o.numberPosition) {
            NumberPosition.BOTTOM_CENTER -> c.drawText(label, (pw - w) / 2, bottomY, small)
            NumberPosition.BOTTOM_RIGHT -> c.drawText(label, pw - margin - w, bottomY, small)
            NumberPosition.TOP_RIGHT -> c.drawText(label, pw - margin - w, topY, small)
        }
    }

    private fun drawWatermark(c: Canvas) {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            color = ink
            alpha = (o.watermarkOpacity.coerceIn(0.02f, 0.5f) * 255).roundToInt()
            textSize = 72f
        }
        val diag = hypot(pw, ph)
        val w = p.measureText(o.watermark).coerceAtLeast(1f)
        p.textSize = (72f * diag * 0.6f / w).coerceIn(18f, 160f)
        val angle = Math.toDegrees(atan2(ph.toDouble(), pw.toDouble())).toFloat()
        c.save()
        c.rotate(-angle, pw / 2, ph / 2)
        val tw = p.measureText(o.watermark)
        c.drawText(o.watermark, (pw - tw) / 2, ph / 2 + p.textSize / 3, p)
        c.restore()
    }

    companion object {
        /** An imported .ttf/.otf, or null when it's missing or unreadable. */
        fun loadCustomFont(path: String): Typeface? {
            if (path.isBlank()) return null
            val f = File(path)
            if (!f.isFile) return null
            return try { Typeface.Builder(f).build() } catch (e: Exception) { null }
        }
    }
}
