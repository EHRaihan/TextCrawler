package app.linkbinder.engine

import app.linkbinder.model.CrawlSettings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test


/** Same fixture site as tests/smoke_test.py: single page, chapter hub (with a 2-page chapter), next-chain. */
class CrawlerTest {
    companion object {
        private lateinit var server: ServerSocket
        private lateinit var base: String

        private const val NOISE = """
<header class="site-header"><nav><a href="/">Home</a> <a href="/about">About</a></nav></header>
<aside class="sidebar"><h3>Popular</h3><ul><li><a href="/x">SIDEBAR_JUNK one</a></li><li><a href="/y">two</a></li></ul></aside>
<div class="advertisement">ADVERT_JUNK buy now</div>
<footer class="site-footer">FOOTER_JUNK &copy; 2026</footer>
<script>var TRACKER_JUNK = 1;</script>"""

        private fun page(title: String, body: String, extra: String = "") =
            """<!doctype html><html><head><meta charset="utf-8"><title>$title | Demo Site</title></head>
<body>$NOISE<main><article><h1>$title</h1>$body</article>$extra</main>
<div id="comments" class="comments">COMMENT_JUNK great post</div></body></html>"""

        private fun para(tag: String, n: Int = 6) = (1..n).joinToString("") {
            "<p>$tag paragraph $it: Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do <b>eiusmod</b> " +
                "tempor <i>incididunt</i> ut labore et dolore magna aliqua. Curly “quotes” and café — fine.</p>"
        }

        private val SITE = mapOf(
            "/single.html" to page("Standalone Essay", para("ESSAY") + "<ul><li>first point</li><li>second point</li></ul>"),
            "/story/index.html" to page("The Long Story", "<p>A short blurb about the story.</p>" +
                "<ol class='chapters'><li><a href='ch1.html'>Chapter 1: Arrival</a></li>" +
                "<li><a href='ch2.html'>Chapter 2: Departure</a></li><li><a href='ch3.html'>Chapter 3: Return</a></li></ol>"),
            "/story/ch1.html" to page("Chapter 1: Arrival", para("CH1"), "<div class='chapter-nav'><a href='ch2.html'>Next Chapter</a></div>"),
            "/story/ch2.html" to page("Chapter 2: Departure", para("CH2A"), "<div class='pagination'><a href='ch2.html?page=2'>Next page</a></div>"),
            "/story/ch2.html?page=2" to page("Chapter 2: Departure", para("CH2B", 3), "<div class='chapter-nav'><a href='ch3.html'>Next Chapter</a></div>"),
            "/story/ch3.html" to page("Chapter 3: Return", para("CH3")),
            "/serial/part-1.html" to page("Serial - Part 1", para("SER1"), "<div class='post-nav'><a href='part-2.html'>Next Part »</a></div>"),
            "/serial/part-2.html" to page("Serial - Part 2", para("SER2"), "<div class='post-nav'><a href='part-3.html'>Next Part »</a></div>"),
            "/serial/part-3.html" to page("Serial - Part 3", para("SER3"), "<div class='post-nav'><a href='part-1.html'>Back to start</a></div>"),

            // Wikipedia-like article: long text plus a references list full of ISBN links (the bug from the phone).
            "/wiki/Cruiser" to page("Chilean cruiser", para("WIKI", 14) +
                "<h2>References</h2><div class='reflist'><ol class='references'>" +
                (1..15).joinToString("") { "<li><cite>A book. <a href='/wiki/Special:BookSources/978-0-7546-34$it-1'>978-0-7546-34$it-1</a></cite></li>" } +
                "</ol></div>"),

            // robots.txt blocks /private/: that part must be skipped, the others kept.
            "/robots.txt" to "User-agent: *\nDisallow: /private/\n",
            "/rb/index.html" to page("Robots Book", "<p>Index.</p><ol><li><a href='/rb/ch1.html'>Chapter 1: One</a></li>" +
                "<li><a href='/private/ch2.html'>Chapter 2: Two</a></li><li><a href='/rb/ch3.html'>Chapter 3: Three</a></li></ol>"),
            "/rb/ch1.html" to page("Chapter 1: One", para("RB1")),
            "/private/ch2.html" to page("Chapter 2: Two", para("RB2")),
            "/rb/ch3.html" to page("Chapter 3: Three", para("RB3")),

            // Follow-every-link mode: root links to a, b, c (and a links to a1); nav links must be ignored.
            "/fl/root.html" to page("Follow Root", para("ROOT", 2) +
                "<p>See <a href='/fl/a.html'>Alpha</a>, <a href='/fl/b.html'>Beta</a> and <a href='/fl/c.html'>Gamma</a>.</p>",
                "<nav><a href='/fl/navonly.html'>Nav only</a></nav>"),
            "/fl/a.html" to page("Alpha", para("ALPHA", 2) + "<p>Deeper: <a href='/fl/a1.html'>Alpha One</a>.</p>"),
            "/fl/b.html" to page("Beta", para("BETA", 2)),
            "/fl/c.html" to page("Gamma", para("GAMMA", 2)),
            "/fl/a1.html" to page("Alpha One", para("ALPHAONE", 2)),
            "/fl/navonly.html" to page("Nav", para("NAVONLY", 2)),

            // A page with 60 links: follow mode must stop and ask first.
            "/many/index.html" to page("Many Links", para("MANY", 2) + "<ul class='list'>" +
                (1..60).joinToString("") { "<li><a href='/many/p$it.html'>Item $it topic</a></li>" } + "</ul>"),

            // Chapters that are always rate-limited (served as 429 below).
            "/limited/index.html" to page("Limited Book", "<p>Index.</p><ol>" +
                (1..5).joinToString("") { "<li><a href='/limited/ch$it.html'>Chapter $it: Limited</a></li>" } + "</ol>"),
        ) + (1..60).associate { "/many/p$it.html" to page("Many page $it", para("MP$it", 1)) }

        /** Minimal HTTP/1.0 server on plain sockets (com.sun.net.httpserver isn't on Android's classpath). */
        private fun serve(socket: Socket) {
            socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return@use
            while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val body = SITE[path]
            val out = s.getOutputStream()
            if (path.startsWith("/limited/ch")) {
                out.write("HTTP/1.0 429 Too Many Requests\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } else if (body == null) {
                out.write("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } else {
                val bytes = body.toByteArray(Charsets.UTF_8)
                out.write(("HTTP/1.0 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                out.write(bytes)
            }
            out.flush()
            }
        }

        @BeforeClass @JvmStatic
        fun start() {
            server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (e: Exception) { break }
                    thread(isDaemon = true) { try { serve(client) } catch (_: Exception) {} }
                }
            }
            base = "http://127.0.0.1:${server.localPort}"
        }

        @AfterClass @JvmStatic
        fun stop() = server.close()
    }

    private fun text(item: app.linkbinder.model.ItemResult) =
        item.parts.flatMap { it.blocks }.joinToString(" ") { Extractor.plain(it.html) }

    @Test
    fun crawlsQueueInOrderWithAllStructures() = runBlocking {
        val logs = mutableListOf<String>()
        val crawler = Crawler(CrawlSettings(delaySec = 0.0, retries = 1, timeoutSec = 10, fetchMode = app.linkbinder.model.FetchMode.HTTP),
            { logs += it }, { _, _, _, _, _ -> }, null)
        val items = crawler.run(listOf("$base/serial/part-1.html", "$base/single.html", "$base/story/index.html"))
        println(logs.joinToString("\n"))

        assertEquals(3, items.size)
        // Chain: 3 parts, series title without "Part 1"
        assertEquals(3, items[0].parts.size)
        assertEquals("Serial", items[0].title)
        assertTrue(text(items[0]).contains("SER3 paragraph 6"))
        // Single page
        assertEquals(1, items[1].parts.size)
        assertEquals("Standalone Essay", items[1].title)
        // Hub: 3 chapters, chapter 2 merged across its 2 pages, no duplicates
        val story = items[2]
        assertEquals(listOf("Chapter 1: Arrival", "Chapter 2: Departure", "Chapter 3: Return"), story.parts.map { it.title })
        val st = text(story)
        assertTrue(st.contains("CH2B paragraph 3"))
        assertEquals(1, Regex("CH1 paragraph 1:").findAll(st).count())

        val all = items.joinToString(" ") { text(it) }
        for (junk in listOf("SIDEBAR_JUNK", "ADVERT_JUNK", "FOOTER_JUNK", "TRACKER_JUNK", "COMMENT_JUNK"))
            assertFalse("noise leaked: $junk", all.contains(junk))
        // Formatting survives
        assertTrue(items[1].parts[0].blocks.any { it.html.contains("<b>eiusmod</b>") && it.html.contains("<i>incididunt</i>") })
        assertTrue(items[1].parts[0].blocks.any { it.kind == app.linkbinder.model.Block.Kind.LI && it.marker == "•" })
    }

    private fun quick(max: Int = 300) = Crawler(CrawlSettings(delaySec = 0.0, retries = 1, timeoutSec = 10, maxPagesPerLink = max,
        fetchMode = app.linkbinder.model.FetchMode.HTTP), {}, { _, _, _, _, _ -> }, null)

    @Test
    fun checkForNewChaptersInAChainAndAnIndex() = runBlocking {
        // A chain built when only 2 parts were "out": update finds part 3 only.
        val old = quick(max = 2).run(listOf("$base/serial/part-1.html")).single()
        assertEquals(2, old.parts.size)
        val fresh = quick().update(old)
        assertEquals(listOf("$base/serial/part-3.html"), fresh.map { it.url })
        // An index built before chapter 3 existed: update returns just chapter 3.
        val full = quick().run(listOf("$base/story/index.html")).single()
        val before = full.copy(parts = full.parts.dropLast(1).toMutableList())
        val newParts = quick().update(before)
        assertEquals(listOf("Chapter 3: Return"), newParts.map { it.title })
        // Nothing new: nothing returned.
        assertTrue(quick().update(full).isEmpty())
    }

    @Test
    fun pauseGateRunsBeforePages() = runBlocking {
        var calls = 0
        Crawler(CrawlSettings(delaySec = 0.0, fetchMode = app.linkbinder.model.FetchMode.HTTP), {}, { _, _, _, _, _ -> }, null,
            pauseGate = { calls++ }).run(listOf("$base/serial/part-1.html"))
        assertEquals(3, calls)
    }

    @Test
    fun customSelectorsCssAndXPath() = runBlocking {
        val css = Crawler(CrawlSettings(delaySec = 0.0, fetchMode = app.linkbinder.model.FetchMode.HTTP, linkSelector = "ol.chapters a"),
            {}, { _, _, _, _, _ -> }, null).run(listOf("$base/story/index.html"))
        assertEquals(3, css[0].parts.size)
        val xp = Crawler(CrawlSettings(delaySec = 0.0, fetchMode = app.linkbinder.model.FetchMode.HTTP, contentSelector = "//article"),
            {}, { _, _, _, _, _ -> }, null).run(listOf("$base/single.html"))
        assertTrue(text(xp[0]).contains("ESSAY paragraph 1"))
    }

    @Test
    fun urlHelpers() {
        assertEquals("https://example.com/a", Urls.normalize("HTTPS://Example.com:443/a/#frag"))
        assertNotNull(Urls.coerceUserUrl("example.org/essay"))
        assertEquals(null, Urls.coerceUserUrl("not a url"))
        assertEquals(4, Detect.parseNum("Chapter IV: Storm"))
        assertEquals("My Story", Detect.stripPartSuffix("My Story - Part 2"))
        assertEquals(null, Detect.parseNum("978-0-7546-3404-1"))
        assertFalse(Urls.isLikelyPage("https://en.wikipedia.org/wiki/Special:BookSources/978-0"))
        assertTrue(Urls.isLikelyPage("https://en.wikipedia.org/wiki/Chilean_cruiser_Esmeralda_(1883)"))
        assertFalse(Urls.isLikelyPage("https://example.com/file.pdf"))
    }

    private fun crawler(s: CrawlSettings, logs: MutableList<String> = mutableListOf(),
                        confirm: (suspend (LinkWarning) -> FollowDecision)? = null) =
        Crawler(s.copy(delaySec = 0.0, retries = 0, timeoutSec = 10, fetchMode = app.linkbinder.model.FetchMode.HTTP), { logs += it },
            { _, _, _, _, _ -> }, null, confirm)

    @Test
    fun wikipediaStyleArticleIsNotMistakenForAChapterList() = runBlocking {
        val items = crawler(CrawlSettings()).run(listOf("$base/wiki/Cruiser"))
        assertEquals("ISBN reference links must not become parts", 1, items[0].parts.size)
        assertTrue(text(items[0]).contains("WIKI paragraph 14"))
    }

    @Test
    fun robotsTxtIsRespectedForDiscoveredPages() = runBlocking {
        val logs = mutableListOf<String>()
        val on = crawler(CrawlSettings(), logs).run(listOf("$base/rb/index.html"))
        assertEquals(listOf("Chapter 1: One", "Chapter 3: Three"), on[0].parts.map { it.title })
        assertTrue(logs.any { "robots.txt" in it })
        val off = crawler(CrawlSettings(respectRobots = false)).run(listOf("$base/rb/index.html"))
        assertEquals(3, off[0].parts.size)
    }

    @Test
    fun robotsRules() {
        val r = Robots.parse("User-agent: *\nDisallow: /private/\nAllow: /private/ok\nDisallow: /*.pdf$\n")
        assertFalse(r.allows("/private/x"))
        assertTrue(r.allows("/private/ok/page"))
        assertFalse(r.allows("/docs/a.pdf"))
        assertTrue(r.allows("/docs/a.pdf?x=1"))
        assertTrue(r.allows("/public"))
    }

    @Test
    fun followEveryLinkDepth1And2() = runBlocking {
        val d1 = crawler(CrawlSettings(followLinks = true, followDepth = 1)).run(listOf("$base/fl/root.html"))
        assertEquals(listOf("Follow Root", "Alpha", "Beta", "Gamma"), d1[0].parts.map { it.title })
        val d2 = crawler(CrawlSettings(followLinks = true, followDepth = 2)).run(listOf("$base/fl/root.html"))
        // depth-first, in reading order: Alpha, then the page Alpha links to, then Beta, Gamma
        assertEquals(listOf("Follow Root", "Alpha", "Alpha One", "Beta", "Gamma"), d2[0].parts.map { it.title })
        assertFalse("nav links must not be followed", text(d2[0]).contains("NAVONLY"))
    }

    @Test
    fun manyLinksTriggerTheWarningAndFirstNIsHonoured() = runBlocking {
        var asked: LinkWarning? = null
        val items = crawler(CrawlSettings(followLinks = true), confirm = { w -> asked = w; FollowDecision.FIRST_N })
            .run(listOf("$base/many/index.html"))
        assertNotNull("the user must be asked first", asked)
        assertEquals(60, asked!!.links)
        assertEquals(1 + Crawler.FIRST_N, items[0].parts.size)
        val only = crawler(CrawlSettings(followLinks = true), confirm = { FollowDecision.THIS_PAGE_ONLY })
            .run(listOf("$base/many/index.html"))
        assertEquals(1, only[0].parts.size)
    }

    @Test
    fun rateLimitedSiteIsFlaggedAndStoppedEarly() = runBlocking {
        val c = crawler(CrawlSettings())
        val items = c.run(listOf("$base/limited/index.html"))
        assertTrue("stopped before trying every chapter", items[0].parts.size < 5)
        assertTrue(c.warnings.any { "429" in it })
    }
}
