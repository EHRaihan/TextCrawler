package app.linkbinder.engine

import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.FetchMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

open class FetchException(message: String, val diagnosis: Diagnosis = Diagnosis.OTHER) : Exception(message)

/** The site kept answering HTTP 429 "Too Many Requests" even after slowing down. */
class RateLimitedException(val host: String) :
    FetchException("$host is refusing requests (HTTP 429 Too Many Requests)", Diagnosis.RATE_LIMITED)

/** Pages imported from files are served from this made-up host, so links between them resolve like web links. */
const val LOCAL_HOST = "local.linkbinder"

class Page(val url: String, val finalUrl: String, val doc: Document, val rendered: Boolean)

/** The browser engine couldn't load a page: a network error ([status] 0) or an HTTP error status on the page itself. */
class RenderException(message: String, val status: Int, val html: String) : java.io.IOException(message)

/** Renders a page with a JavaScript-capable engine; returns (finalUrl, html). */
fun interface Renderer {
    suspend fun render(url: String, timeoutMs: Long): Pair<String, String>
}

class Fetcher(
    private val s: CrawlSettings,
    private val log: (String) -> Unit,
    private val renderer: Renderer?,
    /** Cookies for a URL (from pages the user verified in the in-app browser), or null. */
    private val cookies: ((String) -> String?)? = null,
    /** HTML of an imported file served at https://local.linkbinder/..., or null. */
    private val local: ((String) -> String?)? = null,
) {
    /** When each site was last asked for a page: the delay applies per site, so other sites don't wait. */
    private val lastRequest = HashMap<String, Long>()
    val canRender: Boolean get() = renderer != null && s.renderJs
    /** Sites that only work in the browser engine (bot checks, JavaScript shells): later pages go straight there. */
    private val renderHosts = HashSet<String>()
    /** Sites where the browser engine was challenged but plain requests work: later pages skip the engine. */
    private val plainHosts = HashSet<String>()

    /** Extra per-site delay (ms) added after a site answers HTTP 429 "Too Many Requests". */
    private val slowDown = HashMap<String, Long>()
    private val robotsCache = HashMap<String, Robots>()

    private class Resp(val code: Int, val body: ByteArray, val finalUrl: String, val contentType: String,
                       val charset: String?, val retryAfter: Double?)

    private suspend fun politeWait(url: String) {
        val host = Urls.hostKey(url)
        val last = lastRequest[host]
        if (last != null) {
            val jitter = if (s.delaySec > 0) Random.nextDouble(0.0, 0.25 * s.delaySec) else 0.0
            val extra = slowDown[host] ?: 0L
            val wait = last + ((s.delaySec + jitter) * 1000).toLong() + extra - System.currentTimeMillis()
            if (wait > 0) delay(wait)
        }
        lastRequest[host] = System.currentTimeMillis()
    }

    /** After a page loads fine, a site that slowed us down gets a little faster again (but never below its delay). */
    private fun noteOk(url: String) {
        val host = Urls.hostKey(url)
        val cur = slowDown[host] ?: return
        val next = cur * 3 / 4
        if (next < 1_000L) slowDown.remove(host) else slowDown[host] = next
    }

    private fun noteRateLimited(url: String, retryAfterSec: Double? = null) {
        val host = Urls.hostKey(url)
        val next = maxOf(((slowDown[host] ?: 0L) * 2).coerceIn(5_000L, 60_000L), ((retryAfterSec ?: 0.0) * 1000).toLong().coerceAtMost(120_000L))
        if (next != slowDown[host]) {
            slowDown[host] = next
            log("  ! $host is limiting requests (HTTP 429) — slowing down to ${(next / 1000) + s.delaySec.toLong()}s between pages.")
        }
    }

    /** robots.txt check for pages the crawler discovers (the links you add yourself are always fetched). */
    suspend fun allowedByRobots(url: String): Boolean {
        if (!s.respectRobots || Urls.hostKey(url) == LOCAL_HOST) return true
        val u = try { URL(url) } catch (e: Exception) { return true }
        val origin = "${u.protocol}://${u.host}${if (u.port != -1) ":${u.port}" else ""}"
        val rules = robotsCache[origin] ?: withContext(Dispatchers.IO) {
            try {
                val r = httpGet("$origin/robots.txt")
                if (r.code == 200 && r.body.isNotEmpty()) Robots.parse(String(r.body, Charsets.UTF_8)) else Robots.ALLOW_ALL
            } catch (e: Exception) {
                Robots.ALLOW_ALL
            }
        }.also { robotsCache[origin] = it }
        return rules.allows(Urls.pathQuery(url).ifEmpty { "/" })
    }

    /** Raw text of any URL (sitemaps, feeds, JSON), or throws. Doesn't count towards the page delay twice. */
    suspend fun fetchText(url: String): String {
        politeWait(url)
        val r = withContext(Dispatchers.IO) { httpGet(url) }
        if (r.code == 429) { noteRateLimited(url); throw RateLimitedException(Urls.hostKey(url)) }
        if (r.code >= 400) throw FetchException("HTTP ${r.code} for $url", diagnose(r.code, String(r.body, Charsets.UTF_8)))
        return String(r.body, r.charset?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8)
    }

    /**
     * The access procedure every page goes through (docs/access-procedure.md):
     *  1. plain request (per-site pacing, Retry-After, retries for transient errors only);
     *  2. if that hits a bot check, block, login wall or JavaScript shell: the browser engine, and keep using it
     *     for that site; a page that's only a JavaScript shell is rendered too;
     *  3. a content-warning / age-gate page is passed by following its own "Yes, continue" link;
     *  4. if it still fails, the error lists every step tried and what to do next.
     */
    suspend fun fetch(url: String, forceRender: Boolean = false, depth: Int = 0): Page {
        currentCoroutineContext().ensureActive()
        if (Urls.hostKey(url) == LOCAL_HOST) {
            val html = local?.invoke(url) ?: throw FetchException("Imported file not found: $url", Diagnosis.NOT_FOUND)
            return Page(url, url, Jsoup.parse(html, url), false)
        }
        val host = Urls.hostKey(url)
        val trail = mutableListOf<String>()
        fun fail(last: FetchException): Nothing {
            if (last is RateLimitedException) throw last
            throw FetchException("${last.diagnosis.label}. Tried: ${trail.joinToString(" → ")}. ${nextStep(last.diagnosis)}".trim(),
                last.diagnosis)
        }
        val renderFirst = (forceRender || s.fetchMode == FetchMode.JS || host in renderHosts) && canRender && host !in plainHosts
        var page: Page? = null
        if (!renderFirst) {
            try {
                page = static(url)
                trail += "plain request ok"
            } catch (e: FetchException) {
                trail += "plain request: ${e.diagnosis.label.lowercase()}"
                if (!(s.fetchMode == FetchMode.AUTO && canRender && e.diagnosis in ESCALATE)) fail(e)
                log("  · ${e.diagnosis.label}; trying the browser engine…")
            }
        }
        if (page == null) {
            page = try {
                checked(render(url), url).also { trail += "browser engine ok" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FetchException) {
                trail += "browser engine: ${e.diagnosis.label.lowercase()}"
                // JavaScript was on from the start: a check aimed at browsers may not apply to a plain request.
                if (!renderFirst || e.diagnosis !in setOf(Diagnosis.BOT_CHECK, Diagnosis.BLOCKED)) fail(e)
                try {
                    static(url).also {
                        trail += "plain request ok"; plainHosts += host
                        log("  · The browser engine was challenged; the plain request worked (used for the rest of $host).")
                    }
                } catch (e2: FetchException) {
                    trail += "plain request: ${e2.diagnosis.label.lowercase()}"
                    fail(e)
                }
            }
            if (!renderFirst && renderHosts.add(host)) log("  · $host works in the browser engine; using it for the rest of its pages.")
        } else if (canRender && looksJsDependent(page.doc)) {
            log("  · Page needs JavaScript; rendering it on this device…")
            try {
                page = render(page.finalUrl).let { Page(url, it.finalUrl, it.doc, true) }.also {
                    if (!looksJsDependent(it.doc) && renderHosts.add(host)) log("  · Using the browser engine for the rest of $host.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("  ! Rendering failed (${e.message}); keeping the plain HTML.")
            }
        }
        return if (depth == 0) passInterstitial(page!!) else page!!
    }

    /** Content warnings and age gates ("This work could have adult content… Yes, Continue"): follow their own link once. */
    private suspend fun passInterstitial(p: Page): Page {
        val body = p.doc.body() ?: return p
        val text = body.text()
        if (text.length > 4000 || !GATE.containsMatchIn(text)) return p
        val a = p.doc.select("a[href]").firstOrNull { PROCEED.matches(it.text().trim().trimEnd('.', '!', '»', '›').trim()) } ?: return p
        val next = Urls.absolutize(p.finalUrl, a.attr("href")) ?: return p
        if (!Urls.sameSite(next, p.finalUrl) || Urls.normalize(next) == Urls.normalize(p.finalUrl)) return p
        log("  · Content-warning page; following its “${a.text().trim()}” link.")
        return try { fetch(next, depth = 1).let { Page(p.url, it.finalUrl, it.doc, it.rendered) } } catch (e: FetchException) { p }
    }

    /** A rendered page that still shows a bot check means the user has to pass it in the in-app browser. */
    private fun checked(p: Page, url: String): Page {
        if (isBotCheck(p.doc.outerHtml()) && (p.doc.body()?.text()?.length ?: 0) < 2000)
            throw FetchException("Bot check / CAPTCHA at $url (use Verify in browser)", Diagnosis.BOT_CHECK)
        return p
    }

    private suspend fun static(url: String): Page {
        val attempts = maxOf(1, s.retries + 1)
        var last: Exception? = null
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            politeWait(url)
            try {
                val r = withContext(Dispatchers.IO) { httpGet(url) }
                // Bot checks and "enable JavaScript" walls never pass by retrying: say so at once.
                if (r.code in setOf(403, 429, 503) || r.code >= 520) {
                    val head = String(r.body, 0, minOf(r.body.size, 200_000), Charsets.UTF_8)
                    if (isBotCheck(head)) throw FetchException("Bot check / CAPTCHA (HTTP ${r.code}) at $url", Diagnosis.BOT_CHECK)
                    if (r.code != 429 && JS_SHELL.containsMatchIn(head)) throw FetchException("Needs JavaScript (HTTP ${r.code}) at $url", Diagnosis.NEEDS_JS)
                }
                if (r.code == 429) {
                    noteRateLimited(url, r.retryAfter)
                    // The site says how long to wait: wait that long once (up to 3 min) rather than hammering it.
                    if ((r.retryAfter ?: 0.0) > MAX_RETRY_AFTER)
                        throw FetchException("${Urls.hostKey(url)} asks to wait ${(r.retryAfter!! / 60).toInt()} min (HTTP 429). Try again later.",
                            Diagnosis.RATE_LIMITED)
                }
                if (r.code in RETRY_STATUS && attempt < attempts) {
                    val wait = r.retryAfter ?: if (r.code == 429) 10.0 * attempt else min(2.0.pow(attempt), 30.0)
                    log("  · HTTP ${r.code}; waiting ${wait.toInt()}s before retry $attempt/${attempts - 1}")
                    delay((wait * 1000).toLong())
                    continue
                }
                if (r.code == 429) throw RateLimitedException(Urls.hostKey(url))
                if (r.code >= 400) {
                    val d = diagnose(r.code, String(r.body, Charsets.UTF_8))
                    throw FetchException("${d.label} (HTTP ${r.code}) at $url", d)
                }
                val ct = r.contentType.lowercase()
                if (ct.isNotEmpty() && listOf("html", "xml", "text/plain").none { it in ct })
                    throw FetchException("Unsupported content type '$ct' at $url")
                val doc = Jsoup.parse(ByteArrayInputStream(r.body), r.charset, r.finalUrl)
                if (isBotCheck(r.body.take(200_000).toByteArray().toString(Charsets.UTF_8)) && (doc.body()?.text()?.length ?: 0) < 2000)
                    throw FetchException("Bot check / CAPTCHA at $url", Diagnosis.BOT_CHECK)
                noteOk(url)
                return Page(url, r.finalUrl, doc, false)
            } catch (e: IOException) {
                last = e
                if (attempt < attempts) {
                    val wait = min(2.0.pow(attempt), 30.0)
                    log("  · Network error (${e.javaClass.simpleName}); retry $attempt/${attempts - 1} in ${wait.toInt()}s")
                    delay((wait * 1000).toLong())
                }
            }
        }
        throw FetchException("Network problem after $attempts attempt(s): ${last?.message}", Diagnosis.NETWORK)
    }

    private fun httpGet(start: String): Resp {
        var url = start
        repeat(10) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = s.timeoutSec * 1000
                readTimeout = s.timeoutSec * 1000
                setRequestProperty("User-Agent", userAgentFor(url))
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("DNT", "1")
                cookies?.invoke(url)?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399 && code != 304) {
                    val loc = conn.getHeaderField("Location") ?: throw FetchException("Redirect without a location")
                    url = URL(URL(url), loc).toString()
                    return@repeat
                }
                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                val body = stream?.use { readCapped(it) } ?: ByteArray(0)
                val ct = conn.contentType ?: ""
                val charset = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1)
                val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toDoubleOrNull()
                return Resp(code, body, url, ct, charset, retryAfter)
            } finally {
                conn.disconnect()
            }
        }
        throw FetchException("Too many redirects for $start")
    }

    private fun readCapped(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < MAX_BYTES) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private suspend fun render(url: String): Page {
        val r = renderer ?: throw FetchException("No renderer available")
        val attempts = maxOf(1, s.retries + 1)
        val timeoutMs = s.timeoutSec * 1000L
        var last: Exception? = null
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            politeWait(url)
            try {
                val (finalUrl, html) = withTimeout(maxOf(10_000L, timeoutMs) + 20_000L) { r.render(url, timeoutMs) }
                if (html.isNotBlank()) return Page(url, finalUrl, Jsoup.parse(html, finalUrl), true)
                last = FetchException("empty page")
            } catch (e: TimeoutCancellationException) {
                last = FetchException("timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RenderException) {
                last = e
                // The page answered with an error (403, 404, bot check…): retrying won't change it.
                if (e.status >= 400 && e.status != 429 && e.status < 500 || isBotCheck(e.html))
                    throw FetchException("${diagnose(e.status, e.html).label} (HTTP ${e.status}) in the browser engine", diagnose(e.status, e.html))
            } catch (e: Exception) {
                last = e
            }
            if (attempt < attempts) {
                log("  · Render failed (${last?.message}); retry $attempt/${attempts - 1}")
                delay(min(2.0.pow(attempt), 30.0).toLong() * 1000)
            }
        }
        val l = last
        if (l is RenderException) {
            val d = if (l.status == 0) Diagnosis.NETWORK else diagnose(l.status, l.html)
            throw FetchException("${l.message}", d)
        }
        throw FetchException("Could not render $url: ${last?.message}", Diagnosis.NEEDS_JS)
    }

    /** Wikimedia asks automated clients to say who they are (and rate-limits ones that pose as browsers). */
    fun userAgentFor(url: String): String = if (isWikimedia(url)) HONEST_UA else s.userAgent

    companion object {
        private val ESCALATE = setOf(Diagnosis.BOT_CHECK, Diagnosis.BLOCKED, Diagnosis.LOGIN, Diagnosis.NEEDS_JS)
        private val GATE = Regex("adult content|mature content|explicit content|content warning|age verification|" +
            "(are you|you must be|confirm (that )?you are) (over |at least )?(18|21)|over 18|18\\+ only|not safe for work|nsfw warning",
            RegexOption.IGNORE_CASE)
        val PROCEED = Regex("^(yes,? ?(continue|proceed|i am( over)? 18.*|i'm( over)? 18.*)|proceed( to .{1,30})?|continue( to .{1,30})?|" +
            "i agree|agree( and continue)?|enter( (the )?site)?|i am (over |at least )?18.*|i'm (over |at least )?18.*|" +
            "view (the )?(adult |mature )?(content|work|story)|show (the )?(work|story|content)|i understand.{0,40})$", RegexOption.IGNORE_CASE)

        /** What the user can do about a failure, shown after the steps tried. */
        fun nextStep(d: Diagnosis): String = when (d) {
            Diagnosis.BOT_CHECK, Diagnosis.BLOCKED -> "Next: tap Verify in browser."
            Diagnosis.LOGIN -> "Next: tap Sign in in browser."
            Diagnosis.RATE_LIMITED -> "Next: wait a while, or raise the delay between requests."
            Diagnosis.NEEDS_JS, Diagnosis.EMPTY -> "Next: Retry with JS."
            Diagnosis.NOT_FOUND -> "Check the link."
            Diagnosis.NETWORK -> "Next: check the connection, then Retry."
            Diagnosis.OTHER -> ""
        }

        const val HONEST_UA = "LinkBinder/3.0 (Android offline reading app; https://github.com/EHRaihan/TextCrawler)"
        private const val MAX_RETRY_AFTER = 180.0
        private val WIKIMEDIA = Regex("(^|\\.)(wikipedia|wikimedia|wiktionary|wikibooks|wikiquote|wikisource|wikiversity|" +
            "wikivoyage|wikinews|wikidata|mediawiki|wikifunctions)\\.org$")

        fun isWikimedia(url: String) = WIKIMEDIA.containsMatchIn(Urls.hostKey(url))

        private val RETRY_STATUS = setOf(408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 524)
        private const val MAX_BYTES = 25 * 1024 * 1024
        private val SHELL_IDS = "#root, #app, #__next, #__nuxt, #svelte, #main-app"

        private val BOT_MARKERS = Regex("cf-chl|challenge-platform|just a moment\\.\\.\\.|attention required!? \\| cloudflare|" +
            "verify you are (a )?human|are you a robot|g-recaptcha|h-captcha|hcaptcha\\.com|px-captcha|" +
            "ddos-guard|checking your browser|you may be a robot|bot servers are currently overloaded|__cfwaitingroom|" +
            "cf-waiting-room|unusual traffic from your (computer|network)", RegexOption.IGNORE_CASE)
        val JS_SHELL = Regex("(enable|turn on) javascript|javascript is (disabled|required)|requires javascript|" +
            "you need to enable javascript", RegexOption.IGNORE_CASE)
        private val LOGIN_MARKERS = Regex("type=[\"']?password|log ?in to continue|sign ?in to continue|subscribe to (continue|read)",
            RegexOption.IGNORE_CASE)

        fun isBotCheck(html: String): Boolean = BOT_MARKERS.containsMatchIn(html.take(200_000))

        /** Why a site answered with an error. */
        fun diagnose(code: Int, body: String): Diagnosis = when {
            // AO3 & co. answer suspected robots with 429 + a bot page: that's a check to pass, not a rate limit.
            isBotCheck(body) -> Diagnosis.BOT_CHECK
            code == 429 -> Diagnosis.RATE_LIMITED
            code == 401 || code == 402 -> Diagnosis.LOGIN
            code == 403 && LOGIN_MARKERS.containsMatchIn(body.take(200_000)) -> Diagnosis.LOGIN
            code == 403 || code == 503 -> if (JS_SHELL.containsMatchIn(body)) Diagnosis.NEEDS_JS else Diagnosis.BLOCKED
            code == 404 || code == 410 -> Diagnosis.NOT_FOUND
            else -> Diagnosis.OTHER
        }

        fun looksJsDependent(doc: Document): Boolean {
            val textLen = doc.body()?.text()?.length ?: 0
            if (textLen < 900 && doc.select("noscript").any { JS_SHELL.containsMatchIn(it.text() + it.html()) }) return true
            if (textLen >= 600) return false
            val scripts = doc.select("script").size
            val shell = doc.selectFirst(SHELL_IDS) != null
            return shell || scripts >= 3 || textLen < 150
        }
    }
}
