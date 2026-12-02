package app.linkbinder

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.linkbinder.engine.Crawler
import app.linkbinder.engine.FollowDecision
import app.linkbinder.engine.LinkWarning
import app.linkbinder.engine.Urls
import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.FontChoice
import app.linkbinder.model.ItemResult
import app.linkbinder.model.PdfOptions
import app.linkbinder.pdf.PdfBuilder
import app.linkbinder.pdf.PdfFinisher
import app.linkbinder.platform.Files
import app.linkbinder.platform.HistoryEntry
import app.linkbinder.platform.HistoryStore
import app.linkbinder.platform.Prefs
import app.linkbinder.platform.WebViewRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)
    private val historyStore = HistoryStore(app)
    private val renderer = WebViewRenderer(app)

    // Build tab
    var input by mutableStateOf("")
    val queue = mutableStateListOf<String>()
    var crawl by mutableStateOf(CrawlSettings())

    // PDF options tab (saved, except the password)
    var options by mutableStateOf(prefs.options)
        private set

    // Current run
    var running by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var status by mutableStateOf(""); private set
    val runLog = mutableStateListOf<String>()
    var lastPdf by mutableStateOf<Uri?>(null); private set
    var lastPdfName by mutableStateOf<String?>(null); private set

    /** Shown while the crawler waits for a decision about following lots of links. */
    var linkWarning by mutableStateOf<LinkWarning?>(null); private set
    private var linkAnswer: CompletableDeferred<FollowDecision>? = null
    /** Flagged problems from the last run (rate limits, link explosions, limits reached). */
    val runWarnings = mutableStateListOf<String>()

    // History tab
    val history = mutableStateListOf<HistoryEntry>().apply { addAll(historyStore.load()) }
    var keepHistory by mutableStateOf(prefs.keepHistory); private set

    private var job: Job? = null

    /** Full-screen page preview (opened from the Format tab). */
    var showPreview by mutableStateOf(false)

    fun updateOptions(o: PdfOptions) { options = o; prefs.options = o }

    /** Copies a .ttf/.otf the user picked into app storage and selects it. Returns a message for a snackbar. */
    fun importFont(uri: Uri): String {
        val app = getApplication<Application>()
        val name = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "Custom font"
        if (!name.lowercase().let { it.endsWith(".ttf") || it.endsWith(".otf") || it.endsWith(".ttc") })
            return "That isn't a .ttf or .otf font file"
        val dir = File(app.filesDir, "fonts").apply { mkdirs() }
        val target = File(dir, "custom_${System.currentTimeMillis()}." + name.substringAfterLast('.').lowercase())
        return try {
            app.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                ?: return "Couldn't read that file"
            if (PdfBuilder.loadCustomFont(target.path) == null) { target.delete(); return "That font file couldn't be loaded" }
            dir.listFiles()?.filter { it != target }?.forEach { it.delete() }   // keep only the current custom font
            updateOptions(options.copy(font = FontChoice.CUSTOM, customFontPath = target.path,
                customFontName = name.substringBeforeLast('.')))
            "Font loaded: ${name.substringBeforeLast('.')}"
        } catch (e: Exception) {
            target.delete(); "Couldn't load the font: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    fun resetOptions() = updateOptions(PdfOptions(password = options.password))

    fun changeKeepHistory(on: Boolean) {
        keepHistory = on; prefs.keepHistory = on
        if (!on) clearHistory()
    }

    /** Adds every link found in [text] (any messy paste) to the queue. Returns a short message for a snackbar. */
    fun addLinks(text: String = input): String {
        val found = Urls.extractLinks(text)
        if (found.isEmpty()) return "No links found in that text"
        val existing = queue.map { Urls.normalize(it) }.toMutableSet()
        var added = 0; var dup = 0
        for (url in found) {
            if (!existing.add(Urls.normalize(url))) { dup++; continue }
            queue += url; added++
        }
        if (text === input) input = ""
        return buildList {
            add("Added $added link${if (added == 1) "" else "s"}")
            if (dup > 0) add("$dup already in the queue")
        }.joinToString(" · ")
    }

    fun move(i: Int, delta: Int) {
        val j = i + delta
        if (running || i !in queue.indices || j !in queue.indices) return
        val item = queue.removeAt(i); queue.add(j, item)
    }

    fun remove(i: Int) { if (!running && i in queue.indices) queue.removeAt(i) }
    fun clearQueue() { if (!running) queue.clear() }
    fun clearRunLog() { if (!running) runLog.clear() }
    fun dismissWarnings() = runWarnings.clear()

    private suspend fun askAboutLinks(w: LinkWarning): FollowDecision = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<FollowDecision>()
        linkAnswer = answer
        linkWarning = w
        try { answer.await() } finally { linkWarning = null; linkAnswer = null }
    }

    fun answerLinkWarning(d: FollowDecision) { linkAnswer?.complete(d) }

    private fun log(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        viewModelScope.launch(Dispatchers.Main.immediate) {
            runLog += "$stamp  $line"
            while (runLog.size > 2000) runLog.removeAt(0)
        }
    }

    /** Returns an error message for the UI, or null when the run started. */
    fun start(): String? {
        if (running) return null
        if (input.isNotBlank()) addLinks()
        if (queue.isEmpty()) return "Add at least one link to the queue first."
        val urls = queue.toList()
        val opts = options
        val settings = crawl
        running = true; progress = 0f; status = "Starting…"; lastPdf = null; lastPdfName = null
        runLog.clear()
        runWarnings.clear()
        log("Starting: ${urls.size} link(s) in queue order.")
        val started = System.currentTimeMillis()
        job = viewModelScope.launch {
            var entryStatus = HistoryEntry.Status.FAILED
            var message = ""
            var pages = 0
            var uri: Uri? = null
            var name: String? = null
            try {
                val crawler = Crawler(settings, ::log, { item, total, part, partTotal, msg ->
                    val frac = when {
                        partTotal != null && partTotal > 0 -> (part.toFloat() / partTotal).coerceAtMost(1f)
                        part > 0 -> (1 - Math.pow(0.85, part.toDouble())).toFloat().coerceAtMost(0.9f)
                        else -> 0f
                    }
                    val p = ((item + frac) / maxOf(1, total)).coerceIn(0f, 1f) * 0.92f
                    viewModelScope.launch(Dispatchers.Main.immediate) { progress = p; status = msg }
                }, if (settings.renderJs) renderer else null, ::askAboutLinks)
                val items: List<ItemResult> = try {
                    withContext(Dispatchers.IO) { crawler.run(urls) }
                } finally {
                    runWarnings.addAll(crawler.warnings)
                }

                status = "Building PDF…"; progress = 0.94f
                log("Building PDF…")
                val built = withContext(Dispatchers.Default) { PdfBuilder(opts).build(items) }
                pages = built.pageCount
                name = fileName(opts.title)
                val target = Files.createPdf(getApplication(), name)
                withContext(Dispatchers.IO) {
                    Files.write(getApplication(), target) { out -> PdfFinisher.finish(getApplication(), built, opts, out) }
                }
                uri = target
                if (opts.password.isNotEmpty()) log("Encrypted with AES-256.")
                log("Saved: Downloads/LinkBinder/$name ($pages pages)")
                lastPdf = target; lastPdfName = name
                progress = 1f; status = "Saved to Downloads/LinkBinder · $pages pages"
                entryStatus = HistoryEntry.Status.DONE
                message = "$pages pages"
            } catch (e: CancellationException) {
                status = "Cancelled."; progress = 0f; entryStatus = HistoryEntry.Status.CANCELLED; message = "Cancelled"
                log("Cancelled.")
            } catch (e: Throwable) {
                status = "Failed: ${e.message ?: e.javaClass.simpleName}"; progress = 0f
                message = e.message ?: e.javaClass.simpleName
                log("Failed: $message")
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    renderer.reset()
                    running = false
                    if (keepHistory) addHistory(HistoryEntry(
                        id = started, time = started, title = opts.title.ifBlank { titleFor(urls) }, links = urls,
                        status = entryStatus, message = message, pages = pages, pdfUri = uri?.toString(),
                        fileName = name, log = runLog.takeLast(HistoryStore.MAX_LOG_LINES),
                    ))
                }
            }
        }
        return null
    }

    fun cancel() { job?.cancel(); status = "Cancelling…" }

    private fun titleFor(urls: List<String>) =
        if (urls.size == 1) Urls.hostKey(urls[0]) else "${urls.size} links · ${Urls.hostKey(urls[0])}…"

    private fun fileName(title: String): String {
        val base = title.replace(Regex("[^\\w\\- ]+"), "").trim().replace(' ', '_').take(60).ifEmpty { "LinkBinder" }
        return "${base}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.pdf"
    }

    // ---------------------------------------------------------------- history
    private fun addHistory(e: HistoryEntry) {
        history.add(0, e)
        while (history.size > HistoryStore.MAX_ENTRIES) history.removeAt(history.lastIndex)
        historyStore.save(history)
    }

    fun deleteHistory(id: Long) {
        history.removeAll { it.id == id }
        historyStore.save(history)
    }

    fun clearHistory() { history.clear(); historyStore.clear() }

    fun deletePdf(entry: HistoryEntry): Boolean {
        val uri = entry.pdfUri?.let(Uri::parse) ?: return false
        val ok = Files.delete(getApplication(), uri)
        val i = history.indexOfFirst { it.id == entry.id }
        if (i >= 0) { history[i] = entry.copy(pdfUri = null); historyStore.save(history) }
        if (lastPdf == uri) { lastPdf = null; lastPdfName = null }
        return ok
    }

    fun pdfExists(entry: HistoryEntry): Boolean =
        entry.pdfUri?.let { Files.exists(getApplication(), Uri.parse(it)) } ?: false

    fun open(uri: Uri): String? = Files.open(getApplication(), uri)
    fun share(uri: Uri) = Files.share(getApplication(), uri)

    override fun onCleared() {
        job?.cancel()
        renderer.destroy()
    }
}
