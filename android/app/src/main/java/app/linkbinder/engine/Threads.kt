package app.linkbinder.engine

import app.linkbinder.model.Block
import app.linkbinder.model.ItemResult
import app.linkbinder.model.Part
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Discussion threads keep who said what, when, and how replies nest (instead of a flat wall of paragraphs). */
object Threads {
    private const val MAX_COMMENTS = 600
    private val REDDIT_POST = Regex("^/r/[^/]+/comments/[a-z0-9]+", RegexOption.IGNORE_CASE)

    fun isRedditThread(url: String): Boolean {
        val host = Urls.hostKey(url)
        return (host == "reddit.com" || host.endsWith(".reddit.com")) && REDDIT_POST.containsMatchIn(Urls.pathQuery(url))
    }

    private fun postPath(url: String) = REDDIT_POST.find(Urls.pathQuery(url))!!.value.let { base ->
        // keep the slug if present: /r/x/comments/id/slug
        Urls.pathQuery(url).substringBefore('?').trimEnd('/').takeIf { it.startsWith(base) } ?: base
    }

    private fun date(epochSec: Double?): String = epochSec?.let {
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date((it * 1000).toLong())) + " UTC"
    } ?: ""

    /** Reddit markdown → our inline HTML (bold, italics, links, line breaks); good enough for reading. */
    fun markdown(md: String): List<String> = md.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .split(Regex("\\n\\s*\\n")).map { para ->
            var t = Extractor.esc(para.trim())
            t = t.replace(Regex("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)")) { "<a href=\"${it.groupValues[2]}\">${it.groupValues[1]}</a>" }
            t = t.replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>").replace(Regex("(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?!\\w)"), "<i>$1</i>")
            t = t.replace(Regex("^&gt;\\s?", RegexOption.MULTILINE), "").replace("\n", "<br>")
            t
        }.filter { Extractor.plain(it).isNotBlank() }

    suspend fun reddit(fetcher: Fetcher, url: String, log: (String) -> Unit): ItemResult {
        val path = postPath(url)
        return try {
            val json = fetcher.fetchText("https://www.reddit.com$path.json?raw_json=1&limit=500")
            fromJson(json, "https://www.reddit.com$path") ?: throw FetchException("Unexpected answer from Reddit")
        } catch (e: RateLimitedException) {
            throw e
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Reddit now answers scripts with a browser check; the phone's browser engine passes it.
            if (fetcher.canRender) {
                log("  · Reddit's JSON is blocked (${e.message}); reading the thread in the browser engine.")
                val page = fetcher.fetch("https://www.reddit.com$path/", forceRender = true)
                fromShreddit(page.doc.outerHtml(), "https://www.reddit.com$path/")?.let { return it }
            }
            log("  · Trying old.reddit.com…")
            val page = try { fetcher.fetch("https://old.reddit.com$path/?limit=500") } catch (e2: FetchException) { null }
            page?.let { fromOldReddit(it.doc.outerHtml(), "https://old.reddit.com$path/") }
                ?: throw FetchException("Reddit asks for a browser check. Set Fetching to Auto or Always render JavaScript, or " +
                    "use Verify in browser.", app.linkbinder.model.Diagnosis.BOT_CHECK)
        }
    }

    /** The current reddit.com page (web components: shreddit-post / shreddit-comment), as rendered in the browser. */
    fun fromShreddit(html: String, url: String): ItemResult? {
        val doc = Jsoup.parse(html, url)
        val post = doc.selectFirst("shreddit-post") ?: return null
        val title = post.attr("post-title").ifBlank { doc.selectFirst("h1")?.text() ?: return null }
        val blocks = mutableListOf<Block>()
        blocks += Block(Block.Kind.P, "<i>${Extractor.esc("u/${post.attr("author")} · r/${post.attr("subreddit-prefixed-name").removePrefix("r/")
            .ifBlank { url.substringAfter("/r/").substringBefore('/') }} · ${post.attr("created-timestamp").take(10)} · ${post.attr("score")} points")}</i>")
        (post.selectFirst("[slot=text-body]") ?: doc.selectFirst("[slot=text-body]"))?.select("p, li, pre, blockquote")?.forEach {
            blocks += Block(Block.Kind.P, Extractor.esc(it.text()))
        }
        val comments = doc.select("shreddit-comment").take(MAX_COMMENTS).mapNotNull { c ->
            val body = c.selectFirst("[slot=comment]")?.select("p, li, pre, blockquote")?.map { Extractor.esc(it.text()) }
                ?.filter { it.isNotBlank() }.orEmpty()
            if (body.isEmpty()) null
            else Block(Block.Kind.COMMENT, body.joinToString("<br><br>"), c.attr("depth").toIntOrNull() ?: 0,
                "u/${c.attr("author").ifBlank { "[deleted]" }} · ${c.selectFirst("time")?.attr("datetime")?.take(10) ?: ""}" +
                    (c.attr("score").takeIf { it.isNotBlank() }?.let { " · $it points" } ?: ""))
        }
        if (comments.isNotEmpty()) { blocks += Block(Block.Kind.H, "Comments (${comments.size})", 2); blocks += comments }
        return ItemResult(url, title, mutableListOf(Part(title, url, blocks)), kind = "Reddit thread · ${comments.size} comments")
    }

    fun fromJson(json: String, url: String): ItemResult? {
        val listings = MiniJson.list(MiniJson.parse(json))
        if (listings.size < 2) return null
        fun children(listing: Any?) = MiniJson.list(MiniJson.obj(MiniJson.obj(listing)?.get("data"))?.get("children"))
        val post = MiniJson.obj(MiniJson.obj(children(listings[0]).firstOrNull())?.get("data")) ?: return null
        val title = MiniJson.str(post["title"]).ifBlank { "Reddit thread" }
        val blocks = mutableListOf<Block>()
        blocks += Block(Block.Kind.P, "<i>${Extractor.esc("u/${MiniJson.str(post["author"])} · r/${MiniJson.str(post["subreddit"])} · " +
            date(post["created_utc"] as? Double) + " · ${MiniJson.str(post["score"])} points")}</i>")
        markdown(MiniJson.str(post["selftext"])).forEach { blocks += Block(Block.Kind.P, it) }
        val link = MiniJson.str(post["url"])
        if (link.isNotBlank() && "/comments/" !in link) blocks += Block(Block.Kind.P, "Link: <a href=\"${Extractor.esc(link)}\">${Extractor.esc(link)}</a>")

        val comments = mutableListOf<Block>()
        fun walk(list: List<Any?>, depth: Int) {
            for (c in list) {
                if (comments.size >= MAX_COMMENTS) return
                val cm = MiniJson.obj(c) ?: continue
                if (MiniJson.str(cm["kind"]) != "t1") continue
                val d = MiniJson.obj(cm["data"]) ?: continue
                val body = markdown(MiniJson.str(d["body"]))
                if (body.isNotEmpty()) comments += Block(Block.Kind.COMMENT, body.joinToString("<br><br>"), depth,
                    "u/${MiniJson.str(d["author"])} · ${date(d["created_utc"] as? Double)} · ${MiniJson.str(d["score"])} points")
                walk(children(d["replies"]), depth + 1)
            }
        }
        walk(children(listings[1]), 0)
        if (comments.isNotEmpty()) { blocks += Block(Block.Kind.H, "Comments (${comments.size})", 2); blocks += comments }
        return ItemResult(url, title, mutableListOf(Part(title, url, blocks)), kind = "Reddit thread · ${comments.size} comments")
    }

    fun fromOldReddit(html: String, url: String): ItemResult? {
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("a.title")?.text() ?: return null
        val blocks = mutableListOf<Block>()
        doc.selectFirst(".sitetable.linklisting .thing .usertext-body .md")?.let { md ->
            md.select("p, li, pre").forEach { blocks += Block(Block.Kind.P, Extractor.esc(it.text())) }
        }
        val comments = mutableListOf<Block>()
        fun walk(table: Element?, depth: Int) {
            table ?: return
            for (thing in table.children().filter { it.hasClass("thing") && it.hasClass("comment") }) {
                if (comments.size >= MAX_COMMENTS) return
                val entry = thing.selectFirst("> .entry") ?: continue
                val author = entry.selectFirst("a.author")?.text() ?: "[deleted]"
                val time = entry.selectFirst("time")?.attr("title") ?: ""
                val body = entry.selectFirst(".usertext-body .md")?.select("p, li, pre")?.map { Extractor.esc(it.text()) }.orEmpty()
                if (body.isNotEmpty()) comments += Block(Block.Kind.COMMENT, body.joinToString("<br><br>"), depth, "u/$author · $time")
                walk(thing.selectFirst("> .child > .sitetable"), depth + 1)
            }
        }
        walk(doc.selectFirst(".commentarea > .sitetable"), 0)
        if (comments.isNotEmpty()) { blocks += Block(Block.Kind.H, "Comments (${comments.size})", 2); blocks += comments }
        return ItemResult(url, title, mutableListOf(Part(title, url, blocks)), kind = "Reddit thread · ${comments.size} comments")
    }
}
