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
        )

        /** Minimal HTTP/1.0 server on plain sockets (com.sun.net.httpserver isn't on Android's classpath). */
        private fun serve(socket: Socket) {
            socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return@use
            while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val body = SITE[path]
            val out = s.getOutputStream()
            if (body == null) {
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
        val crawler = Crawler(CrawlSettings(delaySec = 0.0, retries = 1, timeoutSec = 10, renderJs = false),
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

    @Test
    fun customSelectorsCssAndXPath() = runBlocking {
        val css = Crawler(CrawlSettings(delaySec = 0.0, renderJs = false, linkSelector = "ol.chapters a"),
            {}, { _, _, _, _, _ -> }, null).run(listOf("$base/story/index.html"))
        assertEquals(3, css[0].parts.size)
        val xp = Crawler(CrawlSettings(delaySec = 0.0, renderJs = false, contentSelector = "//article"),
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
    }
}
