package app.linkbinder.engine

import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/** A link found by scanning a site: where it came from helps the user decide what to keep. */
data class Found(val url: String, val title: String, val source: String)

/**
 * "Fetch links from this page": the page's chapter list and content links, its RSS/Atom feeds, and the site's
 * sitemaps (robots.txt Sitemap: lines, /sitemap.xml, nested sitemap indexes). Ordered, de-duplicated, filtered.
 */
class Discover(private val fetcher: Fetcher, private val log: (String) -> Unit = {}) {
    companion object {
        const val MAX_RESULTS = 3000
        private const val MAX_SITEMAPS = 8
    }

    suspend fun scan(url: String, only: String = "", skip: String = ""): List<Found> {
        val out = LinkedHashMap<String, Found>()
        fun add(u: String, title: String, source: String) {
            if (out.size >= MAX_RESULTS || !Urls.isLikelyPage(u) || !Urls.passesFilters(u, only, skip)) return
            out.putIfAbsent(Urls.normalize(u), Found(u, title.trim().ifEmpty { Urls.pathQuery(u) }, source))
        }

        val page = fetcher.fetch(url)
        val doc = page.doc
        Detect.detectHub(doc)?.links?.forEach { (u, t) -> add(u, t, "chapter list") }
        val content = Detect.contentLinks(doc)

        // Feeds announced by the page.
        val feeds = doc.select("link[rel=alternate][type*=rss], link[rel=alternate][type*=atom]")
            .mapNotNull { Urls.absolutize(doc.location(), it.attr("href")) }.distinct().take(3)
        for (f in feeds) try {
            parseFeed(fetcher.fetchText(f)).forEach { (u, t) -> add(u, t, "feed") }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { log("  · Feed $f: ${e.message}") }

        // Sitemaps: from robots.txt, then the usual locations.
        val origin = Urls.origin(page.finalUrl)
        val section = Urls.pathQuery(url).substringBefore('?').trimEnd('/').substringBeforeLast('/').takeIf { it.length > 1 }
        val sitemaps = ArrayDeque<String>()
        try {
            Regex("(?im)^\\s*sitemap:\\s*(\\S+)").findAll(fetcher.fetchText("$origin/robots.txt")).forEach { sitemaps += it.groupValues[1] }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { }
        if (sitemaps.isEmpty()) sitemaps += listOf("$origin/sitemap.xml", "$origin/sitemap_index.xml")
        var read = 0
        val seenMaps = HashSet<String>()
        while (sitemaps.isNotEmpty() && read < MAX_SITEMAPS && out.size < MAX_RESULTS) {
            val sm = sitemaps.removeFirst()
            if (!seenMaps.add(sm)) continue
            try {
                val xml = fetcher.fetchText(sm)
                read++
                val (children, pages) = parseSitemap(xml)
                // Prefer child sitemaps that look related to the section the user pasted.
                sitemaps.addAll(children.sortedByDescending { section != null && section.trim('/').split('/').last() in it })
                for ((u, t) in pages) if (section == null || Urls.pathQuery(u).startsWith(section)) add(u, t, "sitemap")
            } catch (e: CancellationException) { throw e } catch (e: Exception) { }
        }
        content.forEach { (u, t) -> add(u, t, "page link") }
        log("  · Found ${out.size} link(s) on ${Urls.hostKey(url)}.")
        return out.values.toList()
    }

    /** RSS <item><link> / Atom <entry><link href>, with titles. */
    fun parseFeed(xml: String): List<Pair<String, String>> {
        val d = Jsoup.parse(xml, "", Parser.xmlParser())
        val rss = d.select("item").mapNotNull { i ->
            val link = i.selectFirst("link")?.text()?.trim()?.ifEmpty { null } ?: i.selectFirst("guid")?.text()?.trim()
            link?.takeIf { it.startsWith("http") }?.let { it to (i.selectFirst("title")?.text() ?: "") }
        }
        val atom = d.select("entry").mapNotNull { e ->
            val link = e.select("link").firstOrNull { it.attr("rel").isEmpty() || it.attr("rel") == "alternate" }?.attr("href")
            link?.takeIf { it.startsWith("http") }?.let { it to (e.selectFirst("title")?.text() ?: "") }
        }
        return rss + atom
    }

    /** (child sitemaps, page URLs) of a sitemap or sitemap index. */
    fun parseSitemap(xml: String): Pair<List<String>, List<Pair<String, String>>> {
        val d = Jsoup.parse(xml, "", Parser.xmlParser())
        val children = d.select("sitemap > loc").map { it.text().trim() }.filter { it.startsWith("http") }
        val pages = d.select("url").mapNotNull { u ->
            val loc = u.selectFirst("loc")?.text()?.trim() ?: return@mapNotNull null
            if (!loc.startsWith("http")) return@mapNotNull null
            val title = u.selectFirst("news|title, title")?.text() ?: ""
            loc to title
        }
        return children to pages
    }
}
