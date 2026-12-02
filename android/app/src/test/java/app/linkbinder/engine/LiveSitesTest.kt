package app.linkbinder.engine

import app.linkbinder.export.EpubExporter
import app.linkbinder.export.ExportMeta
import app.linkbinder.export.MarkdownExporter
import app.linkbinder.export.wordCount
import app.linkbinder.model.Block
import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.ExtractMode
import app.linkbinder.model.FetchMode
import app.linkbinder.model.ImageMode
import app.linkbinder.model.ItemResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The "golden" suite: real websites, run by hand after parser changes (needs the internet):
 *   LIVE_SITES=1 gradle testDebugUnitTest --tests '*LiveSitesTest*'
 * Skipped otherwise (CI stays offline and deterministic). Writes a report and sample exports to LIVE_OUT.
 */
class LiveSitesTest {
    private val out = File(System.getenv("LIVE_OUT") ?: "build/live").apply { mkdirs() }
    private val report = File(out, "report.txt")

    @Before fun live() = assumeTrue(System.getenv("LIVE_SITES") == "1")

    private val base = CrawlSettings(fetchMode = FetchMode.HTTP, delaySec = 0.8, retries = 1, timeoutSec = 25, maxPagesPerLink = 4)

    private fun note(name: String, text: String) = synchronized(report) { report.appendText("== $name\n$text\n\n") }

    private fun crawl(urls: List<String>, s: CrawlSettings = base): List<ItemResult> = runBlocking {
        val log = StringBuilder()
        val c = Crawler(s, { log.append(it).append('\n') }, { _, _, _, _, _ -> }, null)
        c.run(urls).also { note("crawl ${urls.joinToString()}", log.toString().take(4000)) }
    }

    private fun summary(i: ItemResult) = "title=${i.title} kind=${i.kind} parts=${i.parts.size} words=${wordCount(listOf(i))} " +
        "err=${i.error} diag=${i.diagnosis} byline=${i.byline}"

    private fun text(i: ItemResult) = i.parts.flatMap { it.blocks }.joinToString("\n") { Extractor.plain(it.html) }

    @Test fun wikipediaArticleIsOneLongPage() {
        val i = crawl(listOf("https://en.wikipedia.org/wiki/Ant")).single()
        note("wikipedia", summary(i))
        assertEquals(null, i.error)
        assertEquals(1, i.parts.size)
        assertTrue(wordCount(listOf(i)) > 3000)
        assertTrue("Formicidae" in text(i))
        assertTrue(i.parts[0].blocks.any { "<a href=\"https://en.wikipedia.org/wiki/" in it.html })   // web links kept
    }

    @Test fun pythonTutorialCodeOnly() {
        val i = crawl(listOf("https://docs.python.org/3/tutorial/introduction.html"),
            base.copy(extractMode = ExtractMode.CODE, maxPagesPerLink = 1)).single()
        note("python code-only", summary(i) + "\n" + text(i).take(600))
        val blocks = i.parts.first().blocks
        assertTrue(blocks.count { it.kind == Block.Kind.PRE } >= 10)
        assertTrue(blocks.all { it.kind in setOf(Block.Kind.PRE, Block.Kind.H) })
        assertTrue(text(i).contains(">>> "))
    }

    @Test fun pythonTutorialIndexIsAHub() {
        val p = runBlocking { Crawler(base, {}, { _, _, _, _, _ -> }, null).probe("https://docs.python.org/3/tutorial/index.html") }
        note("python index probe", p.toString())
        assertTrue(p.kind, p.kind.startsWith("index of"))
    }

    @Test fun quotesChainFollowsNext() {
        val i = crawl(listOf("https://quotes.toscrape.com/"), base.copy(maxPagesPerLink = 3)).single()
        note("quotes chain", summary(i))
        assertTrue(i.parts.size >= 2)
        assertTrue("Einstein" in text(i))
    }

    @Test fun jsOnlyPageIsDiagnosedWithoutRenderer() {
        val p = runBlocking { Crawler(base, {}, { _, _, _, _, _ -> }, null).probe("https://quotes.toscrape.com/js/") }
        note("quotes js probe", p.toString())
        assertEquals(Diagnosis.EMPTY, p.diagnosis)
    }

    @Test fun booksScanFindsProducts() {
        val f = runBlocking { Discover(Fetcher(base, {}, null)).scan("https://books.toscrape.com/") }
        note("books scan", "${f.size} found\n" + f.take(10).joinToString("\n"))
        assertTrue(f.size >= 20)
        assertTrue(f.any { "/catalogue/" in it.url })
    }

    @Test fun sitemapDiscovery() {
        val f = runBlocking { Discover(Fetcher(base, {}, null)).scan("https://kotlinlang.org/docs/home.html", only = "/docs/") }
        note("kotlin docs scan", "${f.size} found; by source: " + f.groupBy { it.source }.mapValues { it.value.size } +
            "\n" + f.take(8).joinToString("\n"))
        assertTrue(f.size >= 50)
        assertTrue(f.all { "/docs/" in it.url })
    }

    @Test fun feedDiscovery() {
        val f = runBlocking { Discover(Fetcher(base, {}, null)).scan("https://blog.jetbrains.com/kotlin/") }
        note("jetbrains blog scan", "${f.size} found; by source: " + f.groupBy { it.source }.mapValues { it.value.size })
        assertTrue(f.any { it.source == "feed" })
    }

    @Test fun recipeCard() {
        val urls = listOf(
            "https://www.bbcgoodfood.com/recipes/easy-pancakes",
            "https://cookieandkate.com/best-lentil-soup-recipe/",
            "https://www.recipetineats.com/chicken-stir-fry/",
        )
        val items = crawl(urls, base.copy(recipeScale = 2.0, maxPagesPerLink = 1))
        items.forEach { note("recipe", summary(it) + "\n" + text(it).take(700)) }
        val ok = items.filter { it.kind == "recipe" }
        assertTrue("no recipe card from ${items.map { summary(it) }}", ok.isNotEmpty())
        ok.forEach { r ->
            assertTrue(r.parts[0].blocks.any { it.marker == "☐" })
            assertTrue(r.parts[0].blocks.any { it.kind == Block.Kind.H && "Method" in it.html })
        }
    }

    @Test fun redditThread() {
        // Find a current thread, then read it.
        // Reddit answers scripts without a browser engine with a challenge page (the app renders it in the WebView).
        val listing = try { runBlocking { Fetcher(base, {}, null).fetchText("https://www.reddit.com/r/AskHistorians/top.json?t=year&limit=3") } }
            catch (e: FetchException) { note("reddit", "blocked without a browser engine: ${e.message}"); null }
        assumeTrue("Reddit blocks plain HTTP clients here", listing != null)
        val id = Regex("\"permalink\":\\s*\"(/r/[^\"]+)\"").find(listing!!)?.groupValues?.get(1)
        assumeTrue("Reddit listing not available", id != null)
        val i = crawl(listOf("https://www.reddit.com$id")).single()
        note("reddit", summary(i) + "\n" + i.parts.firstOrNull()?.blocks?.filter { it.kind == Block.Kind.COMMENT }?.take(5)
            ?.joinToString("\n") { "  ".repeat(it.level) + it.marker })
        assertEquals(null, i.error)
        assertTrue(i.parts[0].blocks.any { it.kind == Block.Kind.COMMENT })
    }

    @Test fun errorDiagnoses() {
        val items = crawl(listOf("https://httpbin.org/status/404", "https://httpbin.org/status/403", "https://httpbin.org/status/429"),
            base.copy(retries = 0))
        items.forEach { note("errors", summary(it)) }
        assertEquals(Diagnosis.NOT_FOUND, items[0].diagnosis)
        assertEquals(Diagnosis.BLOCKED, items[1].diagnosis)
        assertEquals(Diagnosis.RATE_LIMITED, items[2].diagnosis)
    }

    @Test fun pasteManyLinksThenExport() {
        val pasted = """Reading list for the weekend:
            1) https://docs.python.org/3/tutorial/appetite.html?utm_source=newsletter,
            2) [Kotlin basics](https://kotlinlang.org/docs/basic-syntax.html)
            3) https://docs.python.org/3/tutorial/appetite.html (dup)
            see also www.gutenberg.org/ebooks/1342"""
        val links = Urls.extractLinks(pasted)
        note("paste", links.joinToString("\n"))
        assertEquals(listOf("https://docs.python.org/3/tutorial/appetite.html", "https://kotlinlang.org/docs/basic-syntax.html"), links.take(2))
        val items = crawl(links.take(2), base.copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 1))
        items.forEach { note("export source", summary(it)) }
        assertTrue(items.all { it.error == null && wordCount(listOf(it)) > 200 })
        // Kotlin docs put code in <div class="code-block">, not <pre>: it must still come out as code.
        assertTrue(items[1].parts[0].blocks.any { it.kind == Block.Kind.PRE && "package my.demo" in it.html })
        assertTrue(items[1].parts[0].blocks.none { "utm_source" in it.html })
        val meta = ExportMeta("Weekend reading", captureDate = true)
        File(out, "weekend.md").writeText(MarkdownExporter.single(items, meta))
        File(out, "weekend.epub").writeBytes(EpubExporter.bytes(items, meta))
        File(out, "weekend-split.zip").outputStream().use { MarkdownExporter.zip(items, meta, true, emptyMap(), it) }
        assertTrue(File(out, "weekend.epub").length() > 2000)
    }

    @Test fun imagesAndModesOnARealArticle() {
        val url = "https://en.wikipedia.org/wiki/Honey_bee"
        val withImages = crawl(listOf(url), base.copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 1)).single()
        val imgs = withImages.parts[0].blocks.filter { it.kind == Block.Kind.IMG }
        note("wiki images", "${imgs.size} images: " + imgs.take(3).joinToString { it.html })
        assertTrue(imgs.size >= 3)
        assertTrue(imgs.all { "wikimedia.org/" in it.html })
        assertTrue("srcset preferred", imgs.any { !it.html.contains("/250px-") })
        val outline = crawl(listOf(url), base.copy(extractMode = ExtractMode.OUTLINE, maxPagesPerLink = 1)).single()
        val full = wordCount(listOf(withImages)); val short = wordCount(listOf(outline))
        note("wiki outline", "full=$full outline=$short")
        assertTrue(short in 1 until full / 2)
        val kw = crawl(listOf(url), base.copy(extractMode = ExtractMode.KEYWORDS, keywords = "pollination", maxPagesPerLink = 1)).single()
        note("wiki keywords", "${wordCount(listOf(kw))} words: " + text(kw).take(400))
        assertTrue(text(kw).contains("pollinat", ignoreCase = true))
        assertTrue(wordCount(listOf(kw)) < full / 3)
    }

    @Test fun docsChainStaysInItsSection() {
        val i = crawl(listOf("https://docs.python.org/3/tutorial/appetite.html"), base.copy(maxPagesPerLink = 60, delaySec = 0.4)).single()
        note("python chain", summary(i) + " | " + i.parts.joinToString(" ") { it.url })
        assertTrue(i.parts.size in 10..25)
        assertTrue(i.parts.all { "/3/tutorial/" in it.url })
    }

    @Test fun wikipediaBurstWithoutRateLimits() {
        val titles = listOf("Ant", "Bee", "Wasp", "Termite", "Beetle", "Butterfly", "Moth", "Dragonfly", "Grasshopper", "Cricket_(insect)")
        val t0 = System.currentTimeMillis()
        val items = crawl(titles.map { "https://en.wikipedia.org/wiki/$it" }, base.copy(delaySec = 0.3, maxPagesPerLink = 1))
        val secs = (System.currentTimeMillis() - t0) / 1000
        note("wikipedia burst", "${items.size} articles in ${secs}s; errors: " + items.filter { it.error != null }.map { "${it.url} ${it.diagnosis}" })
        assertTrue(items.all { it.error == null && wordCount(listOf(it)) > 1000 })
    }
}
