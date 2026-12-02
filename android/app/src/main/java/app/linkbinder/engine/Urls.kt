package app.linkbinder.engine

import java.net.URL

/** URL helpers: normalisation for loop detection, same-site checks, series similarity. */
object Urls {
    private val BAD_SCHEMES = Regex("^(javascript|mailto|tel|data|sms|ftp|file):", RegexOption.IGNORE_CASE)
    private val SEQ_HINT = Regex("\\d|part|chapter|chap|page|episode|section|lesson", RegexOption.IGNORE_CASE)
    private val NON_PAGE = Regex("\\.(pdf|jpe?g|png|gif|webp|svg|zip|rar|7z|gz|mp3|mp4|m4a|webm|avi|mov|epub|mobi|" +
        "docx?|xlsx?|pptx?|exe|apk|dmg|iso)$", RegexOption.IGNORE_CASE)
    private val NON_CONTENT_PATH = Regex("/(Special|Talk|User|User_talk|File|Help|Template|Category|Portal|Wikipedia):|" +
        "[?&](action|oldid|diff|printable|returnto)=|/w/index\\.php|/(login|signin|signup|register|cart|checkout)\\b",
        RegexOption.IGNORE_CASE)

    /** False for downloads, media and site-machinery pages (edit/history/login, wiki Special: pages…). */
    fun isLikelyPage(u: String): Boolean =
        !NON_PAGE.containsMatchIn(parse(u)?.path ?: "") && !NON_CONTENT_PATH.containsMatchIn(pathQuery(u))

    private fun parse(u: String): URL? = try { URL(u.trim()) } catch (e: Exception) { null }

    fun normalize(u: String): String {
        val url = parse(u) ?: return u.trim()
        val scheme = url.protocol.lowercase()
        val host = (url.host ?: "").lowercase()
        val port = when {
            url.port == -1 -> ""
            scheme == "http" && url.port == 80 -> ""
            scheme == "https" && url.port == 443 -> ""
            else -> ":${url.port}"
        }
        var path = url.path.ifEmpty { "/" }
        if (path.length > 1 && path.endsWith("/")) path = path.trimEnd('/').ifEmpty { "/" }
        val query = url.query?.let { "?$it" } ?: ""
        return "$scheme://$host$port$path$query"
    }

    fun hostKey(u: String): String {
        val h = (parse(u)?.host ?: "").lowercase()
        return if (h.startsWith("www.")) h.substring(4) else h
    }

    fun sameSite(a: String, b: String) = hostKey(a) == hostKey(b)

    fun absolutize(base: String, href: String?): String? {
        val h = href?.trim() ?: return null
        if (h.isEmpty() || h.startsWith("#") || BAD_SCHEMES.containsMatchIn(h)) return null
        val url = try { URL(URL(base), h) } catch (e: Exception) { return null }
        if (url.protocol.lowercase() !in setOf("http", "https")) return null
        return url.toString().substringBefore('#')
    }

    /** A line the user typed/pasted -> http(s) URL, or null. */
    fun coerceUserUrl(text: String): String? {
        var t = text.trim().trim('<', '>', '"', '\'')
        if (t.isEmpty()) return null
        if (!Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(t)) t = "https://$t"
        val url = parse(t) ?: return null
        if (url.protocol.lowercase() !in setOf("http", "https")) return null
        val host = url.host ?: return null
        if (host.isEmpty() || ('.' !in host && host != "localhost")) return null
        return t
    }

    /** "https://example.com:8080" for any URL on that site. */
    fun origin(u: String): String {
        val url = parse(u) ?: return u
        return "${url.protocol}://${url.host}${if (url.port != -1) ":${url.port}" else ""}"
    }

    private fun patterns(list: String): List<Regex> = list.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { p ->
        if ('*' in p) Regex(p.split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
        else Regex(Regex.escape(p), RegexOption.IGNORE_CASE)
    }

    /**
     * Crawl boundaries: a discovered link must match one of [only] (if any) and none of [skip]. Patterns are
     * comma-separated substrings, or globs where an asterisk matches anything (for example /docs/ followed by an asterisk).
     */
    fun passesFilters(u: String, only: String, skip: String): Boolean {
        if (only.isBlank() && skip.isBlank()) return true
        val target = pathQuery(u).ifEmpty { "/" }
        val full = u
        fun hit(r: Regex) = r.containsMatchIn(target) || r.containsMatchIn(full) ||
            (r.pattern.startsWith(".*") || r.pattern.endsWith(".*")) && r.matches(target)
        val o = patterns(only)
        if (o.isNotEmpty() && o.none(::hit)) return false
        return patterns(skip).none(::hit)
    }

    // ------------------------------------------------------------ pasted text -> links
    private val SCHEME_URL = Regex("https?://[^\\s<>\"'`\\[\\]{}|\\\\^]+", RegexOption.IGNORE_CASE)
    private val BARE_DOMAIN = Regex("^(?:www\\.)?[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*" +
        "\\.[a-z]{2,24}(?::\\d+)?(?:/\\S*)?$", RegexOption.IGNORE_CASE)
    private val WWW_LINK = Regex("(?<![\\w/.@:-])www\\.[^\\s<>\"'`\\[\\]{}|\\\\^]+", RegexOption.IGNORE_CASE)
    private val TRACKING = Regex("^(utm_[a-z_]+|fbclid|gclid|dclid|msclkid|igshid|mc_cid|mc_eid|_hsenc|_hsmi|yclid)$",
        RegexOption.IGNORE_CASE)

    /** Removes tracking parameters (utm_*, fbclid, gclid…) and keeps everything else as it was. */
    fun stripTracking(u: String): String {
        val q = u.indexOf('?')
        if (q < 0) return u
        val hash = u.indexOf('#', q).let { if (it < 0) u.length else it }
        val kept = u.substring(q + 1, hash).split('&').filter { p ->
            p.isNotEmpty() && !TRACKING.matches(p.substringBefore('='))
        }
        return u.substring(0, q) + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + u.substring(hash)
    }

    /** Trailing punctuation from prose/markdown, and an unbalanced closing bracket, are not part of a link. */
    private fun trimUrl(raw: String): String {
        var u = raw.replace("&amp;", "&").replace("&#38;", "&").replace("&#x26;", "&")
        while (u.isNotEmpty()) {
            val last = u.last()
            u = when {
                last in ".,;:!?'\"*_>»”’" -> u.dropLast(1)
                last == ')' && u.count { it == '(' } < u.count { it == ')' } -> u.dropLast(1)
                else -> break
            }
        }
        return u
    }

    /**
     * Every http(s) link found in pasted text, messages, e-mails, markdown or HTML, in order, without duplicates and
     * tracking parameters. Links glued together ("a.com/x,https://b.com") are split. A line that is just a bare
     * domain ("example.com/page") counts as a link too; bare words inside prose don't.
     */
    fun extractLinks(text: String): List<String> {
        val prepared = text
            .replace(Regex("(?i)href\\s*=\\s*([\"'])(.*?)\\1")) { " ${it.groupValues[2]} " }
            // "a.com/x,https://b.com": split glued links (but not archive.org-style ".../web/2020/https://...").
            .replace(Regex("(?i)(?<=[,;)])(?=https?://)"), " ")
        val found = mutableListOf<String>()
        for (line in prepared.lines()) {
            val trimmed = line.trim().trimStart('-', '*', '•', '>', ' ').trimEnd()
            if (!SCHEME_URL.containsMatchIn(trimmed)) {
                // A line holding only a bare domain or "www." link.
                val token = trimUrl(trimmed.trim('<', '>', '"', '\''))
                if (token.isNotEmpty() && ' ' !in token && BARE_DOMAIN.matches(token)) { coerceUserUrl(token)?.let { found += it }; continue }
            }
            // http(s) links, and "www.example.com/page" inside prose (bare words without www. don't count), in order.
            val hits = SCHEME_URL.findAll(trimmed).map { it.range.first to trimUrl(it.value) } +
                WWW_LINK.findAll(trimmed).mapNotNull { m ->
                    trimUrl(m.value).takeIf { BARE_DOMAIN.matches(it) }?.let(::coerceUserUrl)?.let { m.range.first to it }
                }
            for ((_, u) in hits.sortedBy { it.first }) {
                val url = parse(u) ?: continue
                if (url.host.isNullOrEmpty() || ('.' !in url.host && url.host != "localhost")) continue
                found += u
            }
        }
        val seen = HashSet<String>()
        return found.map(::stripTracking).filter { seen.add(normalize(it)) }
    }

    fun pathQuery(u: String): String {
        val url = parse(u) ?: return u
        return url.path + (url.query?.let { "?$it" } ?: "")
    }

    fun pathTemplate(u: String): String = pathQuery(u).replace(Regex("\\d+"), "{n}")

    private fun dirAndLeaf(u: String): Pair<String, String> {
        val path = (parse(u)?.path ?: "").trimEnd('/')
        val i = path.lastIndexOf('/')
        return if (i < 0) "" to path else path.substring(0, i) to path.substring(i + 1)
    }

    /** True when [candidate] plausibly continues [current] (same series or article). */
    fun strictlySimilar(candidate: String, current: String): Boolean {
        if (!sameSite(candidate, current)) return false
        val a = parse(candidate) ?: return false
        val b = parse(current) ?: return false
        if (a.path.trimEnd('/') == b.path.trimEnd('/')) return true
        if (pathTemplate(candidate) == pathTemplate(current)) return true
        val (d1, leaf1) = dirAndLeaf(candidate)
        val (d2, _) = dirAndLeaf(current)
        return d1 == d2 && SEQ_HINT.containsMatchIn(leaf1)
    }

    fun looselySimilar(candidate: String, current: String): Boolean {
        if (strictlySimilar(candidate, current)) return true
        if (!sameSite(candidate, current)) return false
        return dirAndLeaf(candidate).first == dirAndLeaf(current).first ||
            SEQ_HINT.containsMatchIn(parse(candidate)?.path ?: "")
    }
}
