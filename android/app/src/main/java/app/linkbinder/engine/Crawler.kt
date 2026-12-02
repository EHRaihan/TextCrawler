package app.linkbinder.engine

import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.ItemResult
import app.linkbinder.model.Part
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jsoup.nodes.Document

/** progress(itemIndex, itemTotal, partIndex, partTotalOrNull, message) */
typealias Progress = (Int, Int, Int, Int?, String) -> Unit

/** Raised before following a page with a lot of links, so the user can decide. */
data class LinkWarning(val url: String, val links: Int, val depth: Int, val estimate: Int, val limit: Int, val firstN: Int)

enum class FollowDecision { FIRST_N, ALL_UP_TO_LIMIT, THIS_PAGE_ONLY, CANCEL }

/** Processes the queue strictly top to bottom, auto-detecting single pages, hubs and "next" chains. */
class Crawler(
    private val s: CrawlSettings,
    private val log: (String) -> Unit,
    private val progress: Progress,
    renderer: Renderer?,
    /** Asked when "follow every link" would open a lot of pages. Without it, only the first links are followed. */
    private val confirm: (suspend (LinkWarning) -> FollowDecision)? = null,
) {
    private val fetcher = Fetcher(s, log, renderer)
    private var pages = 0
    private var itemIdx = 0
    private var itemTotal = 0
    private var rateLimitedInARow = 0

    /** Problems worth flagging to the user after the run (rate limits, link explosions, budget hits). */
    val warnings = mutableListOf<String>()

    private fun budgetLeft() = pages < s.maxPagesPerLink

    private fun report(part: Int, total: Int?, msg: String) =
        progress(itemIdx, itemTotal, part, total, "Link ${itemIdx + 1} of $itemTotal — $msg")

    private fun warn(msg: String) {
        if (msg !in warnings) warnings += msg
        log("  ⚠ $msg")
    }

    suspend fun run(urls: List<String>): List<ItemResult> {
        val results = mutableListOf<ItemResult>()
        itemTotal = urls.size
        for ((i, url) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            itemIdx = i
            pages = 0
            rateLimitedInARow = 0
            log("[${i + 1}/${urls.size}] $url")
            report(0, null, "loading")
            val item = try {
                process(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitedException) {
                warn("${e.host} refused to send pages (HTTP 429 Too Many Requests). Wait a while, or raise the delay between requests, then try again.")
                ItemResult(url, url, error = e.message ?: "rate limited")
            } catch (e: Exception) {
                log("  ✗ Failed: ${e.message}")
                ItemResult(url, url, error = e.message ?: e.javaClass.simpleName)
            }
            if (item.error == null) {
                val n = item.parts.size
                log("  ✓ “${item.title}” — $n part${if (n == 1) "" else "s"}")
            }
            results += item
        }
        progress(urls.size, urls.size, 0, null, "All links processed")
        return results
    }

    private suspend fun load(url: String, visited: MutableSet<String>): Pair<Document, Extracted> {
        val page = try {
            fetcher.fetch(url).also { rateLimitedInARow = 0 }
        } catch (e: RateLimitedException) {
            rateLimitedInARow++
            throw e
        }
        pages++
        visited += Urls.normalize(url)
        visited += Urls.normalize(page.finalUrl)
        var doc = page.doc
        var ex = Extractor.extract(doc, s.contentSelector, log = log)
        if (ex.textLen < MIN_USEFUL_TEXT && !page.rendered && fetcher.canRender) {
            log("  · Little text found; retrying with JavaScript rendering…")
            try {
                val p2 = fetcher.fetch(url, forceRender = true)
                val ex2 = Extractor.extract(p2.doc, s.contentSelector, log = log)
                if (ex2.textLen > ex.textLen) {
                    visited += Urls.normalize(p2.finalUrl)
                    doc = p2.doc; ex = ex2
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("  ! Rendering retry failed: ${e.message}")
            }
        }
        return doc to ex
    }

    /** Fetch a discovered page as one part; returns null (and logs) when it is skipped or fails. */
    private suspend fun loadPartOrNote(u: String, label: String, visited: MutableSet<String>, item: ItemResult,
                                       build: suspend (String, String) -> Part): Boolean {
        if (!fetcher.allowedByRobots(u)) {
            log("    · Skipped (the site's robots.txt asks crawlers not to open it): $u")
            return true
        }
        try {
            item.parts += build(u, label)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitedException) {
            item.parts += Part(label.ifEmpty { u }, u, error = e.message ?: "rate limited")
            if (rateLimitedInARow >= 2) {
                warn("${e.host} keeps refusing requests (HTTP 429 Too Many Requests), so this link was stopped early. " +
                    "Wait a while, or raise the delay between requests, then try again.")
                return false
            }
        } catch (e: Exception) {
            log("    ✗ ${e.message}")
            item.parts += Part(label.ifEmpty { u }, u, error = e.message ?: "failed")
        }
        return true
    }

    private suspend fun process(url: String): ItemResult {
        val visited = HashSet<String>()
        val (doc, ex) = load(url, visited)
        if (s.followLinks) return processFollow(url, doc, ex, visited)
        val hub = Detect.detectHub(doc, s.linkSelector, log)
        val isHub = when {
            hub == null -> false
            hub.bySelector -> true
            hub.selfListed -> { log("  · This page is one part of a listed series; following the chain from here."); false }
            // A long article is only an index when its links clearly say "Chapter/Part N".
            ex.textLen >= CONTENT_PAGE_MIN_TEXT && (hub.links.size <= 3 || !hub.partWords) -> false
            else -> true
        }
        return if (isHub) processHub(url, doc, ex, hub!!) else processChain(url, doc, ex, visited)
    }

    // ------------------------------------------------------------- follow mode
    private suspend fun processFollow(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        val item = ItemResult(url, ex.title)
        item.parts += Part(ex.title, doc.location(), ex.blocks.toMutableList())
        val first = Detect.contentLinks(doc).filter { Urls.normalize(it.first) !in visited }
        log("  · Follow-every-link mode: ${first.size} link(s) in this page's content, depth ${s.followDepth}.")
        if (first.isEmpty()) return item

        val estimate = estimatePages(first.size, s.followDepth)
        var firstLevel = first
        if (first.size > LINK_WARN_THRESHOLD || estimate > s.maxPagesPerLink) {
            val w = LinkWarning(url, first.size, s.followDepth, estimate, s.maxPagesPerLink, FIRST_N)
            val decision = confirm?.invoke(w) ?: FollowDecision.FIRST_N
            when (decision) {
                FollowDecision.CANCEL -> throw CancellationException("Cancelled at the link warning")
                FollowDecision.THIS_PAGE_ONLY -> { log("  · Not following links (your choice)."); return item }
                FollowDecision.FIRST_N -> { firstLevel = first.take(FIRST_N); log("  · Following the first $FIRST_N links only.") }
                FollowDecision.ALL_UP_TO_LIMIT -> log("  · Following all links, up to ${s.maxPagesPerLink} pages.")
            }
        }

        var discovered = first.size
        var stopDeeper = false
        suspend fun visit(links: List<Pair<String, String>>, level: Int): Boolean {
            for ((u, label) in links) {
                currentCoroutineContext().ensureActive()
                if (!budgetLeft()) {
                    warn("Stopped after ${s.maxPagesPerLink} pages: ${Urls.hostKey(url)} links to more pages than the " +
                        "“Max pages per link” limit. Lower the depth, raise the limit, or use a sub-part links selector.")
                    return false
                }
                if (Urls.normalize(u) in visited) continue
                report(pages, null, "page ${pages + 1} (level $level)")
                log("${"  ".repeat(level)}→ ${label.ifEmpty { u }}")
                var children: List<Pair<String, String>> = emptyList()
                val keepGoing = loadPartOrNote(u, label, visited, item) { pu, pl ->
                    val (d, e) = load(pu, visited)
                    if (level < s.followDepth && !stopDeeper) children = Detect.contentLinks(d).filter { Urls.normalize(it.first) !in visited }
                    Part(e.title.ifEmpty { pl.ifEmpty { pu } }, d.location(), e.blocks.toMutableList())
                }
                if (!keepGoing) return false
                if (children.isNotEmpty()) {
                    discovered += children.size
                    if (discovered > s.maxPagesPerLink * 3 && !stopDeeper) {
                        stopDeeper = true
                        warn("${Urls.hostKey(url)} keeps linking to more and more pages ($discovered found so far), " +
                            "so LinkBinder stopped going deeper. This usually means a wiki- or news-style site; " +
                            "use depth 1 or turn “Follow every link” off for it.")
                    } else if (!visit(children, level + 1)) return false
                }
            }
            return true
        }
        visit(firstLevel, 1)
        return item
    }

    private fun estimatePages(firstLevel: Int, depth: Int): Int {
        var total = firstLevel.toLong()
        var layer = firstLevel.toLong()
        repeat(depth - 1) { layer *= maxOf(1, firstLevel); total += layer }
        return total.coerceAtMost(1_000_000L).toInt()
    }

    // ------------------------------------------------------------- hub mode
    private suspend fun processHub(url: String, doc: Document, ex: Extracted, hub: Hub): ItemResult {
        val visited = hashSetOf(Urls.normalize(url), Urls.normalize(doc.location()))
        val links = hub.links.toMutableList()
        val known = links.map { Urls.normalize(it.first) }.toMutableSet()

        // A long index can itself be paginated (chapters 1–50 on page 1, 51–100 on page 2…).
        var indexDoc = doc
        var indexPages = 1
        while (indexPages < MAX_INDEX_PAGES && budgetLeft()) {
            val next = Detect.findNext(indexDoc, "", visited, known) ?: break
            if (!fetcher.allowedByRobots(next)) break
            report(0, null, "reading index page ${indexPages + 1}")
            val p = fetcher.fetch(next)
            pages++
            visited += Urls.normalize(next); visited += Urls.normalize(p.finalUrl)
            val more = Detect.detectHub(p.doc, s.linkSelector) ?: break
            var added = 0
            for ((u, t) in more.links) if (known.add(Urls.normalize(u))) { links += u to t; added++ }
            if (added == 0) break
            indexDoc = p.doc; indexPages++
        }

        log("  · Multi-part index detected: ${links.size} part link(s).")
        if (links.size > s.maxPagesPerLink)
            warn("This index lists ${links.size} parts but “Max pages per link” is ${s.maxPagesPerLink}; only the first ones will be included.")
        val item = ItemResult(url, ex.title)
        val intro = if (s.contentSelector.isBlank()) Extractor.extract(doc, excludeUrls = known) else ex
        if (intro.textLen >= HUB_INTRO_MIN_TEXT) item.parts += Part(ex.title, doc.location(), intro.blocks.toMutableList(), isIntro = true)

        for ((j, link) in links.withIndex()) {
            currentCoroutineContext().ensureActive()
            val (u, label) = link
            if (Urls.normalize(u) in visited) continue
            if (!budgetLeft()) { log("  ! Reached the limit of ${s.maxPagesPerLink} pages for this link."); break }
            report(j, links.size, "part ${j + 1} of ${links.size}")
            log("  → Part ${j + 1}/${links.size}: ${label.ifEmpty { u }}")
            val keepGoing = loadPartOrNote(u, label, visited, item) { pu, pl -> loadPart(pu, pl, visited, known) }
            if (!keepGoing) break
        }
        return item
    }

    private suspend fun loadPart(url: String, label: String, visited: MutableSet<String>, hubLinks: Set<String>): Part {
        val (doc, ex) = load(url, visited)
        val useLabel = label.length >= 4 && !label.trim().all { it.isDigit() }
        val part = Part(if (useLabel) label else ex.title.ifEmpty { label.ifEmpty { url } }, doc.location(), ex.blocks.toMutableList())
        if (ex.blocks.isEmpty()) log("    ! No readable text found on this page.")
        var cur = doc
        var curTitle = ex.title
        var hops = 0
        while (hops < MAX_CHAIN_PER_PART && budgetLeft()) {
            val next = Detect.findNext(cur, s.nextSelector, visited, hubLinks, curTitle, log) ?: break
            if (!fetcher.allowedByRobots(next)) { log("    · Next page blocked by robots.txt; stopping here."); break }
            hops++
            log("    → continuation page ${hops + 1}")
            val (d2, e2) = load(next, visited)
            cur = d2; curTitle = e2.title
            part.blocks += e2.blocks
        }
        return part
    }

    // ------------------------------------------------------------- chain mode
    private suspend fun processChain(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        val item = ItemResult(url, ex.title)
        item.parts += Part(ex.title, doc.location(), ex.blocks.toMutableList())
        if (ex.blocks.isEmpty()) log("  ! No readable text found on this page.")
        var cur = doc
        var curTitle = ex.title
        var n = 1
        while (true) {
            if (!budgetLeft()) { warn("Stopped after ${s.maxPagesPerLink} pages of “next” links for ${Urls.hostKey(url)} (the “Max pages per link” limit)."); break }
            currentCoroutineContext().ensureActive()
            val next = Detect.findNext(cur, s.nextSelector, visited, emptySet(), curTitle, log) ?: break
            if (!fetcher.allowedByRobots(next)) { log("  · Next page blocked by robots.txt; stopping here."); break }
            n++
            report(n - 1, null, "part $n")
            log("  → Next part $n: $next")
            val (d2, e2) = try {
                load(next, visited)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("    ✗ ${e.message}")
                item.parts += Part("Part $n", next, error = e.message ?: "failed")
                if (e is RateLimitedException) warn("${e.host} refused more pages (HTTP 429 Too Many Requests); the chain was cut short.")
                break
            }
            cur = d2; curTitle = e2.title
            item.parts += Part(e2.title, d2.location(), e2.blocks.toMutableList())
        }
        if (item.parts.size == 1) log("  · Single page (no sub-parts or next-page links found).")
        else item.title = Detect.stripPartSuffix(item.title)
        return item
    }

    companion object {
        const val MIN_USEFUL_TEXT = 200
        const val HUB_INTRO_MIN_TEXT = 1000
        const val CONTENT_PAGE_MIN_TEXT = 1500
        const val MAX_INDEX_PAGES = 50
        const val MAX_CHAIN_PER_PART = 100
        /** In follow mode, more links than this on one page triggers the warning. */
        const val LINK_WARN_THRESHOLD = 40
        const val FIRST_N = 25
    }
}
