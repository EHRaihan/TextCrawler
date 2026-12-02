package app.linkbinder.engine

import app.linkbinder.model.Block
import app.linkbinder.model.ExtractMode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.IdentityHashMap
import kotlin.math.min

/** What to keep from a page, beyond the automatic main-content detection. */
data class ExtractOptions(
    val contentSelector: String = "",
    val excludeSelector: String = "",
    val images: Boolean = false,
    val mode: ExtractMode = ExtractMode.FULL,
    val keywords: List<String> = emptyList(),
    /** Structural fingerprint of what [contentSelector] matched before (see [Extractor.fingerprint]). */
    val fingerprint: String = "",
)

/** [fingerprint]: of the element the content selector matched; [healed]: the selector missed and this was found instead. */
data class Extracted(val title: String, val blocks: List<Block>, val fingerprint: String = "", val healed: Boolean = false) {
    val textLen: Int get() = blocks.sumOf { if (it.kind == Block.Kind.IMG) 0 else Extractor.plain(it.html).length }
}

/** Main-content detection, noise removal and conversion to formatted blocks. */
object Extractor {
    private val HARD_NOISE = listOf(
        "script", "style", "noscript", "template", "iframe", "frame", "frameset", "object", "embed",
        "svg", "canvas", "button", "input", "select", "textarea", "option", "label", "video", "audio",
        "source", "track", "map", "link", "meta", "img", "picture",
    ).joinToString(",")
    private val SOFT_NOISE = listOf("nav", "header", "footer", "aside", "menu", "form", "dialog").joinToString(",")

    val NEG_RE = Regex(
        "(?:^|[\\s_\\-])(?:comments?|disqus|respond|reply|sidebar|side-bar|widgets?|footer|masthead|" +
            "header|nav|navbar|navigation|menu|breadcrumbs?|pager|pagination|share|sharing|sharedaddy|" +
            "social|related|recommend(?:ed|ations)?|promo|promoted|sponsor(?:ed)?|advert(?:isement)?|" +
            "ads?|ad-?slot|adsbygoogle|banner|popup|pop-up|modal|overlay|cookies?|consent|gdpr|newsletter|" +
            "subscribe|subscription|signup|sign-up|login|toolbar|tags?|tag-?cloud|author-?bio|about-?author|" +
            "outbrain|taboola|jp-relatedposts|post-?nav|nav-?links|skip-?link|screen-reader-text|print-?only)" +
            "(?:$|[\\s_\\-])",
        RegexOption.IGNORE_CASE,
    )
    private val NOISE_ROLES = setOf("navigation", "banner", "contentinfo", "complementary", "search", "dialog",
        "alertdialog", "menu", "menubar")
    private val POS_RE = Regex("article|body|content|entry|main|post|story|chapter|text|prose|reading|novel|fiction",
        RegexOption.IGNORE_CASE)
    private val KNOWN = listOf(
        "[itemprop=articleBody]", "#chapter-content", ".chapter-content", ".chapter-inner", "#chapter-container",
        "#storytext", ".storytext", ".story-content", ".reading-content", ".text-content",
        ".entry-content", ".post-content", ".post-body", ".article-body", ".article-content",
        ".article__body", ".content-body", ".prose", "article", "[role=main]", "main", "#content",
    )
    private val JUNK = Regex(
        "^(advertisement|sponsored( content)?|share this:?|share|tweet|pin it|related posts?:?|you may also like:?|" +
            "read more|continue reading|loading\\.*|click here|subscribe|print|email|comments?|leave a (comment|reply)|" +
            "previous( (page|part|chapter))?|next( (page|part|chapter))?|back to top|table of contents|" +
            "\\d+ comments?|like this:?|related)$",
        RegexOption.IGNORE_CASE,
    )
    private val BLOCK_TAGS = setOf(
        "address", "article", "aside", "blockquote", "center", "dd", "details", "dialog", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header",
        "hgroup", "hr", "li", "main", "nav", "ol", "p", "pre", "section", "summary", "table", "tbody", "thead",
        "tfoot", "tr", "td", "th", "ul", "caption", "body", "html",
    )
    private val INLINE = mapOf(
        "b" to "b", "strong" to "b", "i" to "i", "em" to "i", "cite" to "i", "dfn" to "i", "var" to "i",
        "u" to "u", "ins" to "u", "s" to "s", "del" to "s", "strike" to "s", "sup" to "sup", "sub" to "sub",
    )
    private const val BR = '⁣'
    private const val SOFT_BR = '⁤'
    private val WS = Regex("[ \\t\\n\\r\\u000c\\u000b\\u00a0\\u200b\\u2028\\u2029]+")
    private val CTRL = Regex("[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f\\u007f]")
    private val TAG = Regex("<[^>]+>")

    fun esc(text: String): String {
        val t = CTRL.replace(text.replace(BR, ' ').replace(SOFT_BR, ' '), "")
        val sb = StringBuilder(t.length + 16)
        for (c in t) when (c) {
            '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;"); else -> sb.append(c)
        }
        return sb.toString()
    }

    private val NUM_ENTITY = Regex("&#(x[0-9a-fA-F]+|\\d+);")

    fun plain(markup: String): String = TAG.replace(markup, "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(NUM_ENTITY) { m ->
            val v = m.groupValues[1]
            val code = if (v.startsWith("x")) v.substring(1).toIntOrNull(16) else v.toIntOrNull()
            code?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
        }
        .replace("&amp;", "&")

    fun textLen(e: Element?): Int = e?.text()?.length ?: 0
    private fun sig(e: Element) = e.className() + " " + e.id()

    private fun linkDensity(e: Element): Double {
        val total = textLen(e)
        if (total == 0) return 0.0
        val linked = e.select("a").sumOf { it.text().length }
        return min(1.0, linked.toDouble() / total)
    }

    private fun isHidden(e: Element): Boolean {
        if (e.hasAttr("hidden") || e.attr("aria-hidden").equals("true", true)) return true
        val st = e.attr("style").replace(" ", "").lowercase()
        return "display:none" in st || "visibility:hidden" in st
    }

    private fun attached(e: Element, doc: Document) = e.root() === doc

    // ---------------------------------------------------------------- title
    private val TITLE_SEPS = listOf(" | ", " - ", " – ", " — ", " :: ", " » ", " · ")

    /** Heading permalink symbols that Sphinx, MkDocs, GitHub etc. append to titles. */
    private val PERMALINK = Regex("[\\s]*[¶§#🔗]+$")

    fun cleanTitle(raw: String): String {
        val t = raw.replace(WS, " ").trim().replace(PERMALINK, "")
        for (sep in TITLE_SEPS) {
            if (sep in t) {
                val pieces = t.split(sep)
                val head = pieces.dropLast(1).joinToString(sep).trim()
                if (pieces.last().length <= 40 && head.length >= 2) return head
            }
        }
        return t
    }

    fun title(doc: Document, candidate: Element? = null): String {
        // An h1 in the article wins; an h2 only when the page has nothing better (on Wikipedia the first h2 is
        // "Etymology", while the real title sits outside the content).
        candidate?.selectFirst("h1")?.let { h ->
            val t = cleanTitle(h.text())
            if (t.length in 3..200) return t
        }
        // Then the page's own title (minus " | Site name"), then an h2 in the content, then any h1.
        doc.selectFirst("meta[property=og:title], meta[name=twitter:title]")?.attr("content")?.trim()
            ?.takeIf { it.length >= 3 }?.let { return cleanTitle(it) }
        doc.title().trim().takeIf { it.length >= 3 }?.let { return cleanTitle(it) }
        candidate?.selectFirst("h2")?.let { h ->
            val t = cleanTitle(h.text())
            if (t.length in 3..200) return t
        }
        doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { return cleanTitle(it) }
        return doc.location().trimEnd('/').substringAfterLast('/').ifEmpty { doc.location() }
    }

    // ------------------------------------------------------- content finding
    private fun stripNoise(doc: Document) {
        doc.select(HARD_NOISE).remove()
        doc.allElements.filter { isHidden(it) }.forEach { if (attached(it, doc)) it.remove() }
        val total = textLen(doc.body())

        fun guarded(e: Element) {
            if (!attached(e, doc) || e is Document || e.tagName() in setOf("html", "body", "#root")) return
            if (total > 0 && textLen(e) > 0.5 * total) return
            e.remove()
        }
        doc.select(SOFT_NOISE).toList().forEach(::guarded)
        doc.allElements.toList().forEach { e ->
            if (!attached(e, doc) || e is Document) return@forEach
            val role = e.attr("role").lowercase()
            if (role in NOISE_ROLES || NEG_RE.containsMatchIn(sig(e))) guarded(e)
        }
    }

    private fun scoreCandidate(doc: Document): Element? {
        val scores = IdentityHashMap<Element, Double>()
        fun add(node: Element?, v: Double) {
            if (node == null || node is Document || node.tagName() == "html") return
            scores[node] = (scores[node] ?: 0.0) + v
        }
        for (el in doc.select("p, pre, blockquote, div, section, article, td")) {
            if (el.tagName() in setOf("p", "pre", "blockquote")) {
                val t = el.text()
                if (t.length < 25) continue
                val v = 1 + min(t.length / 100.0, 3.0) + t.count { it == ',' } * 0.3
                add(el.parent(), v)
                add(el.parent()?.parent(), v / 2)
            } else {
                val direct = el.ownText()
                if (direct.trim().length < 80) continue
                val v = 1 + min(direct.length / 100.0, 6.0) + direct.count { it == ',' } * 0.3
                add(el, v)
                add(el.parent(), v / 2)
            }
        }
        var best: Element? = null
        var bestScore = 0.0
        for ((node, raw) in scores) {
            var s = raw * (1 - linkDensity(node))
            val sg = sig(node)
            if (POS_RE.containsMatchIn(sg)) s *= 1.25
            if (NEG_RE.containsMatchIn(sg)) s *= 0.5
            if (s > bestScore) { best = node; bestScore = s }
        }
        return best
    }

    private fun findCandidate(doc: Document): Element {
        for (sel in KNOWN) {
            val els = try { doc.select(sel) } catch (e: Exception) { continue }
            val good = els.filter { textLen(it) >= 250 }
            if (good.isNotEmpty()) return good.maxBy { textLen(it) }
        }
        return scoreCandidate(doc) ?: doc.body() ?: doc
    }

    private fun cleanCandidate(node: Element) {
        val total = textLen(node)
        for (t in node.allElements.toList()) {
            if (t === node || t.root() !== node.root()) continue
            val tl = textLen(t)
            if (NEG_RE.containsMatchIn(sig(t)) && tl < 0.5 * total) { t.remove(); continue }
            if (t.tagName() in setOf("ul", "ol", "div", "table", "section", "nav", "p", "dl")) {
                if (tl in 1 until 2000 && t.selectFirst("a") != null) {
                    val limit = if (t.tagName() == "p") 0.6 else 0.5
                    if ((t.tagName() != "p" || tl < 300) && linkDensity(t) > limit) t.remove()
                }
            }
        }
    }

    private fun removeLinksTo(doc: Document, urls: Set<String>) {
        for (a in doc.select("a[href]").toList()) {
            if (a.root() !== doc) continue
            val u = Urls.absolutize(doc.location(), a.attr("href")) ?: continue
            if (Urls.normalize(u) in urls) {
                val holder = a.closest("li, tr, dt, dd, p") ?: a
                if (holder.root() === doc) holder.remove()
            }
        }
    }

    // ------------------------------------------------------------ blocks
    private class Builder(private val base: String) {
        val blocks = mutableListOf<Block>()
        private val pendingImages = mutableListOf<Block>()
        var listDepth = 0
        var pendingMarker = ""

        fun inline(node: Node, soft: Boolean = false): String = when (node) {
            is TextNode -> esc(node.wholeText)
            is Element -> {
                val name = node.tagName()
                if (name == "br") (if (soft) SOFT_BR else BR).toString()
                else if (name == IMG_TAG) { pendingImages += imageBlock(node); "" }
                else {
                    val mark = INLINE[name]
                    val inner = node.childNodes().joinToString("") { inline(it, soft || mark != null) }
                    val href = if (name == "a") Urls.absolutize(base, node.attr("href"))?.let(Urls::stripTracking) else null
                    when {
                        mark != null && inner.isNotBlank() -> "<$mark>$inner</$mark>"
                        // Web links are kept so the PDF can make them clickable (they're plain text otherwise).
                        href != null && plain(inner).isNotBlank() -> "<a href=\"${esc(href)}\">$inner</a>"
                        name in BLOCK_TAGS -> " $inner "
                        else -> inner
                    }
                }
            }
            else -> ""
        }

        private fun imageBlock(e: Element) = Block(Block.Kind.IMG, e.attr("src"), marker = e.attr("alt").trim().take(300))

        private fun flushImages() { blocks += pendingImages; pendingImages.clear() }

        fun flush(buf: StringBuilder, kind: Block.Kind) {
            if (buf.isEmpty()) { flushImages(); return }
            val raw = WS.replace(buf.toString(), " ")
            buf.setLength(0)
            val chunks = raw.split(Regex("(?:\\s*$BR\\s*){2,}"))
            for (chunk in chunks) {
                var text = chunk.trim().replace(Regex("\\s*[$BR$SOFT_BR]\\s*"), "<br>")
                text = text.replace(Regex("^(?:<br>\\s*)+|(?:\\s*<br>)+$"), "").trim()
                if (plain(text).isBlank()) continue
                var marker = ""
                if (kind == Block.Kind.LI) { marker = pendingMarker; pendingMarker = "" }
                blocks += Block(kind, text, maxOf(0, listDepth - 1), marker)
            }
            flushImages()
        }

        fun walk(node: Element, kind: Block.Kind) {
            val buf = StringBuilder()
            for (child in node.childNodes()) {
                when (child) {
                    is TextNode -> buf.append(esc(child.wholeText))
                    is Element -> {
                        val name = child.tagName()
                        when {
                            name == "br" -> buf.append(BR)
                            name == IMG_TAG -> { flush(buf, kind); blocks += imageBlock(child) }
                            name in BLOCK_TAGS -> { flush(buf, kind); block(child, kind) }
                            else -> buf.append(inline(child))
                        }
                    }
                }
            }
            flush(buf, kind)
        }

        fun block(tag: Element, kind: Block.Kind) {
            when (val name = tag.tagName()) {
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    val text = WS.replace(inline(tag, true).replace(SOFT_BR, ' '), " ").trim()
                    if (plain(text).isNotBlank()) blocks += Block(Block.Kind.H, text, if (name in setOf("h1", "h2")) 2 else 3)
                }
                "ul", "ol" -> {
                    listDepth++
                    var n = 0
                    for (child in tag.children()) {
                        if (child.tagName() == "li") {
                            n++
                            pendingMarker = if (name == "ol") "$n." else "•"
                            walk(child, Block.Kind.LI)
                            pendingMarker = ""
                        } else walk(child, Block.Kind.LI)
                    }
                    listDepth--
                }
                "li" -> { if (pendingMarker.isEmpty()) pendingMarker = "•"; walk(tag, Block.Kind.LI) }
                "blockquote" -> walk(tag, Block.Kind.QUOTE)
                "figcaption" -> walk(tag, Block.Kind.CAPTION)
                "summary" -> {
                    val text = WS.replace(inline(tag, true).replace(SOFT_BR, ' '), " ").trim()
                    if (plain(text).isNotBlank()) blocks += Block(Block.Kind.H, text, 3)
                }
                "pre" -> {
                    val text = tag.wholeText().trim('\n')
                    if (text.isNotBlank()) blocks += Block(Block.Kind.PRE, esc(text))
                }
                "hr" -> if (blocks.isNotEmpty() && blocks.last().kind != Block.Kind.HR) blocks += Block(Block.Kind.HR)
                "table" -> table(tag, kind)
                else -> walk(tag, kind)
            }
        }

        private fun table(table: Element, kind: Block.Kind) {
            for (tr in table.select("tr")) {
                if (tr.closest("table") !== table) continue
                val cells = tr.children().filter { it.tagName() in setOf("td", "th") }
                val layout = cells.any { it.selectFirst("p, div, table, ul, ol, br") != null }
                if (layout) cells.forEach { walk(it, kind) }
                else {
                    val parts = cells.map { WS.replace(inline(it, true).replace(SOFT_BR, ' '), " ").trim() }
                        .filter { plain(it).isNotBlank() }
                    if (parts.isNotEmpty()) blocks += Block(kind, parts.joinToString("  |  "))
                }
            }
        }
    }

    private fun postProcess(blocks: List<Block>, title: String): List<Block> {
        val out = blocks.filter { b ->
            val txt = plain(b.html).replace(WS, " ").trim()
            if (b.kind != Block.Kind.HR && txt.isEmpty()) return@filter false
            !(b.kind in setOf(Block.Kind.P, Block.Kind.LI, Block.Kind.H) && txt.length < 60 &&
                JUNK.matches(txt.trim(' ', ':', '|', '·', '-', '–', '—', '»', '«', '›', '‹', '>')))
        }.toMutableList()
        val normTitle = title.lowercase().replace(WS, " ").trim()
        while (out.isNotEmpty() && out[0].kind in setOf(Block.Kind.H, Block.Kind.P) &&
            plain(out[0].html).lowercase().replace(WS, " ").trim() == normTitle) out.removeAt(0)
        while (out.isNotEmpty() && out.first().kind == Block.Kind.HR) out.removeAt(0)
        while (out.isNotEmpty() && out.last().kind == Block.Kind.HR) out.removeAt(out.lastIndex)
        return out
    }

    // ------------------------------------------------------------ page fixes
    private const val IMG_TAG = "lbimg"
    private val CITE_MARK = Regex("^(\\[(\\d{1,4}|[a-z]{1,2}|note \\d+|citation needed|clarification needed|when\\?|who\\?|by whom\\?)\\])+$",
        RegexOption.IGNORE_CASE)
    private val LAZY_ATTRS = listOf("data-src", "data-lazy-src", "data-original", "data-lazy", "data-url", "data-hi-res-src")
    private val TINY_IMG = Regex("(?:^|[/_.-])(icon|logo|avatar|sprite|pixel|spacer|blank|emoji|badge|gravatar|tracking)",
        RegexOption.IGNORE_CASE)

    /** The real image URL behind lazy-loading tricks (data-src, srcset…), or null. */
    private fun imageUrl(img: Element, base: String): String? {
        // srcset: the largest candidate ("a.jpg 500w, b.jpg 1000w" / "a.jpg 1x, b.jpg 2x"), sharper than the thumbnail src.
        val sets = listOf(img.attr("data-srcset"), img.attr("srcset")).map { set ->
            set.split(Regex(",\\s+")).mapNotNull { c ->
                val parts = c.trim().split(Regex("\\s+"))
                val u = parts.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                u to (parts.getOrNull(1)?.dropLast(1)?.toDoubleOrNull() ?: 1.0)
            }.maxByOrNull { it.second }?.first ?: ""
        }
        for (c in LAZY_ATTRS.map { img.attr(it) } + sets + listOf(img.attr("src"))) {
            val v = c.trim()
            if (v.isEmpty() || v.startsWith("data:") || "placeholder" in v.lowercase()) continue
            return Urls.absolutize(base, v)
        }
        return null
    }

    /**
     * Silent fixes before extraction: removes the user's "exclude" elements and fixed/sticky banners, and either turns
     * images into placeholders the block builder understands (real URL behind lazy-loading) or leaves them to be dropped.
     */
    private fun prepare(work: Document, o: ExtractOptions, log: (String) -> Unit) {
        if (o.excludeSelector.isNotBlank()) try {
            val n = Selectors.select(work, o.excludeSelector).onEach { it.remove() }.size
            if (n > 0) log("  · Removed $n element(s) matching your exclude selector.")
        } catch (e: SelectorException) { log("  ! Exclude selector: ${e.message}") }
        // Code that isn't in <pre> (docs generators, syntax highlighters) is still code: keep its lines.
        for (e in work.select("div.code-block, div[data-lang], div.codehilite, div.highlight, div.sourceCode, div.wp-block-code, " +
            "div.code-snippet, div.codeblock, div[class*=language-]").toList()) {
            if (!attached(e, work) || e.selectFirst("pre") != null) continue
            val code = e.wholeText().trim('\n', '\r')
            if (code.isNotBlank() && '\n' in code) e.replaceWith(Element("pre").appendText(code))
        }
        for (c in work.select("code").toList()) {
            if (!attached(c, work) || c.closest("pre") != null) continue
            val code = c.wholeText().trim('\n', '\r')
            if ('\n' in code && c.parent()?.tagName() in setOf("div", "td", "section", "article", "main", "figure", "body", "li"))
                c.replaceWith(Element("pre").appendText(code))
        }
        // Footnote markers ("[4]", "[a]", "[citation needed]") and wiki "[edit]" links are noise in a book.
        work.select(".mw-editsection, sup.noprint").remove()
        for (sup in work.select("sup")) if (CITE_MARK.matches(sup.text().trim())) sup.remove()
        // Heading permalinks ("¶", "#", "🔗") would otherwise end up in every heading.
        work.select("a.headerlink, a.anchor, a.anchorjs-link, a.heading-anchor, a.header-anchor, a.anchor-link").remove()
        for (a in work.select("h1 a, h2 a, h3 a, h4 a, h5 a, h6 a")) if (a.text().trim() in setOf("¶", "§", "#", "🔗", "")) a.remove()
        val total = textLen(work.body())
        for (e in work.select("[style*=fixed], [style*=sticky]").toList()) {
            val st = e.attr("style").replace(" ", "").lowercase()
            if (("position:fixed" in st || "position:sticky" in st) && attached(e, work) && textLen(e) < maxOf(400, total / 5)) e.remove()
        }
        if (!o.images) return
        for (img in work.select("img").toList()) {
            val url = imageUrl(img, work.location())
            val w = img.attr("width").toIntOrNull() ?: 999
            val h = img.attr("height").toIntOrNull() ?: 999
            if (url == null || w < 60 || h < 60 || TINY_IMG.containsMatchIn(url.substringAfterLast('/')) ||
                url.lowercase().substringBefore('?').endsWith(".svg")) { img.remove(); continue }
            img.replaceWith(Element(IMG_TAG).attr("src", url).attr("alt", img.attr("alt")))
        }
        work.select("picture").forEach { it.unwrap() }
        work.select("noscript").remove()
    }

    // ------------------------------------------------------------ extract modes
    private val FIRST_SENTENCE = Regex("^.+?[.!?](?=\\s|$)")

    private fun applyMode(blocks: List<Block>, o: ExtractOptions): List<Block> = when (o.mode) {
        ExtractMode.FULL -> blocks
        ExtractMode.OUTLINE -> {
            val keep = blocks.filter { b ->
                b.kind in setOf(Block.Kind.H, Block.Kind.LI, Block.Kind.QUOTE, Block.Kind.BOX) ||
                    (b.kind == Block.Kind.P && (b.html.startsWith("<b>") || "  |  " in b.html))
            }
            if (keep.count { it.kind != Block.Kind.H } >= 3) keep
            else blocks.mapNotNull { b ->   // no structure: keep each paragraph's first sentence
                when (b.kind) {
                    Block.Kind.H -> b
                    Block.Kind.P -> plain(b.html).let { t -> FIRST_SENTENCE.find(t)?.value ?: t }
                        .let { Block(Block.Kind.LI, esc(it), marker = "•") }
                    else -> null
                }
            }
        }
        ExtractMode.CODE -> {
            val out = mutableListOf<Block>()
            var heading: Block? = null
            for (b in blocks) when (b.kind) {
                Block.Kind.H -> heading = b
                Block.Kind.PRE -> { heading?.let { out += it }; heading = null; out += b }
                else -> {}
            }
            out
        }
        ExtractMode.KEYWORDS -> {
            val words = o.keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (words.isEmpty()) blocks else {
                val out = mutableListOf<Block>()
                var heading: Block? = null
                for (b in blocks) {
                    val text = plain(b.html).lowercase()
                    if (b.kind == Block.Kind.H) {
                        heading = b
                        if (words.any { it in text }) { out += b; heading = null }
                        continue
                    }
                    if (b.kind !in setOf(Block.Kind.P, Block.Kind.LI, Block.Kind.QUOTE, Block.Kind.PRE)) continue
                    if (words.any { it in text }) { heading?.let { out += it }; heading = null; out += b }
                }
                out
            }
        }
    }

    // ------------------------------------------------------------ public
    fun extract(doc: Document, contentSelector: String = "", excludeUrls: Set<String> = emptySet(),
                log: (String) -> Unit = {}, opts: ExtractOptions? = null): Extracted {
        val o = opts ?: ExtractOptions(contentSelector = contentSelector)
        val work = doc.clone()
        prepare(work, o, log)
        var candidate: Element? = null
        var print = ""
        var healed = false
        if (o.contentSelector.isNotBlank()) {
            try {
                var matches = Selectors.outermost(work, o.contentSelector)
                if (matches.isNotEmpty()) print = fingerprint(matches.first())
                else if (o.fingerprint.isNotBlank()) {
                    // Self-healing: the site changed its markup; find the element most like the one matched before.
                    relocate(work, o.fingerprint)?.let { matches = listOf(it); healed = true; print = fingerprint(it) }
                    if (healed) log("  · Selector updated automatically: your content selector no longer matches, " +
                        "so the most similar part of the page was used.")
                }
                if (matches.isNotEmpty()) {
                    val shell = Document.createShell(doc.location())
                    val box = shell.body().appendElement("div")
                    matches.forEach { box.appendChild(it.clone()) }
                    shell.select(HARD_NOISE).remove()
                    candidate = box
                } else log("  · Content selector matched nothing here; using automatic detection.")
            } catch (e: SelectorException) {
                log("  ! ${e.message} — falling back to automatic detection.")
            }
        }
        if (candidate == null) {
            if (excludeUrls.isNotEmpty()) removeLinksTo(work, excludeUrls)
            stripNoise(work)
            candidate = findCandidate(work)
            cleanCandidate(candidate)
        }
        val title = title(doc, candidate)
        val builder = Builder(doc.location())
        builder.walk(candidate, Block.Kind.P)
        return Extracted(title, applyMode(postProcess(builder.blocks, title), o), print, healed)
    }

    // ------------------------------------------------------------ self-healing selectors
    private fun tier(len: Int) = when { len < 500 -> 0; len < 2000 -> 1; len < 8000 -> 2; else -> 3 }

    /** "tag|id|class tokens|parent tag|role|text-length tier": enough to recognise the same block after a redesign. */
    fun fingerprint(e: Element): String = listOf(
        e.tagName(), e.id(), e.classNames().sorted().joinToString(" "), e.parent()?.tagName() ?: "",
        e.attr("role").ifEmpty { e.attr("aria-label") }, tier(textLen(e)).toString(),
    ).joinToString("|") { it.replace("|", "") }

    /** The element that best matches a stored [fingerprint], or null when nothing is close enough. */
    fun relocate(doc: Document, fingerprint: String): Element? {
        val f = fingerprint.split("|")
        if (f.size < 6) return null
        val (tag, id, classes, parent, role) = f
        val wantTier = f[5].toIntOrNull() ?: 1
        val classSet = classes.split(' ').filter { it.isNotEmpty() }.toSet()
        // Class names often keep their stem across redesigns ("entry-content" -> "entry-content-wrap").
        val stems = classSet.map { it.lowercase().replace(Regex("[-_]?(wrap|wrapper|inner|container|v\\d+|\\d+)$"), "") }.toSet()
        var best: Element? = null
        var bestScore = 0.0
        for (e in doc.body()?.allElements ?: return null) {
            val len = textLen(e)
            if (len < 200) continue
            var score = 0.0
            if (id.isNotEmpty() && e.id() == id) score += 4
            val cls = e.classNames()
            score += 2.0 * cls.count { it in classSet }
            score += 1.0 * cls.count { c -> stems.any { it.length >= 4 && c.lowercase().startsWith(it) } && c !in classSet }
            if (e.tagName() == tag) score += 1
            if (parent.isNotEmpty() && e.parent()?.tagName() == parent) score += 0.5
            if (role.isNotEmpty() && (e.attr("role") == role || e.attr("aria-label") == role)) score += 2
            score -= 0.75 * kotlin.math.abs(tier(len) - wantTier)
            score *= (1 - linkDensity(e))
            if (score > bestScore) { best = e; bestScore = score }
        }
        return best.takeIf { bestScore >= 2.5 }
    }
}
