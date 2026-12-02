package app.linkbinder.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import app.linkbinder.model.ImageMode
import app.linkbinder.pdf.ImageSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** A downloaded image, re-encoded as a compact JPEG, with its pixel size for layout. */
class LoadedImage(val jpeg: ByteArray, val size: ImageSize)

/** Downloads the images a book uses and shrinks them (or turns them grey for e-ink) before they're embedded. */
object Images {
    private const val MAX_IMAGES = 400
    private const val MAX_BYTES = 12 * 1024 * 1024

    suspend fun load(urls: List<String>, mode: ImageMode, userAgent: String, log: (String) -> Unit,
                     progress: (Int, Int) -> Unit = { _, _ -> }): Map<String, LoadedImage> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, LoadedImage>()
        if (mode == ImageMode.TEXT) return@withContext out
        val list = urls.distinct().take(MAX_IMAGES)
        var failed = 0
        for ((i, u) in list.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(i, list.size)
            try { download(u, userAgent)?.let { process(it, mode) }?.let { out[u] = it } ?: failed++ } catch (e: Exception) { failed++ }
        }
        if (list.isNotEmpty()) log("Images: ${out.size} of ${list.size} embedded" + if (failed > 0) " ($failed couldn't be loaded)" else "")
        out
    }

    private fun download(url: String, ua: String): ByteArray? {
        var u = url
        repeat(5) {
            val c = (URL(u).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 20_000; readTimeout = 20_000
                setRequestProperty("User-Agent", ua); setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
            }
            try {
                val code = c.responseCode
                if (code in 300..399) { u = URL(URL(u), c.getHeaderField("Location") ?: return null).toString(); return@repeat }
                if (code >= 400) return null
                val buf = ByteArrayOutputStream()
                c.inputStream.use { inp ->
                    val b = ByteArray(32 * 1024)
                    while (buf.size() < MAX_BYTES) { val n = inp.read(b); if (n < 0) break; buf.write(b, 0, n) }
                }
                return buf.toByteArray()
            } finally { c.disconnect() }
        }
        return null
    }

    /** Decodes, downsizes, flattens transparency onto white, optionally greys, and re-encodes as JPEG. */
    fun process(bytes: ByteArray, mode: ImageMode): LoadedImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth < 40 || bounds.outHeight < 40) return null
        val maxDim = if (mode == ImageMode.FULL) 2000 else 1100
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim || bounds.outHeight / (sample * 2) >= maxDim) sample *= 2
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = minOf(1f, maxDim.toFloat() / maxOf(src.width, src.height))
        val w = (src.width * scale).toInt().coerceAtLeast(1); val h = (src.height * scale).toInt().coerceAtLeast(1)
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(dst)
        c.drawColor(0xFFFFFFFF.toInt())
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        if (mode == ImageMode.GRAYSCALE) {
            // Grey, with a little extra contrast for e-ink screens.
            val m = ColorMatrix().apply { setSaturation(0f) }
            val k = 1.15f; val t = (-0.075f * 255)
            m.postConcat(ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, t, 0f, k, 0f, 0f, t, 0f, 0f, k, 0f, t, 0f, 0f, 0f, 1f, 0f)))
            p.colorFilter = ColorMatrixColorFilter(m)
        }
        c.drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), p)
        if (src !== dst) src.recycle()
        val out = ByteArrayOutputStream()
        dst.compress(Bitmap.CompressFormat.JPEG, if (mode == ImageMode.FULL) 88 else 72, out)
        dst.recycle()
        return LoadedImage(out.toByteArray(), ImageSize(w, h))
    }
}
