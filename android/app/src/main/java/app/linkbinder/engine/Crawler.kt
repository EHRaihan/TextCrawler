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

/** Processes the queue strictly top to bottom, auto-detecting single pages, hubs and "next" chains. */
class Crawler(
    private val s: CrawlSettings,
    private val log: (String) -> Unit,
    private val progress: Progress,
    renderer: Renderer?,
) {
    private val fetcher = Fetcher(s, log, renderer)
    private var pages = 0
    private var itemIdx = 0
    private var itemTotal = 0

    private fun budgetLeft() = pages < s.maxPagesPerLink

    private fun report(part: Int, total: Int?, msg: String) =
        progress(itemIdx, itemTotal, part, total, "Link ${itemIdx + 1} of $itemTotal — $msg")

    suspend fun run(urls: List<String>): List<ItemResult> {
        val results = mutableListOf<ItemResult>()
        itemTotal = urls.size
        for ((i, url) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            itemIdx = i
            pages = 0
            log("[${i + 1}/${urls.size}] $url")
            report(0, null, "loading")
            val item = try {
                process(url)
            } catch (e: CancellationException) {
                throw e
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
        val page = fetcher.fetch(url)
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

    private suspend fun process(url: String): ItemResult {
        val visited = HashSet<String>()
        val (doc, ex) = load(url, visited)
        val hub = Detect.detectHub(doc, s.linkSelector, log)
        val isHub = when {
            hub == null -> false
            hub.bySelector -> true
            hub.selfListed -> { log("  · This page is one part of a listed series; following the chain from here."); false }
            ex.textLen >= CONTENT_PAGE_MIN_TEXT && hub.links.size <= 3 -> false
            else -> true
        }
        return if (isHub) processHub(url, doc, ex, hub!!) else processChain(url, doc, ex, visited)
    }

    private suspend fun processHub(url: String, doc: Document, ex: Extracted, hub: Hub): ItemResult {
        val visited = hashSetOf(Urls.normalize(url), Urls.normalize(doc.location()))
        val links = hub.links.toMutableList()
        val known = links.map { Urls.normalize(it.first) }.toMutableSet()

        // A long index can itself be paginated (chapters 1–50 on page 1, 51–100 on page 2…).
        var indexDoc = doc
        var indexPages = 1
        while (indexPages < MAX_INDEX_PAGES && budgetLeft()) {
            val next = Detect.findNext(indexDoc, "", visited, known) ?: break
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
            item.parts += try {
                loadPart(u, label, visited, known)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("    ✗ ${e.message}")
                Part(label.ifEmpty { u }, u, error = e.message ?: "failed")
            }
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
            hops++
            log("    → continuation page ${hops + 1}")
            val (d2, e2) = load(next, visited)
            cur = d2; curTitle = e2.title
            part.blocks += e2.blocks
        }
        return part
    }

    private suspend fun processChain(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        val item = ItemResult(url, ex.title)
        item.parts += Part(ex.title, doc.location(), ex.blocks.toMutableList())
        if (ex.blocks.isEmpty()) log("  ! No readable text found on this page.")
        var cur = doc
        var curTitle = ex.title
        var n = 1
        while (true) {
            if (!budgetLeft()) { log("  ! Reached the limit of ${s.maxPagesPerLink} pages for this link."); break }
            currentCoroutineContext().ensureActive()
            val next = Detect.findNext(cur, s.nextSelector, visited, emptySet(), curTitle, log) ?: break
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
    }
}
