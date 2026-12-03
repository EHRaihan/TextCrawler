package app.linkbinder.engine

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.IdentityHashMap

/** [partWords]: most links say "Chapter/Part N" (a strong signal), not just numbers or URL patterns. */
data class Hub(val links: List<Pair<String, String>>, val selfListed: Boolean, val bySelector: Boolean = false,
               val partWords: Boolean = false)

/** Structure detection: multi-part hubs ("Part 1..N" link lists) and "Next" pagination. */
object Detect {
    private const val PART_WORDS =
        "(?:part|chapter|chap\\.?|ch\\.?|episode|ep\\.?|section|lesson|book|volume|vol\\.?|installment|" +
            "instalment|act|unit|module|kapitel|capitulo|capítulo|chapitre|partie|teil|parte)"
    private const val NUM =
        "(\\d{1,4}|(?-i:[IVXLCDM]{1,7})|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)"
    val PART_SEARCH = Regex("\\b$PART_WORDS\\s*[#:.\\-–—]?\\s*$NUM\\b", RegexOption.IGNORE_CASE)
    // "1. Title" / "2) Title" — but not ISBNs, dates or numbers like "978-0-7546-3404-1".
    private val LEAD_NUM = Regex("^\\s*(\\d{1,4})\\s*[.):]\\s+\\p{L}")
    // Links inside these are never chapter lists (Wikipedia references, footnotes, navboxes…).
    private val NOT_CONTENT = Regex("reference|reflist|refbegin|footnote|citation|navbox|catlinks|" +
        "mw-references|infobox|sistersitebox|authority-control|comment", RegexOption.IGNORE_CASE)
    private val WORDS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve")
    private val ROMAN = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)

    private val NEXT_STRONG = Regex(
        "^(?:next\\s+(?:page|part|chapter|episode|section|lesson|installment|instalment)|" +
            "continue\\s+to\\s+(?:the\\s+)?next\\s+(?:page|part|chapter)|" +
            "(?:read|go\\s+to)\\s+(?:the\\s+)?next\\s+(?:page|part|chapter|episode)|" +
            "(?:page|part|chapter)\\s+suivante?|nächste\\s+seite|siguiente|próximo|weiter)$",
        RegexOption.IGNORE_CASE,
    )
    private const val ARROWS = "»›→⟩>▶►⇒⟶❯〉"
    private const val BACK_ARROWS = "«‹←⟨◀◄⇐<"
    private val PAGER = Regex("pag(?:e|er|ing|ination)|page-?nav|pagenav|wp-pagenavi|nav-?links|chapter-?nav|" +
        "chap-?nav|next-?prev|prev-?next", RegexOption.IGNORE_CASE)
    private val CONTAINERS = setOf("ul", "ol", "table", "div", "section", "article", "main", "nav", "dl", "aside", "body")
    private val NEXT_SIG = Regex("(?:^|[\\s_\\-])next(?:$|[\\s_\\-])|next-?(?:page|link|chapter|part)")

    private fun romanToInt(s: String): Int? {
        var total = 0; var prev = 0
        for (ch in s.uppercase().reversed()) {
            val v = ROMAN[ch] ?: return null
            total += if (v < prev) -v else v
            prev = maxOf(prev, v)
        }
        return total.takeIf { it > 0 }
    }

    fun parseNum(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        PART_SEARCH.find(text)?.let { m ->
            val tok = m.groupValues[1]
            tok.toIntOrNull()?.let { return it }
            WORDS.indexOf(tok.lowercase()).takeIf { it >= 0 }?.let { return it }
            return romanToInt(tok)
        }
        return LEAD_NUM.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun textOf(a: Element): String =
        a.text().trim().replace(Regex("\\s+"), " ").ifEmpty {
            a.attr("title").ifEmpty { a.attr("aria-label") }.ifEmpty { a.selectFirst("img[alt]")?.attr("alt") ?: "" }.trim()
        }

    private fun sig(e: Element) = (e.className() + " " + e.id()).lowercase()

    private data class Anchor(val el: Element, val url: String, val text: String)

    private fun inNonContent(a: Element) = a.parents().any { p ->
        p.tagName() in setOf("cite", "sup") || NOT_CONTENT.containsMatchIn(p.className() + " " + p.id())
    }

    private fun anchors(doc: Document, skipLayout: Boolean = true): List<Anchor> =
        doc.select("a[href]").mapNotNull { a ->
            if (skipLayout && a.parents().any { it.tagName() in setOf("header", "footer") }) return@mapNotNull null
            val u = Urls.absolutize(doc.location(), a.attr("href")) ?: return@mapNotNull null
            if (!Urls.sameSite(u, doc.location()) || !Urls.isLikelyPage(u) || inNonContent(a)) return@mapNotNull null
            Anchor(a, u, textOf(a))
        }

    /**
     * Links worth following in "follow every link" mode: inside the page's content, same site, real pages,
     * not navigation/footers/sidebars/references. Document order, de-duplicated.
     */
    fun contentLinks(doc: Document): List<Pair<String, String>> {
        val here = Urls.normalize(doc.location())
        val seen = HashSet<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val u = Urls.absolutize(doc.location(), a.attr("href")) ?: return@mapNotNull null
            if (!Urls.sameSite(u, doc.location()) || !Urls.isLikelyPage(u) || inNonContent(a)) return@mapNotNull null
            if (a.parents().any { p ->
                    p.tagName() in setOf("header", "footer", "nav", "aside", "menu") ||
                        Extractor.NEG_RE.containsMatchIn(p.className() + " " + p.id())
                }) return@mapNotNull null
            val key = Urls.normalize(u)
            if (key == here || !seen.add(key)) return@mapNotNull null
            u to textOf(a)
        }
    }

    private fun container(a: Element, depth: Int): Element? {
        var found = 0
        for (p in a.parents()) {
            if (p.tagName() in CONTAINERS && ++found == depth) return p
        }
        return null
    }

    private fun largestCohesiveGroup(cands: List<Anchor>): List<Anchor> {
        for (depth in 1..3) {
            val groups = IdentityHashMap<Element, MutableList<Anchor>>()
            for (c in cands) container(c.el, depth)?.let { groups.getOrPut(it) { mutableListOf() }.add(c) }
            val best = groups.values.maxByOrNull { it.size }
            if (best != null && best.size >= 2) return best
        }
        return emptyList()
    }

    private fun urlSequenceGroup(all: List<Anchor>): List<Anchor> {
        val groups = LinkedHashMap<String, MutableList<Pair<Anchor, Int>>>()
        for (a in all) {
            if (a.text.isEmpty() || a.text.all { it.isDigit() } || a.text.length < 2 ||
                isNextLabel(a.text) || isPrevLabel(a.text)) continue
            val nums = Regex("\\d+").findAll(Urls.pathQuery(a.url)).map { it.value }.toList()
            if (nums.isEmpty()) continue
            val n = nums.last().toIntOrNull() ?: continue
            groups.getOrPut(Urls.pathTemplate(a.url)) { mutableListOf() }.add(a to n)
        }
        var best: List<Pair<Anchor, Int>> = emptyList()
        for (items in groups.values) {
            val uniq = items.map { it.second }.toSortedSet().toList()
            if (uniq.size < 3) continue
            val diffs = uniq.zipWithNext { x, y -> y - x }
            if (diffs.count { it == 1 }.toDouble() / diffs.size < 0.6) continue
            if (items.size > best.size) best = items
        }
        return best.map { it.first }
    }

    fun detectHub(doc: Document, selector: String = "", log: (String) -> Unit = {}): Hub? {
        val here = Urls.normalize(doc.location())
        if (selector.isNotBlank()) {
            try {
                val links = Selectors.links(doc, selector)
                val selfListed = links.any { Urls.normalize(it.first) == here }
                val rest = links.filter { Urls.normalize(it.first) != here }
                return if (rest.isNotEmpty()) Hub(rest, selfListed, bySelector = true) else null
            } catch (e: SelectorException) {
                log("  ! ${e.message} — falling back to automatic detection.")
            }
        }
        val all = anchors(doc)
        val cands = all.filter {
            it.text.isNotEmpty() && it.text.length <= 150 &&
                (PART_SEARCH.containsMatchIn(it.text) || LEAD_NUM.containsMatchIn(it.text)) &&
                !isNextLabel(it.text) && !isPrevLabel(it.text)
        }
        var group = largestCohesiveGroup(cands)
        if (group.size < 2) {
            group = urlSequenceGroup(all)
            if (group.size < 3) return null
        }
        val seen = HashSet<String>()
        var selfListed = false
        var links = mutableListOf<Pair<String, String>>()
        for (a in group) {
            val key = Urls.normalize(a.url)
            if (key == here) { selfListed = true; continue }
            if (seen.add(key)) links += a.url to a.text
        }
        if (links.isEmpty()) return null
        val partWords = group.count { PART_SEARCH.containsMatchIn(it.text) } * 2 >= group.size
        // Some sites list newest first: restore reading order when numbers clearly descend.
        val nums = links.mapNotNull { parseNum(it.second) }
        if (nums.size >= maxOf(2, (0.7 * links.size).toInt())) {
            val down = nums.zipWithNext().count { (x, y) -> y < x }
            val up = nums.zipWithNext().count { (x, y) -> y > x }
            if (down > up) links = links.asReversed().toMutableList()
        }
        return Hub(links, selfListed, partWords = partWords)
    }

    private val WHOLE_TEXT = Regex("^(entire work|full work|whole (work|story|book)|view (all|full|entire|whole)( (chapters|pages|story|thread))?|" +
        "(show|read|view) (the )?(all|entire|full|whole) (chapters|story|text|work)|(single|one)[- ]page( (view|version|mode))?|" +
        "all (chapters )?on one page|print( (view|version|this (page|story|article)))?|printer[- ]friendly( (version|page))?)$",
        RegexOption.IGNORE_CASE)

    /**
     * A link to the same text on one page ("Entire Work", "View all", "Single page", "Print version"): one request
     * instead of one per chapter or page, which is gentler on rate-limited sites. Null when there is none.
     */
    fun wholeTextLink(doc: Document): String? {
        val here = Urls.normalize(doc.location())
        for (a in doc.select("a[href]")) {
            val label = textOf(a).trim().trimEnd('.', '»', '›', '→').trim()
            if (label.length > 40 || !WHOLE_TEXT.matches(label)) continue
            val u = Urls.absolutize(doc.location(), a.attr("href")) ?: continue
            if (Urls.sameSite(u, doc.location()) && Urls.normalize(u) != here) return u
        }
        return null
    }

    /**
     * Share of the main content's text that is link text. A table-of-contents page is mostly links (> 0.5);
     * an article that merely contains numbered links (Wikipedia) is well below that.
     */
    fun linkShare(doc: Document): Double {
        val root = doc.selectFirst("main, [role=main], article, .body, #content, .content") ?: doc.body() ?: return 0.0
        val total = root.text().length
        if (total == 0) return 0.0
        val linked = root.select("a[href]").sumOf { it.text().length }
        return linked.toDouble() / total
    }

    // ------------------------------------------------------------ pagination
    private fun normLabel(text: String): String =
        text.trim().lowercase().trim { it in ARROWS || it in BACK_ARROWS || it in " \t:|·-–—." }
            .replace(Regex("\\s+"), " ")

    fun isNextLabel(text: String): Boolean {
        val lab = normLabel(text)
        return lab == "next" || NEXT_STRONG.matches(lab) || (lab.isEmpty() && text.any { it in ARROWS })
    }

    fun isPrevLabel(text: String): Boolean {
        val lab = normLabel(text)
        return listOf("prev", "previous", "back", "older", "newer").any { lab.startsWith(it) } ||
            (lab.isEmpty() && text.any { it in BACK_ARROWS })
    }

    /** URL of the next page/part in a chain, or null when the chain ends. */
    fun findNext(doc: Document, selector: String, visited: Set<String>, stop: Set<String>,
                 currentTitle: String = "", log: (String) -> Unit = {}): String? {
        val base = doc.location()
        val here = Urls.normalize(base)
        fun ok(u: String?, sameSiteOnly: Boolean = true): Boolean {
            if (u == null) return false
            val k = Urls.normalize(u)
            if (k == here || k in visited || k in stop) return false
            return !sameSiteOnly || Urls.sameSite(u, base)
        }

        if (selector.isNotBlank()) {
            return try {
                Selectors.links(doc, selector).map { it.first }.firstOrNull { ok(it, sameSiteOnly = false) }
            } catch (e: SelectorException) {
                log("  ! ${e.message}"); null
            }
        }

        for (tag in doc.select("link[rel], a[rel]")) {
            if (tag.attr("rel").lowercase().split(Regex("\\s+")).contains("next")) {
                val u = Urls.absolutize(base, tag.attr("href"))
                if (u != null && ok(u) && Urls.looselySimilar(u, base)) return u
            }
        }

        val strong = mutableListOf<String>()
        val weak = mutableListOf<String>()
        for (a in doc.select("a[href]")) {
            val u = Urls.absolutize(base, a.attr("href")) ?: continue
            if (!ok(u)) continue
            val text = textOf(a)
            val label = normLabel(text)
            val aria = normLabel(a.attr("aria-label").ifEmpty { a.attr("title") })
            val inPager = a.parents().any { it.tagName() !in setOf("html", "body") && PAGER.containsMatchIn(sig(it)) }
            val s = sig(a) + " " + (a.parent()?.let { sig(it) } ?: "")
            when {
                NEXT_STRONG.matches(label) || NEXT_STRONG.matches(aria) -> strong += u
                label == "next" || aria == "next" || aria == "next page" -> (if (inPager) strong else weak).add(u)
                label.isEmpty() && text.any { it in ARROWS } && text.none { it in "«‹←" } ->
                    (if (inPager && Urls.strictlySimilar(u, base)) strong else weak).add(u)
                NEXT_SIG.containsMatchIn(s) && !isPrevLabel(text) -> weak += u
            }
        }
        strong.firstOrNull()?.let { return it }
        weak.firstOrNull { Urls.strictlySimilar(it, base) }?.let { return it }

        val cur = parseNum(currentTitle) ?: return null
        return anchors(doc, skipLayout = false).firstOrNull {
            ok(it.url) && it.text.length <= 150 && parseNum(it.text) == cur + 1 && PART_SEARCH.containsMatchIn(it.text)
        }?.url
    }

    fun stripPartSuffix(title: String): String {
        val m = PART_SEARCH.find(title) ?: return title
        if (m.range.first < 3) return title
        val head = title.substring(0, m.range.first).trimEnd(' ', '-', '–', '—', ':', '|', ',', '(', '#')
        return if (head.length >= 3) head else title
    }
}
