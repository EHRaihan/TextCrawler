package app.linkbinder.platform

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import app.linkbinder.engine.Renderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.coroutines.resume

/** Renders JavaScript pages in an off-screen Android WebView (the phone's own Chrome engine). */
class WebViewRenderer(private val context: Context) : Renderer {
    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun view(): WebView = web ?: WebView(context).also { w ->
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.loadsImagesAutomatically = false
        w.settings.blockNetworkImage = true
        w.settings.mediaPlaybackRequiresUserGesture = true
        w.webViewClient = WebViewClient()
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

    override suspend fun render(url: String, timeoutMs: Long): Pair<String, String> = withContext(Dispatchers.Main) {
        val w = view()
        js(w, "window.__lb_old = true; 1")   // mark the current page so we can tell when the new one has loaded
        w.loadUrl(url)
        val deadline = SystemClock.uptimeMillis() + maxOf(10_000L, timeoutMs)
        while (SystemClock.uptimeMillis() < deadline) {
            delay(500)
            if (js(w, "(typeof window.__lb_old === 'undefined') && document.readyState === 'complete'") == "true") break
        }
        // Wait until scripts stop changing the text.
        var last = -1
        var stable = 0
        while (SystemClock.uptimeMillis() < deadline && stable < 3) {
            delay(800)
            val n = js(w, "document.body ? document.body.innerText.length : 0").toIntOrNull() ?: 0
            stable = if (n == last && n > 0) stable + 1 else 0
            last = n
        }
        val html = decode(js(w, "document.documentElement.outerHTML"))
        val finalUrl = decode(js(w, "location.href")).ifBlank { url }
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
