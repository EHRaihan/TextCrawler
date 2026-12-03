package app.linkbinder.engine

import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.ExtractMode
import app.linkbinder.model.ImageMode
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
/** What "Test 1st link" reports before a long crawl. */
data class Probe(val title: String, val kind: String, val words: Int, val preview: List<String>, val diagnosis: Diagnosis?,
                 val error: String?)

class Crawler(
    private val base: CrawlSettings,
    private val log: (String) -> Unit,
    private val progress: Progress,
    renderer: Renderer?,
    /** Asked when "follow every link" would open a lot of pages. Without it, only the first links are followed. */
    private val confirm: (suspend (LinkWarning) -> FollowDecision)? = null,
    /** Saved per-site rules (selectors, filters, extract mode), by host. */
    private val siteRules: Map<String, CrawlSettings> = emptyMap(),
    cookies: ((String) -> String?)? = null,
    local: ((String) -> String?)? = null,
    /** Suspends while the user has paused the run (called before every page). */
    private val pauseGate: (suspend () -> Unit)? = null,
) {
    private var s = base
    private val fetcher = Fetcher(base, log, renderer, cookies, local)

    private var currentHost = ""

    private fun opts() = ExtractOptions(
        fingerprint = fingerprints[currentHost] ?: "",
        contentSelector = s.contentSelector, excludeSelector = s.excludeSelector,
        images = s.images != ImageMode.TEXT, mode = s.extractMode,
        keywords = s.keywords.split(',').map { it.trim() }.filter { it.isNotEmpty() },
    )

    /** One forum/Q&A post's body, with code, lists and links kept. */
    private fun postBlocks(el: org.jsoup.nodes.Element): List<app.linkbinder.model.Block> {
        val shell = Document.createShell(el.ownerDocument()?.location() ?: "")
        val box = shell.body().appendElement("div").addClass("lb-post")
        el.childNodes().forEach { box.appendChild(it.clone()) }
        return Extractor.extract(shell, log = {}, opts = opts().copy(contentSelector = ".lb-post", fingerprint = "",
            mode = app.linkbinder.model.ExtractMode.FULL, keywords = emptyList())).blocks
    }

    private fun extract(doc: Document, excludeUrls: Set<String> = emptySet()): Extracted {
        if (s.contentSelector.isBlank())
            Forums.read(doc, Forums.Limits(s.threadAnswers, s.threadComments), ::postBlocks)?.let { return it }
        currentHost = Urls.hostKey(doc.location())
        val ex = Extractor.extract(doc, excludeUrls = excludeUrls, log = log, opts = opts())
        if (ex.fingerprint.isNotEmpty()) fingerprints[currentHost] = ex.fingerprint
        if (ex.healed && healedHosts.add(currentHost))
            warn("$currentHost changed its page layout, so your saved content selector no longer matched. LinkBinder " +
                "found the most similar part of each page instead; check the result, and update the selector if needed.")
        return ex
    }

    private fun keep(u: String) = Urls.passesFilters(u, s.onlyMatching, s.skipMatching)

    /** Structural fingerprints of what saved content selectors matched, by host (persisted by the app). */
    val fingerprints = HashMap<String, String>()
    /** Hosts whose saved selector had to be relocated this run. */
    val healedHosts = mutableSetOf<String>()

    /** Uses the site's saved rules (if any) for the link about to be processed. */
    private fun useRulesFor(url: String) {
        val rules = siteRules[Urls.hostKey(url)]
        s = if (rules != null) {
            log("  · Using your saved rules for ${Urls.hostKey(url)}.")
            rules.copy(delaySec = base.delaySec, retries = base.retries, timeoutSec = base.timeoutSec, fetchMode = base.fetchMode,
                maxPagesPerLink = base.maxPagesPerLink, respectRobots = base.respectRobots, images = base.images)
        } else base
    }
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

    /** [titles]: optional title per link (same order), replacing the page's own. */
    suspend fun run(urls: List<String>, titles: List<String> = emptyList()): List<ItemResult> {
        val results = mutableListOf<ItemResult>()
        itemTotal = urls.size
        for ((i, url) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            itemIdx = i
            pages = 0
            rateLimitedInARow = 0
            log("[${i + 1}/${urls.size}] $url")
            useRulesFor(url)
            report(0, null, "loading")
            val item = try {
                process(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitedException) {
                warn("${e.host} refused to send pages (HTTP 429 Too Many Requests). Wait a while, or raise the delay between requests, then try again.")
                ItemResult(url, url, error = e.message ?: "rate limited", diagnosis = Diagnosis.RATE_LIMITED)
            } catch (e: FetchException) {
                log("  ✗ ${e.diagnosis.label}: ${e.message}")
                ItemResult(url, url, error = e.message ?: e.javaClass.simpleName, diagnosis = e.diagnosis)
            } catch (e: Exception) {
                log("  ✗ Failed: ${e.message}")
                ItemResult(url, url, error = e.message ?: e.javaClass.simpleName, diagnosis = Diagnosis.OTHER)
            }
            finishItem(item, titles.getOrNull(i))
            results += item
        }
        progress(urls.size, urls.size, 0, null, "All links processed")
        return results
    }

    private fun finishItem(item: ItemResult, title: String?) {
        if (!title.isNullOrBlank()) item.title = title.trim()
        if (item.error == null) {
            val n = item.parts.size
            if (item.parts.isNotEmpty() && item.parts.all { it.blocks.isEmpty() && it.error == null }) item.diagnosis = Diagnosis.EMPTY
            if (item.kind.isEmpty()) item.kind = if (n <= 1) "single page" else "$n parts"
            log("  ✓ “${item.title}” — ${item.kind}")
        }
    }

    private suspend fun load(url: String, visited: MutableSet<String>): Pair<Document, Extracted> {
        pauseGate?.invoke()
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
        var ex = extract(doc)
        if (ex.textLen < MIN_USEFUL_TEXT && !page.rendered && fetcher.canRender) {
            log("  · Little text found; retrying with JavaScript rendering…")
            try {
                val p2 = fetcher.fetch(url, forceRender = true)
                val ex2 = extract(p2.doc)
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
        if (Threads.isRedditThread(url)) return Threads.reddit(fetcher, url, log)
        val visited = HashSet<String>()
        val (doc, ex) = load(url, visited)
        structured(url, doc)?.let { return it }
        if (s.followLinks) return processFollow(url, doc, ex, visited).also { it.byline = Structured.byline(doc) }
        return processDetected(url, doc, ex, visited).also { it.byline = Structured.byline(doc) }
    }

    /** Recipe cards (and, in outline mode, Q&A / how-to steps) straight from the page's schema.org data. */
    private fun structured(url: String, doc: Document): ItemResult? {
        val r = (if (s.cleanRecipes) Structured.recipe(doc, s.recipeScale) else null)
            ?: (if (s.extractMode == ExtractMode.OUTLINE) Structured.howTo(doc) ?: Structured.faq(doc) else null)
            ?: return null
        log("  · ${r.kind.replaceFirstChar { it.uppercase() }} found in the page's structured data; keeping just that.")
        return ItemResult(url, r.title, mutableListOf(Part(r.title, doc.location(), r.blocks.toMutableList())), kind = r.kind,
            byline = Structured.byline(doc))
    }

    private suspend fun processDetected(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        // Procedure step: if the site offers the whole text on one page, read that one page instead of every chapter.
        if (s.linkSelector.isBlank() && s.nextSelector.isBlank()) Detect.wholeTextLink(doc)?.let { whole ->
            try {
                log("  · The page links to the whole text on one page; reading that instead of each part.")
                val (d2, e2) = load(whole, visited)
                if (e2.textLen > ex.textLen * 1.3) {
                    return ItemResult(url, ex.title.ifEmpty { e2.title }, mutableListOf(Part(e2.title, d2.location(), e2.blocks.toMutableList())),
                        kind = "whole text on one page")
                }
                log("    · That page wasn't longer; using the normal way.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("    · Couldn't read it (${e.message}); using the normal way.")
            }
        }
        val hub = Detect.detectHub(doc, s.linkSelector, log)
        val isHub = when {
            hub == null -> false
            hub.bySelector -> true
            hub.selfListed -> { log("  · This page is one part of a listed series; following the chain from here."); false }
            // A long article is only an index when its links clearly say "Chapter/Part N".
            ex.textLen >= CONTENT_PAGE_MIN_TEXT && (hub.links.size <= 3 || !hub.partWords) &&
                !(hub.links.size >= 4 && Detect.linkShare(doc) > 0.5) -> false
            else -> true
        }
        return if (isHub) processHub(url, doc, ex, hub!!) else processChain(url, doc, ex, visited)
    }

    // ------------------------------------------------------------- follow mode
    private suspend fun processFollow(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        val item = ItemResult(url, ex.title)
        item.parts += Part(ex.title, doc.location(), ex.blocks.toMutableList())
        val first = Detect.contentLinks(doc).filter { Urls.normalize(it.first) !in visited && keep(it.first) }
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
                    if (level < s.followDepth && !stopDeeper) children = Detect.contentLinks(d).filter { Urls.normalize(it.first) !in visited && keep(it.first) }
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
        val links = hub.links.filter { keep(it.first) }.toMutableList()
        if (links.size < hub.links.size) log("  · Your URL filters skipped ${hub.links.size - links.size} link(s).")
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
            for ((u, t) in more.links) if (keep(u) && known.add(Urls.normalize(u))) { links += u to t; added++ }
            if (added == 0) break
            indexDoc = p.doc; indexPages++
        }

        log("  · Multi-part index detected: ${links.size} part link(s).")
        if (links.size > s.maxPagesPerLink)
            warn("This index lists ${links.size} parts but “Max pages per link” is ${s.maxPagesPerLink}; only the first ones will be included.")
        val item = ItemResult(url, ex.title)
        val intro = if (s.contentSelector.isBlank()) extract(doc, known) else ex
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
        item.kind = "index of ${links.size} parts"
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
    /** The folder the first two pages of a chain share ("/3/tutorial/"), or null when that says nothing ("/"). */
    private fun chainSection(urls: List<String>): String? {
        if (urls.size < 2) return null
        val a = Urls.pathQuery(urls[0]).substringBefore('?').substringBeforeLast('/') + "/"
        val b = Urls.pathQuery(urls[1]).substringBefore('?').substringBeforeLast('/') + "/"
        var i = 0
        while (i < minOf(a.length, b.length) && a[i] == b[i]) i++
        val common = a.substring(0, i).substringBeforeLast('/') + "/"
        return common.takeIf { it.count { c -> c == '/' } >= 2 }
    }

    private suspend fun processChain(url: String, doc: Document, ex: Extracted, visited: MutableSet<String>): ItemResult {
        val item = ItemResult(url, ex.title)
        item.parts += Part(ex.title, doc.location(), ex.blocks.toMutableList())
        if (ex.blocks.isEmpty()) log("  ! No readable text found on this page.")
        var cur = doc
        var curTitle = ex.title
        var n = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = Detect.findNext(cur, s.nextSelector, visited, emptySet(), curTitle, log) ?: break
            if (!budgetLeft()) {
                warn("Stopped after ${s.maxPagesPerLink} page${if (s.maxPagesPerLink == 1) "" else "s"} of “next” links for " +
                    "${Urls.hostKey(url)} (the “Max pages per link” limit).")
                break
            }
            if (!fetcher.allowedByRobots(next)) { log("  · Next page blocked by robots.txt; stopping here."); break }
            // Stay in the series: once two pages show which folder it lives in (/3/tutorial/), a "next" link that
            // leaves it (Sphinx docs go on into the library reference) ends the chain. A next-page selector overrides.
            val section = chainSection(item.parts.map { it.url })
            if (s.nextSelector.isBlank() && section != null && !Urls.pathQuery(next).startsWith(section)) {
                log("  · The next page ($next) leaves $section; that's the end of this series.")
                break
            }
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
        else { item.title = Detect.stripPartSuffix(item.title); item.kind = "chain of ${item.parts.size} pages" }
        return item
    }

    // ------------------------------------------------------------- test, update, retry
    /** Reads only the first page and says what a full run would do (no parts are fetched). */
    suspend fun probe(url: String): Probe {
        useRulesFor(url)
        return try {
            if (Threads.isRedditThread(url)) {
                val item = Threads.reddit(fetcher, url, log)
                val text = item.parts.flatMap { it.blocks }.map { Extractor.plain(it.html) }
                return Probe(item.title, item.kind, text.sumOf { words(it) }, text.take(3), null, null)
            }
            val (doc, ex) = load(url, HashSet())
            structured(url, doc)?.let { item ->
                val text = item.parts.flatMap { it.blocks }.map { Extractor.plain(it.html) }
                return Probe(item.title, item.kind, text.sumOf { words(it) }, text.take(3), null, null)
            }
            val hub = Detect.detectHub(doc, s.linkSelector)
            val next = Detect.findNext(doc, s.nextSelector, hashSetOf(Urls.normalize(url)), emptySet(), ex.title)
            val kind = when {
                s.followLinks -> "follows ${Detect.contentLinks(doc).count { keep(it.first) }} links on the page"
                hub != null && !hub.selfListed && (ex.textLen < CONTENT_PAGE_MIN_TEXT || (hub.links.size > 3 &&
                    (hub.partWords || Detect.linkShare(doc) > 0.5))) ->
                    "index of ${hub.links.count { keep(it.first) }} parts"
                next != null -> "first page of a chain (next: ${Urls.pathQuery(next)})"
                else -> "single page"
            }
            val text = ex.blocks.filter { it.kind != app.linkbinder.model.Block.Kind.IMG }.map { Extractor.plain(it.html) }
            val total = text.sumOf { words(it) }
            Probe(ex.title, kind, total, text.filter { it.isNotBlank() }.take(3),
                if (total < 30) Diagnosis.EMPTY else null, null)
        } catch (e: FetchException) {
            Probe(url, "", 0, emptyList(), e.diagnosis, e.message)
        }
    }

    /**
     * New chapters of a series built before: re-reads the index (or follows "next" from the last part) and returns
     * only the parts that weren't in [old].
     */
    suspend fun update(old: ItemResult): List<Part> {
        useRulesFor(old.url)
        itemTotal = 1; itemIdx = 0; pages = 0
        val known = old.parts.map { Urls.normalize(it.url) }.toHashSet()
        val visited = HashSet<String>(known)
        val fresh = mutableListOf<Part>()
        val (doc, ex) = load(old.url, visited)
        val hub = Detect.detectHub(doc, s.linkSelector, log)
        if (hub != null && !hub.selfListed && old.parts.size > 1 && (ex.textLen < CONTENT_PAGE_MIN_TEXT || hub.partWords)) {
            val hubLinks = hub.links.map { Urls.normalize(it.first) }.toSet()
            val tmp = ItemResult(old.url, old.title)
            for ((u, label) in hub.links) {
                if (Urls.normalize(u) in known || !keep(u)) continue
                if (!budgetLeft()) break
                report(fresh.size, null, "new part ${fresh.size + 1}")
                log("  → New: ${label.ifEmpty { u }}")
                if (!loadPartOrNote(u, label, visited, tmp) { pu, pl -> loadPart(pu, pl, visited, hubLinks) }) break
            }
            fresh += tmp.parts
        } else {
            // A chain: continue from the last part we have.
            val lastUrl = old.parts.lastOrNull()?.url ?: old.url
            var cur = if (Urls.normalize(lastUrl) == Urls.normalize(old.url)) doc else load(lastUrl, visited).first
            var curTitle = cur.title()
            while (budgetLeft()) {
                currentCoroutineContext().ensureActive()
                val next = Detect.findNext(cur, s.nextSelector, visited, emptySet(), curTitle, log) ?: break
                val section = chainSection(old.parts.map { it.url })
                if (s.nextSelector.isBlank() && section != null && !Urls.pathQuery(next).startsWith(section)) break
                log("  → New: $next")
                report(fresh.size, null, "new part ${fresh.size + 1}")
                val (d2, e2) = load(next, visited)
                fresh += Part(e2.title, d2.location(), e2.blocks.toMutableList())
                cur = d2; curTitle = e2.title
            }
        }
        log("  · ${fresh.size} new part(s).")
        return fresh
    }

    /** Fetches one page again (a part that failed before). */
    suspend fun refetchPart(part: Part): Part {
        useRulesFor(part.url)
        val (d, e) = load(part.url, HashSet())
        return Part(part.title.ifEmpty { e.title }, d.location(), e.blocks.toMutableList())
    }

    private fun words(t: String) = t.split(Regex("\\s+")).count { it.isNotBlank() }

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
