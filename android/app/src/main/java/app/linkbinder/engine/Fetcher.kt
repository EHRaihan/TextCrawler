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
    private var lastRequest = 0L
    val canRender: Boolean get() = renderer != null && s.renderJs

    /** Extra per-site delay (ms) added after a site answers HTTP 429 "Too Many Requests". */
    private val slowDown = HashMap<String, Long>()
    private val robotsCache = HashMap<String, Robots>()

    private class Resp(val code: Int, val body: ByteArray, val finalUrl: String, val contentType: String,
                       val charset: String?, val retryAfter: Double?)

    private suspend fun politeWait(url: String) {
        if (lastRequest != 0L) {
            val jitter = if (s.delaySec > 0) Random.nextDouble(0.0, 0.25 * s.delaySec) else 0.0
            val extra = slowDown[Urls.hostKey(url)] ?: 0L
            val wait = lastRequest + ((s.delaySec + jitter) * 1000).toLong() + extra - System.currentTimeMillis()
            if (wait > 0) delay(wait)
        }
        lastRequest = System.currentTimeMillis()
    }

    private fun noteRateLimited(url: String) {
        val host = Urls.hostKey(url)
        val next = ((slowDown[host] ?: 0L) * 2).coerceIn(5_000L, 60_000L)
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

    suspend fun fetch(url: String, forceRender: Boolean = false): Page {
        currentCoroutineContext().ensureActive()
        if (Urls.hostKey(url) == LOCAL_HOST) {
            val html = local?.invoke(url) ?: throw FetchException("Imported file not found: $url", Diagnosis.NOT_FOUND)
            return Page(url, url, Jsoup.parse(html, url), false)
        }
        if ((forceRender || s.fetchMode == FetchMode.JS) && canRender) return render(url)
        val page = try {
            static(url)
        } catch (e: FetchException) {
            // Auto mode: blocked or "enable JavaScript" answers often work in a real browser engine.
            if (s.fetchMode == FetchMode.AUTO && canRender && e.diagnosis in setOf(Diagnosis.BOT_CHECK, Diagnosis.BLOCKED, Diagnosis.LOGIN, Diagnosis.NEEDS_JS)) {
                log("  · ${e.diagnosis.label}; trying the browser engine…")
                val p = render(url)
                if (isBotCheck(p.doc.outerHtml())) throw FetchException("Bot check / CAPTCHA at $url", Diagnosis.BOT_CHECK)
                return p
            }
            throw e
        }
        if (canRender && looksJsDependent(page.doc)) {
            log("  · Page needs JavaScript; rendering it on this device…")
            try {
                return render(page.finalUrl).let { Page(url, it.finalUrl, it.doc, true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("  ! Rendering failed (${e.message}); keeping the plain HTML.")
            }
        }
        return page
    }

    private suspend fun static(url: String): Page {
        val attempts = maxOf(1, s.retries + 1)
        var last: Exception? = null
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            politeWait(url)
            try {
                val r = withContext(Dispatchers.IO) { httpGet(url) }
                if (r.code == 429) noteRateLimited(url)
                if (r.code in RETRY_STATUS && attempt < attempts) {
                    val wait = r.retryAfter ?: min(2.0.pow(attempt), 30.0)
                    log("  · HTTP ${r.code}; retry $attempt/${attempts - 1} in ${wait.toInt()}s")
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
                setRequestProperty("User-Agent", s.userAgent)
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
                val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toDoubleOrNull()?.coerceAtMost(120.0)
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
            } catch (e: Exception) {
                last = e
            }
            if (attempt < attempts) {
                log("  · Render failed (${last?.message}); retry $attempt/${attempts - 1}")
                delay(min(2.0.pow(attempt), 30.0).toLong() * 1000)
            }
        }
        throw FetchException("Could not render $url: ${last?.message}", Diagnosis.NEEDS_JS)
    }

    companion object {
        private val RETRY_STATUS = setOf(408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 524)
        private const val MAX_BYTES = 25 * 1024 * 1024
        private val SHELL_IDS = "#root, #app, #__next, #__nuxt, #svelte, #main-app"

        private val BOT_MARKERS = Regex("cf-chl|challenge-platform|just a moment\\.\\.\\.|attention required!? \\| cloudflare|" +
            "verify you are (a )?human|are you a robot|g-recaptcha|h-captcha|hcaptcha\\.com|px-captcha|" +
            "ddos-guard|checking your browser", RegexOption.IGNORE_CASE)
        private val JS_SHELL = Regex("(enable|turn on) javascript|javascript is (disabled|required)|requires javascript|" +
            "you need to enable javascript", RegexOption.IGNORE_CASE)
        private val LOGIN_MARKERS = Regex("type=[\"']?password|log ?in to continue|sign ?in to continue|subscribe to (continue|read)",
            RegexOption.IGNORE_CASE)

        fun isBotCheck(html: String): Boolean = BOT_MARKERS.containsMatchIn(html.take(200_000))

        /** Why a site answered with an error. */
        fun diagnose(code: Int, body: String): Diagnosis = when {
            code == 429 -> Diagnosis.RATE_LIMITED
            isBotCheck(body) -> Diagnosis.BOT_CHECK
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
