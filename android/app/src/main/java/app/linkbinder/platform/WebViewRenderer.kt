package app.linkbinder.platform

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import app.linkbinder.engine.Renderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

/** Renders JavaScript pages in an off-screen Android WebView (the phone's own Chrome engine). */
class WebViewRenderer(private val context: Context) : Renderer {
    private var web: WebView? = null

    /** Scroll to the bottom until no more content loads (infinite-scroll pages). */
    @Volatile var autoScroll = false
    /** CSS selector clicked once before reading the page ("Load more", "Show all"…). */
    @Volatile var clickSelector = ""

    /** Main-page load failure seen by the WebView (network error or HTTP status), reset for every page. */
    @Volatile private var loadError: String? = null
    @Volatile private var httpStatus = 0

    companion object {
        private val BLOCKED_HOSTS = listOf(
            "doubleclick.net", "googlesyndication.com", "googletagmanager.com", "google-analytics.com", "googleadservices.com",
            "adservice.google.", "facebook.net", "connect.facebook", "scorecardresearch.com", "quantserve.com", "taboola.com",
            "outbrain.com", "criteo.", "adnxs.com", "amazon-adsystem.com", "hotjar.com", "segment.io", "mixpanel.com",
            "chartbeat.", "newrelic.com", "nr-data.net", "moatads.com", "pubmatic.com", "rubiconproject.com", "openx.net",
            "adsrvr.org", "smartadserver.com", "teads.tv", "media.net", "yieldmo.com", "sharethrough.com", "clarity.ms",
            "fonts.googleapis.com", "fonts.gstatic.com", "use.typekit.net", "disqus.com", "addthis.com", "sharethis.com",
        )
        private val BLOCKED_EXT = Regex("\\.(woff2?|ttf|otf|eot|mp4|webm|m3u8|mp3|m4a|ogg|wav|mov|avi|png|jpe?g|gif|webp|avif|svg|ico)(\\?|$)",
            RegexOption.IGNORE_CASE)

        /** True for ads, trackers, web fonts, media and images: the text never needs them. */
        fun shouldBlock(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').lowercase()
            return BLOCKED_HOSTS.any { it in host } || BLOCKED_EXT.containsMatchIn(url.substringBefore('#'))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun view(): WebView = web ?: WebView(context).also { w ->
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.loadsImagesAutomatically = false
        w.settings.blockNetworkImage = true
        w.settings.mediaPlaybackRequiresUserGesture = true
        w.webViewClient = object : WebViewClient() {
            // Asset blocker: less RAM, faster pages, nothing tracked.
            // A check page (403) that reloads into the real page (200) must not count as failed.
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null && !url.startsWith("about:")) { httpStatus = 0; loadError = null }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) loadError = "${error.description} (${error.errorCode})"
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) httpStatus = response.statusCode
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (!request.isForMainFrame && shouldBlock(request.url.toString()))
                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) else null
        }
        // Give it a phone-sized viewport so layout-dependent scripts behave normally.
        w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, 1080, 1920)
        web = w
    }

    private suspend fun js(w: WebView, code: String): String = suspendCancellableCoroutine { cont ->
        w.evaluateJavascript(code) { result -> if (cont.isActive) cont.resume(result ?: "null") }
    }

    private fun decode(raw: String): String =
        if (raw.startsWith("\"")) try { JSONArray("[$raw]").getString(0) } catch (e: Exception) { raw } else raw

    private fun jsString(s: String) = JSONArray(listOf(s)).toString().removePrefix("[").removeSuffix("]")

    override suspend fun render(url: String, timeoutMs: Long): Pair<String, String> = withContext(Dispatchers.Main) {
        val w = view()
        js(w, "window.__lb_old = true; 1")   // mark the current page so we can tell when the new one has loaded
        loadError = null; httpStatus = 0
        w.loadUrl(url)
        val deadline = SystemClock.uptimeMillis() + maxOf(10_000L, timeoutMs)
        while (SystemClock.uptimeMillis() < deadline) {
            delay(500)
            if (js(w, "(typeof window.__lb_old === 'undefined') && document.readyState === 'complete'") == "true") break
        }
        suspend fun settle() {
            var last = -1
            var stable = 0
            while (SystemClock.uptimeMillis() < deadline && stable < 3) {
                delay(700)
                val n = js(w, "document.body ? document.body.innerText.length : 0").toIntOrNull() ?: 0
                stable = if (n == last && n > 0) stable + 1 else 0
                last = n
            }
        }
        settle()
        // <details> accordions open, so their text is in the page.
        js(w, "document.querySelectorAll('details').forEach(function(d){d.open=true}); 1")
        val sel = clickSelector.trim()
        if (sel.isNotEmpty()) {
            val clicked = js(w, "(function(){try{var e=document.querySelectorAll(${jsString(sel)});e.forEach(function(x){x.click()});return e.length}catch(err){return -1}})()")
            if ((clicked.toIntOrNull() ?: 0) > 0) settle()
        }
        if (autoScroll) {
            var lastH = -1
            var same = 0
            var rounds = 0
            while (rounds < 25 && same < 2 && SystemClock.uptimeMillis() < deadline + 30_000) {
                js(w, "window.scrollTo(0, document.body.scrollHeight); 1")
                delay(1200)
                val h = js(w, "document.body.scrollHeight").toIntOrNull() ?: 0
                same = if (h == lastH) same + 1 else 0
                lastH = h; rounds++
            }
        }
        // Same-origin iframes: copy their text into the page so it isn't lost.
        js(w, """(function(){document.querySelectorAll('iframe').forEach(function(f){try{var d=f.contentDocument;
            if(d&&d.body&&d.body.innerText.length>200){var div=document.createElement('div');div.className='lb-iframe';
            div.innerHTML=d.body.innerHTML;f.parentNode.replaceChild(div,f);}}catch(e){}});return 1})()""")
        val html = decode(js(w, "document.documentElement.outerHTML"))
        val finalUrl = decode(js(w, "location.href")).ifBlank { url }
        // Never hand back the WebView's own "Webpage not available" page as if it were the site.
        loadError?.let { throw app.linkbinder.engine.RenderException("The page didn't load in the browser engine: $it", 0, html) }
        if (httpStatus >= 400) throw app.linkbinder.engine.RenderException("HTTP $httpStatus in the browser engine", httpStatus, html)
        finalUrl to "<!doctype html>$html"
    }

    /** Leave the last page and drop cookies, storage and cache so nothing lingers between runs. */
    fun reset() {
        web?.apply { loadUrl("about:blank"); clearCache(true); clearHistory(); clearFormData() }
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
    }

    fun destroy() {
        reset()
        web?.destroy()
        web = null
    }
}
