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
