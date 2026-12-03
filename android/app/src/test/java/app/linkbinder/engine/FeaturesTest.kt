package app.linkbinder.engine

import app.linkbinder.export.EpubExporter
import app.linkbinder.export.ExportMeta
import app.linkbinder.export.MarkdownExporter
import app.linkbinder.model.Block
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.ExtractMode
import app.linkbinder.model.ItemResult
import app.linkbinder.model.Part
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class FeaturesTest {
    private val filler = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore. "

    // ------------------------------------------------------------ JSON
    @Test fun miniJson() {
        val v = MiniJson.obj(MiniJson.parse("""{"a": [1, 2.5, "x\"y", true, null], "b": {"c": "é"}}"""))!!
        assertEquals(listOf(1.0, 2.5, "x\"y", true, null), v["a"])
        assertEquals("é", MiniJson.obj(v["b"])!!["c"])
        assertNull(MiniJson.parse("{broken"))
    }

    // ------------------------------------------------------------ recipes
    private val recipePage = """<html><head><title>Best Pancakes | Food Blog</title>
        <script type="application/ld+json">{"@context":"https://schema.org","@graph":[{"@type":"WebPage","name":"x"},
        {"@type":"Recipe","name":"Fluffy Pancakes","prepTime":"PT10M","cookTime":"PT1H15M","recipeYield":["4","4 servings"],
         "recipeIngredient":["1 ½ cups flour","2 eggs","1/2 cup milk","Pinch of salt"],
         "recipeInstructions":[{"@type":"HowToSection","name":"Batter","itemListElement":[{"@type":"HowToStep","text":"Mix it."}]},
           {"@type":"HowToStep","text":"Fry it."}],
         "nutrition":{"@type":"NutritionInformation","calories":"250 kcal"}}]}</script></head>
        <body><article><p>${filler.repeat(20)} My grandmother's story…</p></article></body></html>"""

    @Test fun recipeCardFromJsonLd() {
        val r = Structured.recipe(Jsoup.parse(recipePage, "https://blog.example/pancakes"))
        assertNotNull(r)
        assertEquals("Fluffy Pancakes", r!!.title)
        val text = r.blocks.joinToString("\n") { "${it.kind}|${it.marker}|${Extractor.plain(it.html)}" }
        assertTrue(text, "Prep 10 min" in text && "Cook 1 h 15 min" in text && "Makes 4 servings" in text)
        assertTrue(text, "LI|☐|1 ½ cups flour" in text)
        assertTrue(text, "H||Batter" in text && "LI|1.|Mix it." in text && "LI|2.|Fry it." in text)
        assertTrue(text, "Calories: 250 kcal" in text)
        assertFalse(text, "grandmother" in text)
    }

    @Test fun recipeScaling() {
        assertEquals("3 cups flour", Structured.scaleIngredient("1 ½ cups flour", 2.0))
        assertEquals("¼ cup milk", Structured.scaleIngredient("1/2 cup milk", 0.5))
        assertEquals("6 eggs", Structured.scaleIngredient("2 eggs", 3.0))
        assertEquals("Pinch of salt", Structured.scaleIngredient("Pinch of salt", 2.0))
        assertEquals("4–6 apples", Structured.scaleIngredient("2-3 apples", 2.0))
        val r = Structured.recipe(Jsoup.parse(recipePage), 2.0)!!
        assertTrue(r.blocks.any { Extractor.plain(it.html) == "3 cups flour" })
    }

    @Test fun faqAndHowTo() {
        val faq = Jsoup.parse("""<script type="application/ld+json">{"@type":"FAQPage","mainEntity":[
            {"@type":"Question","name":"What is it?","acceptedAnswer":{"@type":"Answer","text":"<p>A thing.</p>"}},
            {"@type":"Question","name":"Why?","acceptedAnswer":{"@type":"Answer","text":"Because."}}]}</script>""")
        val f = Structured.faq(faq)!!
        assertEquals(listOf("What is it?", "A thing.", "Why?", "Because."), f.blocks.map { Extractor.plain(it.html) })
        val how = Jsoup.parse("""<script type="application/ld+json">{"@type":"HowTo","name":"Fix a tap","totalTime":"PT30M",
            "tool":[{"@type":"HowToTool","name":"Wrench"}],"step":[{"@type":"HowToStep","text":"Close the valve."},
            {"@type":"HowToStep","text":"Open the tap."}]}</script>""")
        val h = Structured.howTo(how)!!
        assertTrue(h.blocks.any { Extractor.plain(it.html) == "Wrench" })
        assertTrue(h.blocks.any { it.marker == "2." && Extractor.plain(it.html) == "Open the tap." })
    }

    @Test fun byline() {
        val d = Jsoup.parse("""<script type="application/ld+json">{"@type":"NewsArticle","author":[{"@type":"Person","name":"Jane Doe"}],
            "datePublished":"2024-03-01T10:00:00Z"}</script>""")
        assertEquals("By Jane Doe · 2024-03-01", Structured.byline(d))
    }

    // ------------------------------------------------------------ extract modes & page fixes
    private val docPage = """<html><body><article><h1>Guide</h1>
        <h2>Install</h2><p>$filler To install, run the installer.</p><pre><code>npm install thing
  --save</code></pre>
        <h2>Config</h2><p><b>Key point:</b> $filler config lives in a file.</p><ul><li>First tip</li><li>Second tip</li></ul>
        <h2>History</h2><p>$filler ${filler}Long story about the project.</p>
        <figure><img data-src="/img/diagram.png" src="data:image/gif;base64,AAA" width="600" height="400" alt="Diagram">
        <figcaption>How it works</figcaption></figure>
        <img src="/icons/logo.png" alt="logo">
        <div style="position: fixed; top:0">COOKIE BANNER accept</div>
        <div class="author-note">AUTHOR NOTE please vote</div>
        </article></body></html>"""

    @Test fun codeOnlyMode() {
        val d = Jsoup.parse(docPage, "https://docs.example/guide")
        val b = Extractor.extract(d, opts = ExtractOptions(mode = ExtractMode.CODE)).blocks
        assertEquals(listOf(Block.Kind.H, Block.Kind.PRE), b.map { it.kind })
        assertEquals("Install", Extractor.plain(b[0].html))
        assertTrue(Extractor.plain(b[1].html).contains("  --save"))   // indentation kept
    }

    @Test fun outlineAndKeywordModes() {
        val d = Jsoup.parse(docPage, "https://docs.example/guide")
        val outline = Extractor.extract(d, opts = ExtractOptions(mode = ExtractMode.OUTLINE)).blocks
        assertTrue(outline.all { it.kind in setOf(Block.Kind.H, Block.Kind.LI, Block.Kind.P) })
        assertTrue(outline.any { it.html.startsWith("<b>Key point") })
        assertFalse(outline.any { "Long story" in it.html })
        val kw = Extractor.extract(d, opts = ExtractOptions(mode = ExtractMode.KEYWORDS, keywords = listOf("config"))).blocks
        assertEquals("Config", Extractor.plain(kw.first().html))
        assertFalse(kw.any { "installer" in it.html })
    }

    @Test fun imagesLazyLoadCaptionsAndCleanup() {
        val d = Jsoup.parse(docPage, "https://docs.example/guide")
        val b = Extractor.extract(d, opts = ExtractOptions(images = true, excludeSelector = ".author-note")).blocks
        val img = b.filter { it.kind == Block.Kind.IMG }
        assertEquals(listOf("https://docs.example/img/diagram.png"), img.map { it.html })   // lazy src used, logo skipped
        val i = b.indexOf(img[0])
        assertEquals(Block.Kind.CAPTION, b[i + 1].kind)
        val all = b.joinToString(" ") { it.html }
        assertFalse(all, "COOKIE BANNER" in all)
        assertFalse(all, "AUTHOR NOTE" in all)
        // Without images, none come through.
        assertTrue(Extractor.extract(d).blocks.none { it.kind == Block.Kind.IMG })
    }

    // ------------------------------------------------------------ filters, diagnostics
    @Test fun urlFilters() {
        assertTrue(Urls.passesFilters("https://s.com/docs/a", "/docs/*", ""))
        assertFalse(Urls.passesFilters("https://s.com/blog/a", "/docs/*", ""))
        assertFalse(Urls.passesFilters("https://s.com/docs/tag/x", "/docs/", "*/tag/*"))
        assertTrue(Urls.passesFilters("https://s.com/x", "", ""))
        assertFalse(Urls.passesFilters("https://s.com/author/me", "", "/author/, /tag/"))
    }

    @Test fun diagnostics() {
        assertEquals(Diagnosis.BOT_CHECK, Fetcher.diagnose(403, "<title>Just a moment...</title><div id=cf-chl-widget>"))
        assertEquals(Diagnosis.LOGIN, Fetcher.diagnose(401, ""))
        assertEquals(Diagnosis.LOGIN, Fetcher.diagnose(403, "<form><input type=\"password\"></form>"))
        assertEquals(Diagnosis.NEEDS_JS, Fetcher.diagnose(403, "<noscript>Please enable JavaScript</noscript>"))
        assertEquals(Diagnosis.NOT_FOUND, Fetcher.diagnose(404, "missing"))
        assertEquals(Diagnosis.RATE_LIMITED, Fetcher.diagnose(429, ""))
        assertTrue(Fetcher.looksJsDependent(Jsoup.parse("<body><noscript>You need to enable JavaScript to run this app.</noscript><div id=root></div></body>")))
    }

    // ------------------------------------------------------------ discovery parsers
    @Test fun feedAndSitemapParsing() {
        val disc = Discover(Fetcher(app.linkbinder.model.CrawlSettings(), {}, null))
        val rss = disc.parseFeed("""<rss><channel><item><title>One</title><link>https://b.com/1</link></item>
            <item><title>Two</title><guid>https://b.com/2</guid></item></channel></rss>""")
        assertEquals(listOf("https://b.com/1" to "One", "https://b.com/2" to "Two"), rss)
        val atom = disc.parseFeed("""<feed xmlns="http://www.w3.org/2005/Atom"><entry><title>A</title>
            <link rel="alternate" href="https://b.com/a"/></entry></feed>""")
        assertEquals(listOf("https://b.com/a" to "A"), atom)
        val (children, pages) = disc.parseSitemap("""<sitemapindex><sitemap><loc>https://b.com/s1.xml</loc></sitemap></sitemapindex>""")
        assertEquals(listOf("https://b.com/s1.xml"), children); assertTrue(pages.isEmpty())
        val (_, p2) = disc.parseSitemap("""<urlset><url><loc>https://b.com/docs/x</loc></url><url><loc>https://b.com/y</loc></url></urlset>""")
        assertEquals(listOf("https://b.com/docs/x", "https://b.com/y"), p2.map { it.first })
    }

    // ------------------------------------------------------------ Reddit
    @Test fun redditThreadKeepsNesting() {
        assertTrue(Threads.isRedditThread("https://www.reddit.com/r/kotlin/comments/abc123/some_title/"))
        assertFalse(Threads.isRedditThread("https://www.reddit.com/r/kotlin/"))
        val json = """[{"data":{"children":[{"kind":"t3","data":{"title":"Why Kotlin?","author":"op","subreddit":"kotlin",
            "created_utc":1700000000.0,"score":42,"selftext":"I **really** wonder.\n\nSecond para."}}]}},
            {"data":{"children":[{"kind":"t1","data":{"author":"alice","body":"Top reply","created_utc":1700000100.0,"score":5,
              "replies":{"data":{"children":[{"kind":"t1","data":{"author":"bob","body":"Nested [link](https://x.com)","created_utc":1700000200.0,
              "score":1,"replies":""}}]}}}},{"kind":"more","data":{}}]}}]"""
        val item = Threads.fromJson(json, "https://www.reddit.com/r/kotlin/comments/abc123")!!
        assertEquals("Why Kotlin?", item.title)
        val blocks = item.parts[0].blocks
        assertTrue(blocks.any { it.html == "I <b>really</b> wonder." })
        val comments = blocks.filter { it.kind == Block.Kind.COMMENT }
        assertEquals(listOf(0, 1), comments.map { it.level })
        assertTrue(comments[0].marker.startsWith("u/alice · "))
        assertTrue(comments[1].html.contains("<a href=\"https://x.com\">link</a>"))
    }

    // ------------------------------------------------------------ exports
    private val items = listOf(
        ItemResult("https://site.com/a", "Chapter A", mutableListOf(Part("Chapter A", "https://site.com/a", mutableListOf(
            Block(Block.Kind.P, "Hello <b>bold</b> &amp; <a href=\"https://site.com/b\">to B</a>."),
            Block(Block.Kind.H, "Sub", 2), Block(Block.Kind.LI, "one", marker = "•"), Block(Block.Kind.LI, "1 cup", marker = "☐"),
            Block(Block.Kind.PRE, "x &lt; 1\n  y"), Block(Block.Kind.IMG, "https://site.com/i.jpg", marker = "pic"),
        )))),
        ItemResult("https://site.com/b", "Chapter B", mutableListOf(
            Part("Part 1", "https://site.com/b", mutableListOf(Block(Block.Kind.P, "Bee."))),
            Part("Part 2", "https://site.com/b?p=2", mutableListOf(Block(Block.Kind.COMMENT, "hi", 1, "u/x · now"))),
        )),
    )

    @Test fun markdownExport() {
        val md = MarkdownExporter.single(items, ExportMeta("My Book"))
        assertTrue(md, md.startsWith("---\ntitle: \"My Book\""))
        assertTrue(md, "Hello **bold** & [to B](https://site.com/b)." in md)
        assertTrue(md, "- [ ] 1 cup" in md && "```\nx < 1\n  y\n```" in md)
        assertTrue(md, "### Part 1" in md && ">> **u/x · now**" in md)
        val split = MarkdownExporter.perItem(items, ExportMeta("My Book"))
        assertEquals(listOf("01-chapter-a.md", "02-chapter-b.md"), split.map { it.first })
        assertTrue(split[0].second.contains("source_url: https://site.com/a"))
    }

    @Test fun epubExportIsValidZip() {
        val img = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val bytes = EpubExporter.bytes(items, ExportMeta("My Book", "Me"), mapOf("https://site.com/i.jpg" to img))
        java.io.File("build/sample-rich.epub").writeBytes(EpubExporter.bytes(items + ItemResult("https://site.com/c", "Box & list",
            mutableListOf(Part("Box", "https://site.com/c", mutableListOf(Block(Block.Kind.BOX, "<b>Prep</b> 10 min &nbsp;·&nbsp; x", marker = "At a glance"),
                Block(Block.Kind.LI, "2 eggs", marker = "☐"), Block(Block.Kind.LI, "Mix", marker = "1."), Block(Block.Kind.QUOTE, "q"),
                Block(Block.Kind.HR), Block(Block.Kind.CAPTION, "cap"))))), ExportMeta("Rich & <Book>", "Me", captureDate = true)))
        val names = mutableListOf<String>()
        val texts = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) { val e = z.nextEntry ?: break; names += e.name; texts[e.name] = z.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("mimetype", names.first())
        assertEquals("application/epub+zip", texts["mimetype"])
        assertTrue(names.containsAll(listOf("META-INF/container.xml", "OEBPS/content.opf", "OEBPS/nav.xhtml",
            "OEBPS/chap_1.xhtml", "OEBPS/chap_2.xhtml", "OEBPS/images/img_001.jpg")))
        val c1 = texts["OEBPS/chap_1.xhtml"]!!
        // A link to another chapter of the book becomes an internal link.
        assertTrue(c1, "<a href=\"chap_2.xhtml\">to B</a>" in c1)
        assertTrue(c1, "<img src=\"images/img_001.jpg\"" in c1)
        // Well-formed XML (parse strictly).
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(c1.toByteArray()))
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(texts["OEBPS/content.opf"]!!.toByteArray()))
    }

    // ------------------------------------------------------------ fixes found by the live suite
    @Test fun titlesSkipPermalinksAndSectionHeadings() {
        val wiki = Jsoup.parse("""<html><head><title>Ant - Wikipedia</title></head><body><h1 id="firstHeading">Ant</h1>
            <div id="mw-content-text"><p>${filler.repeat(5)}</p><h2>Etymology</h2><p>${filler.repeat(5)}</p></div></body></html>""",
            "https://en.wikipedia.org/wiki/Ant")
        assertEquals("Ant", Extractor.extract(wiki).title)
        val sphinx = Jsoup.parse("""<html><head><title>3. An Introduction — Python docs</title></head><body><div class="body">
            <h1>3. An Introduction<a class="headerlink" href="#x">¶</a></h1><p>${filler.repeat(4)}</p>
            <h2>3.1. Numbers<a class="headerlink" href="#y">¶</a></h2><p>${filler.repeat(4)}</p></div></body></html>""")
        val ex = Extractor.extract(sphinx)
        assertEquals("3. An Introduction", ex.title)
        assertTrue(ex.blocks.any { it.kind == Block.Kind.H && Extractor.plain(it.html) == "3.1. Numbers" })
    }

    @Test fun plainDecodesEntities() {
        assertEquals("can't · 5 > 3 é", Extractor.plain("can&#039;t&nbsp;·&nbsp;5 &gt; 3 &#xE9;"))
    }

    @Test fun recipeYieldAndMessyIngredients() {
        val d = Jsoup.parse("""<script type="application/ld+json">{"@type":"Recipe","name":"Stir fry","recipeYield":"Makes 12",
            "description":"Can&#039;t beat it","recipeIngredient":["180 g chicken (, thinly sliced)","1 tsp soda ((optional))"],
            "recipeInstructions":"Cook."}</script>""")
        val r = Structured.recipe(d)!!
        val text = r.blocks.joinToString("|") { Extractor.plain(it.html) }
        assertTrue(text, "Makes 12" in text && "Makes Makes" !in text)
        assertTrue(text, "Can't beat it" in text)
        assertTrue(text, "180 g chicken (thinly sliced)" in text && "1 tsp soda (optional)" in text)
    }

    @Test fun wwwLinksInProseKeepOrder() = assertEquals(
        listOf("https://a.com/1", "https://www.gutenberg.org/ebooks/1342", "https://b.com/2"),
        Urls.extractLinks("first https://a.com/1 then www.gutenberg.org/ebooks/1342, last https://b.com/2"),
    )

    @Test fun tocPageIsAnIndex() {
        val links = (1..12).joinToString("") { "<li><a href='/t/s$it.html'>$it. Section title number $it here</a><ul>" +
            "<li><a href='/t/s$it.html#a'>$it.1. Sub</a></li><li><a href='/t/s$it.html#b'>$it.2. Another sub</a></li></ul></li>" }
        val d = Jsoup.parse("<html><body><div class='body'><h1>Tutorial</h1><p>Short intro.</p><ul>$links</ul></div></body></html>",
            "https://docs.example/t/index.html")
        assertTrue(Detect.linkShare(d) > 0.5)
        assertNotNull(Detect.detectHub(d))
    }

    @Test fun discoverTitles() {
        val disc = Discover(Fetcher(app.linkbinder.model.CrawlSettings(), {}, null))
        assertEquals("Basic syntax", disc.titleFromUrl("https://k.org/docs/basic-syntax.html"))
        assertEquals("My post", disc.titleFromUrl("https://b.com/2024/05/my-post/"))
    }

    @Test fun shredditPage() {
        val html = """<html><body><shreddit-post post-title="Big question" author="op" subreddit-prefixed-name="r/AskX"
            created-timestamp="2024-05-01T10:00:00.000Z" score="99"><div slot="text-body"><p>Body text.</p></div></shreddit-post>
            <shreddit-comment author="ann" depth="0" score="5"><time datetime="2024-05-01T11:00:00Z"></time>
              <div slot="comment"><p>Answer one.</p></div>
              <shreddit-comment author="ben" depth="1"><div slot="comment"><p>Reply.</p></div></shreddit-comment>
            </shreddit-comment></body></html>"""
        val item = Threads.fromShreddit(html, "https://www.reddit.com/r/AskX/comments/abc/")!!
        assertEquals("Big question", item.title)
        val c = item.parts[0].blocks.filter { it.kind == Block.Kind.COMMENT }
        assertEquals(listOf("Answer one.", "Reply."), c.map { Extractor.plain(it.html) })
        assertEquals(listOf(0, 1), c.map { it.level })
        assertTrue(c[0].marker.startsWith("u/ann · 2024-05-01"))
    }

    @Test fun imageOnlyLinksUseAltText() {
        val d = Jsoup.parse("""<html><body><main><p>${filler.repeat(3)}</p><a href="/b/x_1/index.html"><img alt="A Light in the Attic"></a>
            <a href="/b/y_2/index.html">Tipping</a></main></body></html>""", "https://s.com/")
        assertEquals("A Light in the Attic", Detect.contentLinks(d).first().second)
        val disc = Discover(Fetcher(app.linkbinder.model.CrawlSettings(), {}, null))
        assertEquals("A light in the attic", disc.titleFromUrl("https://s.com/catalogue/a-light-in-the-attic_1000/index.html"))
    }

    @Test fun selfHealingSelector() {
        val text = filler.repeat(8)
        val before = Jsoup.parse("<html><body><div class='sidebar'>Popular posts and links</div>" +
            "<div class='entry-content' role='main'><p>$text OLD</p></div></body></html>", "https://s.com/a")
        val first = Extractor.extract(before, opts = ExtractOptions(contentSelector = ".entry-content"))
        assertTrue(first.fingerprint.startsWith("div||entry-content|body|main|"))
        // Redesign: the class got a suffix and the selector no longer matches.
        val after = Jsoup.parse("<html><body><nav>Home About Contact</nav><div class='sidebar'>${filler.repeat(3)} SIDEBAR</div>" +
            "<div class='entry-content-wrap' role='main'><p>$text NEW</p></div></body></html>", "https://s.com/b")
        val healed = Extractor.extract(after, opts = ExtractOptions(contentSelector = ".entry-content", fingerprint = first.fingerprint))
        assertTrue(healed.healed)
        val all = healed.blocks.joinToString(" ") { it.html }
        assertTrue("NEW" in all && "SIDEBAR" !in all)
        // Without a fingerprint, automatic detection is used and nothing is "healed".
        assertFalse(Extractor.extract(after, opts = ExtractOptions(contentSelector = ".entry-content")).healed)
    }

    @Test fun footnoteMarkersRemoved() {
        val d = Jsoup.parse("<html><body><article><p>${filler.repeat(4)} Bees pollinate.<sup class=reference><a href='#c4'>[4]</a></sup>" +
            "<sup>[citation needed]</sup> E = mc<sup>2</sup></p><h2>History<span class=mw-editsection>[edit]</span></h2>" +
            "<p>${filler.repeat(3)}</p></article></body></html>")
        val all = Extractor.extract(d).blocks.joinToString(" ") { Extractor.plain(it.html) }
        assertFalse(all, "[4]" in all || "citation needed" in all || "[edit]" in all)
        assertTrue(all, "mc2" in all)
    }

    // ------------------------------------------------------------ rate limits & site shortcuts
    @Test fun honestUserAgentForWikimediaOnly() {
        val f = Fetcher(app.linkbinder.model.CrawlSettings(), {}, null)
        assertEquals(Fetcher.HONEST_UA, f.userAgentFor("https://en.wikipedia.org/wiki/Ant"))
        assertEquals(Fetcher.HONEST_UA, f.userAgentFor("https://upload.wikimedia.org/x.jpg"))
        assertEquals(Fetcher.HONEST_UA, f.userAgentFor("https://fr.wiktionary.org/wiki/x"))
        assertEquals(app.linkbinder.model.DEFAULT_USER_AGENT, f.userAgentFor("https://notwikipedia.org.example.com/"))
        assertEquals(app.linkbinder.model.DEFAULT_USER_AGENT, f.userAgentFor("https://archiveofourown.org/works/1"))
    }

    @Test fun ao3BotQueueIsABotCheck() {
        assertEquals(Diagnosis.BOT_CHECK, Fetcher.diagnose(429, "The bot servers are currently overloaded, please try again later. " +
            "You are seeing this page because our systems think you may be a robot."))
        assertEquals(Diagnosis.RATE_LIMITED, Fetcher.diagnose(429, "Retry later"))
    }

    @Test fun cloudflare503IsABotCheckNotARetry() {
        assertEquals(Diagnosis.BOT_CHECK, Fetcher.diagnose(503, "<title>Just a moment...</title><script src='/cdn-cgi/challenge-platform/h/b'></script>"))
    }

    // ------------------------------------------------------------ threads (platforms)
    private fun seAnswer(score: Int, accepted: Boolean, text: String, comments: Int) =
        """<div class="answer${if (accepted) " accepted-answer" else ""}" data-score="$score"><div class="js-post-body"><p>$text ${filler}</p>
           <pre><code>code_$text()</code></pre></div><div class="post-signature"><div class="user-details"><a>user_$text</a></div></div>
           <div class="comments"><ul>${(1..comments).joinToString("") { "<li class='comment'><span class='comment-copy'>c$it on $text</span> <a class='comment-user'>cu$it</a></li>" }}</ul></div></div>"""

    @Test fun stackExchangeKeepsTopAnswersAndFewComments() {
        val html = """<html><head><title>How to x? - Stack Overflow</title></head><body><div id="question-header"><h1>How to x?</h1></div>
            <div id="question" class="question" data-questionid="1"><div class="js-vote-count">12</div><div class="js-post-body"><p>QBODY $filler</p></div>
            <div class="post-signature owner"><div class="user-details"><a>asker</a></div></div>
            <div class="comments"><ul><li class="comment"><span class="comment-copy">qc1</span><a class="comment-user">u1</a></li></ul></div>
            <a class="js-show-link">Show 7 more comments</a></div>
            <div id="answers">${seAnswer(3, false, "low", 1)}${seAnswer(50, false, "top", 6)}${seAnswer(1, true, "acc", 0)}${seAnswer(9, false, "mid", 0)}</div>
            </body></html>"""
        val ex = Forums.read(Jsoup.parse(html, "https://stackoverflow.com/q/1"), Forums.Limits(answers = 2, comments = 3)) { el ->
            Extractor.extract(Jsoup.parse("<div class=x>${el.html()}</div>"), opts = ExtractOptions(contentSelector = ".x")).blocks }!!
        assertEquals("How to x?", ex.title)
        val t = ex.blocks.joinToString(" ¦ ") { "${it.kind}|${it.marker}|${Extractor.plain(it.html)}" }
        // Accepted first, then highest score; only 2 answers kept.
        val accIdx = t.indexOf("✓ Accepted answer · by user_acc"); val topIdx = t.indexOf("Answer · by user_top · 50 votes")
        assertTrue(t, accIdx in 0 until topIdx)
        assertFalse(t, "user_low" in t || "user_mid" in t)
        assertTrue(t, "Answers (top 2 of 4)" in t && "2 more answer(s) not included" in t)
        assertTrue(t, "PRE||code_top()" in t)                                   // code kept
        assertTrue(t, "7 more comments not included" in t)                        // question: 1 shown + 7 hidden on the page
        assertTrue(t, "COMMENT|cu3|c3 on top" in t && "c4 on top" !in t && "3 more comments not included" in t)
    }

    @Test fun xenForoPostsWithTrimmedQuotes() {
        val long = "word ".repeat(100)
        val html = """<html><body><h1 class="p-title-value">Thread title</h1>
            <article class="message message--post" data-author="alice"><time class="u-dt" datetime="2024-01-02T10:00:00"></time>
              <div class="message-body"><div class="bbWrapper">First post. $filler</div></div></article>
            <article class="message message--post" data-author="bob"><div class="message-body"><div class="bbWrapper">
              <blockquote class="bbCodeBlock bbCodeBlock--quote" data-quote="alice"><div class="bbCodeBlock-title">alice said:</div>$long</blockquote>
              Reply text. $filler</div></div></article></body></html>"""
        val ex = Forums.read(Jsoup.parse(html, "https://forum.example/threads/1"), Forums.Limits()) { el ->
            Extractor.extract(Jsoup.parse("<div class=x>${el.html()}</div>"), opts = ExtractOptions(contentSelector = ".x")).blocks }!!
        assertEquals("Thread title", ex.title)
        val metas = ex.blocks.filter { it.kind == Block.Kind.COMMENT }.map { it.marker }
        assertEquals(listOf("alice · 2024-01-02", "bob"), metas)
        val quote = ex.blocks.first { it.kind == Block.Kind.QUOTE }
        assertTrue(Extractor.plain(quote.html).startsWith("alice: word") && Extractor.plain(quote.html).length < 260)
    }

    @Test fun notAThread() = assertNull(Forums.read(Jsoup.parse("<html><body><p>hi</p></body></html>"), Forums.Limits()) { emptyList() })

    // ------------------------------------------------------------ access procedure steps
    @Test fun wholeTextLinks() {
        fun link(label: String) = Detect.wholeTextLink(Jsoup.parse("<a href='/w/1?view_full_work=true'>$label</a><a href='/x'>Other</a>",
            "https://s.com/w/1/chapters/1"))
        assertEquals("https://s.com/w/1?view_full_work=true", link("Entire Work"))
        assertEquals("https://s.com/w/1?view_full_work=true", link("View all chapters"))
        assertEquals("https://s.com/w/1?view_full_work=true", link("Printer-friendly version"))
        assertNull(link("Entire collection of the archive and much more text here"))
        assertNull(link("Next chapter"))
    }

    @Test fun proceedLabels() {
        for (ok in listOf("Yes, Continue", "Proceed", "I am over 18", "I agree", "Enter site", "View adult content", "Continue to story"))
            assertTrue(ok, Fetcher.PROCEED.matches(ok))
        for (no in listOf("Cancel", "No", "Go back", "Log in"))
            assertFalse(no, Fetcher.PROCEED.matches(no))
    }

    @Test fun nextStepsAreGiven() {
        assertTrue(Fetcher.nextStep(Diagnosis.BOT_CHECK).contains("Verify in browser"))
        assertTrue(Fetcher.nextStep(Diagnosis.EMPTY).contains("Retry with JS"))
    }
}
