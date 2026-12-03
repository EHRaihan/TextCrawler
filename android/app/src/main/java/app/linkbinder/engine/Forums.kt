package app.linkbinder.engine

import app.linkbinder.model.Block
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Discussion threads by platform (not by site): every Stack Exchange site (Stack Overflow, Super User, Ask Ubuntu…)
 * and forums running XenForo, phpBB or Discourse. A thread keeps who wrote what and when, code and links; Q&A keeps
 * the question, the accepted answer and the top-voted answers, and only the first few comments under each post
 * ("12 more comments not included"), because comment chains can go on forever. Forum quotes of earlier posts are
 * shortened. Multi-page forum threads are followed by the normal "next page" detection.
 */
/** Blocks of one post body (code, lists, links kept), using the user's extract settings. */
typealias PostBody = (Element) -> List<Block>

object Forums {
    data class Limits(val answers: Int = 5, val comments: Int = 3)

    private fun esc(t: String) = Extractor.esc(t.replace(Regex("\\s+"), " ").trim())

    /** The thread as blocks, or null when the page isn't a thread on a known platform. */
    fun read(doc: Document, limits: Limits, body: PostBody): Extracted? = when {
        doc.selectFirst("#question[data-questionid], div.question[data-questionid]") != null -> stackExchange(doc, limits, body)
        doc.selectFirst("article.message--post .bbWrapper") != null -> xenForo(doc, body)
        doc.selectFirst("div.post .postbody .content") != null -> phpBB(doc, body)
        isDiscourse(doc) -> discourse(doc, body)
        else -> null
    }

    // ------------------------------------------------------------ Stack Exchange
    private fun comments(post: Element, limits: Limits, out: MutableList<Block>) {
        if (limits.comments == 0) return
        val all = post.select(".comments .comment, .js-comments-list .comment")
        val shown = if (limits.comments < 0) all else all.take(limits.comments)
        for (c in shown) {
            val text = c.selectFirst(".comment-copy")?.html()?.let { Extractor.esc(Extractor.plain(it)) } ?: continue
            val who = c.selectFirst(".comment-user")?.text()?.trim().orEmpty()
            val date = c.selectFirst(".comment-date span[title]")?.attr("title")?.take(10).orEmpty()
            out += Block(Block.Kind.COMMENT, text, 1, listOf(who, date).filter { it.isNotEmpty() }.joinToString(" · "))
        }
        // "Show 12 more comments" on the page, plus any we left out ourselves.
        val more = Regex("(\\d+)\\s+more\\s+comment").find(post.select(".js-show-link, .comments-link").text())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val hidden = more + (all.size - shown.size)
        if (hidden > 0) out += Block(Block.Kind.P, "<i>$hidden more comment${if (hidden == 1) "" else "s"} not included</i>")
    }

    private fun stackExchange(doc: Document, limits: Limits, body: PostBody): Extracted {
        val title = doc.selectFirst("#question-header h1, h1[itemprop=name]")?.text()?.trim().orEmpty().ifEmpty { Extractor.title(doc) }
        val q = doc.selectFirst("#question, div.question")!!
        val blocks = mutableListOf<Block>()
        val asker = q.select(".post-signature.owner .user-details a, .post-signature .user-details a").lastOrNull()?.text().orEmpty()
        val qScore = q.selectFirst(".js-vote-count, [itemprop=upvoteCount]")?.text()?.trim().orEmpty()
        blocks += Block(Block.Kind.P, "<i>${esc(listOf(if (asker.isNotEmpty()) "Asked by $asker" else "Question",
            if (qScore.isNotEmpty()) "$qScore votes" else "").filter { it.isNotEmpty() }.joinToString(" · "))}</i>")
        q.selectFirst(".js-post-body, .s-prose, .post-text")?.let { blocks += body(it) }
        comments(q, limits, blocks)

        val answers = doc.select("#answers .answer, div.answer").map { a ->
            val accepted = a.hasClass("accepted-answer") || a.attr("itemprop") == "acceptedAnswer" || a.selectFirst(".js-accepted-answer-indicator:not(.d-none)") != null
            val score = a.attr("data-score").toIntOrNull() ?: a.selectFirst(".js-vote-count")?.text()?.trim()?.toIntOrNull() ?: 0
            Triple(a, accepted, score)
        }.sortedWith(compareByDescending<Triple<Element, Boolean, Int>> { it.second }.thenByDescending { it.third })
        val kept = if (limits.answers <= 0) answers else answers.take(limits.answers)
        if (answers.isNotEmpty()) blocks += Block(Block.Kind.H,
            if (kept.size < answers.size) "Answers (top ${kept.size} of ${answers.size})" else "Answers (${answers.size})", 2)
        for ((a, accepted, score) in kept) {
            val who = a.select(".post-signature .user-details a").lastOrNull()?.text().orEmpty()
            val head = listOf(if (accepted) "✓ Accepted answer" else "Answer", if (who.isNotEmpty()) "by $who" else "",
                "$score vote${if (score == 1 || score == -1) "" else "s"}").filter { it.isNotEmpty() }.joinToString(" · ")
            blocks += Block(Block.Kind.H, esc(head), 3)
            a.selectFirst(".js-post-body, .s-prose, .post-text")?.let { blocks += body(it) }
            comments(a, limits, blocks)
        }
        if (kept.size < answers.size) blocks += Block(Block.Kind.P, "<i>${answers.size - kept.size} more answer(s) not included</i>")
        return Extracted(title, blocks)
    }

    // ------------------------------------------------------------ forums
    /** Long quotes of earlier posts become one short line, so threads don't repeat themselves. */
    private fun trimQuotes(post: Element) {
        for (q in post.select("blockquote, .bbCodeBlock--quote, .quotecontent").toList()) {
            if (q.parents().any { it.tagName() == "blockquote" }) { q.remove(); continue }
            val who = q.attr("data-quote").ifEmpty { q.selectFirst(".bbCodeBlock-title, cite")?.text()?.removeSuffix(" said:")?.trim().orEmpty() }
            q.select(".bbCodeBlock-title, cite").remove()
            val text = q.text().trim()
            val short = if (text.length > 220) text.take(220).substringBeforeLast(' ') + "…" else text
            q.html("").appendElement("p").text((if (who.isNotEmpty()) "$who: " else "") + short)
            q.tagName("blockquote")
        }
    }

    private fun posts(doc: Document, items: List<Triple<String, String, Element>>, body: PostBody): Extracted {
        val blocks = mutableListOf<Block>()
        for ((who, date, el) in items) {
            val copy = el.clone()
            trimQuotes(copy)
            val b = body(copy)
            if (b.isEmpty()) continue
            blocks += Block(Block.Kind.COMMENT, "", 0, listOf(who.ifEmpty { "Anonymous" }, date).filter { it.isNotEmpty() }.joinToString(" · "))
            blocks += b
        }
        val title = doc.selectFirst("h1.p-title-value, h2.topic-title, h1 .fancy-title, h1")?.text()?.trim().orEmpty().ifEmpty { Extractor.title(doc) }
        return Extracted(title, blocks)
    }

    private fun xenForo(doc: Document, body: PostBody) = posts(doc, doc.select("article.message--post").mapNotNull { m ->
        val content = m.selectFirst(".message-body .bbWrapper") ?: return@mapNotNull null
        Triple(m.attr("data-author"), m.selectFirst("time.u-dt")?.attr("datetime")?.take(10).orEmpty(), content)
    }, body)

    private fun phpBB(doc: Document, body: PostBody) = posts(doc, doc.select("div.post").mapNotNull { p ->
        val content = p.selectFirst(".postbody .content") ?: return@mapNotNull null
        val who = p.selectFirst(".author .username, .author .username-coloured, .postprofile .username")?.text().orEmpty()
        val date = p.selectFirst(".author time")?.attr("datetime")?.take(10)
            ?: p.selectFirst(".author")?.ownText()?.trim()?.removePrefix("»")?.trim().orEmpty()
        Triple(who, date, content)
    }, body)

    private fun isDiscourse(doc: Document) =
        doc.selectFirst("meta[name=generator][content^=Discourse]") != null &&
            (doc.selectFirst("div.crawler-post, article[data-post-id] .cooked") != null)

    private fun discourse(doc: Document, body: PostBody): Extracted {
        val crawler = doc.select("div.crawler-post")
        val items = if (crawler.isNotEmpty()) crawler.mapNotNull { p ->
            val content = p.selectFirst("[itemprop=text], .post") ?: return@mapNotNull null
            Triple(p.selectFirst("[itemprop=author] [itemprop=name], .creator [itemprop=name]")?.text().orEmpty(),
                p.selectFirst("time[datetime]")?.attr("datetime")?.take(10).orEmpty(), content)
        } else doc.select("article[data-post-id]").mapNotNull { a ->
            val content = a.selectFirst(".cooked") ?: return@mapNotNull null
            Triple(a.selectFirst(".names .username, .names .first")?.text().orEmpty(),
                a.selectFirst(".post-date [data-time], .relative-date")?.attr("title")?.take(16).orEmpty(), content)
        }
        return posts(doc, items, body)
    }
}
