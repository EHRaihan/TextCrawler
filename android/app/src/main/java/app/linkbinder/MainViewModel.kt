package app.linkbinder

import android.app.Application
import android.net.Uri
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbinder.engine.Crawler
import app.linkbinder.engine.Discover
import app.linkbinder.engine.Fetcher
import app.linkbinder.engine.FollowDecision
import app.linkbinder.engine.Found
import app.linkbinder.engine.LinkWarning
import app.linkbinder.engine.Probe
import app.linkbinder.engine.Urls
import app.linkbinder.export.EpubExporter
import app.linkbinder.export.ExportMeta
import app.linkbinder.export.MarkdownExporter
import app.linkbinder.export.fileBase
import app.linkbinder.export.tokenEstimate
import app.linkbinder.export.wordCount
import app.linkbinder.model.Block
import app.linkbinder.model.DEFAULT_USER_AGENT
import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.FetchMode
import app.linkbinder.model.FontChoice
import app.linkbinder.model.ImageMode
import app.linkbinder.model.ItemResult
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.QueueItem
import app.linkbinder.pdf.ImageSize
import app.linkbinder.pdf.PdfBuilder
import app.linkbinder.pdf.PdfFinisher
import app.linkbinder.platform.Ai
import app.linkbinder.platform.AiSettings
import app.linkbinder.platform.CrawlService
import app.linkbinder.platform.CustomRecipe
import app.linkbinder.platform.Files
import app.linkbinder.platform.Fonts
import app.linkbinder.platform.HistoryEntry
import app.linkbinder.platform.HistoryStore
import app.linkbinder.platform.Images
import app.linkbinder.platform.Imports
import app.linkbinder.platform.LoadedImage
import app.linkbinder.platform.OutputFormat
import app.linkbinder.platform.Prefs
import app.linkbinder.platform.ResultCache
import app.linkbinder.platform.WebViewRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What a finished build produced, for the result card. */
data class RunResult(val uris: List<Uri>, val names: List<String>, val sizeBytes: Long, val pages: Int, val words: Int,
                     val format: OutputFormat) {
    val tokens: Int get() = tokenEstimate(words)
}

/** A run that finished without anything to build (e.g. no new chapters). */
class NothingToBuild(message: String) : Exception(message)

/** A link (or part of one) that failed in the last run, with what can fix it. */
data class Failure(val url: String, val title: String, val diagnosis: Diagnosis, val message: String)

/**
 * The app's state and work. One instance for the whole process (not tied to the screen), so a crawl keeps going
 * when the app is in the background; [CrawlService] keeps the process alive meanwhile.
 */
class MainViewModel private constructor(private val app: Application) {
    companion object {
        @Volatile var instance: MainViewModel? = null
            private set

        fun get(app: Application): MainViewModel = instance ?: synchronized(this) {
            instance ?: MainViewModel(app).also { instance = it }
        }
    }

    init { Fonts.init(app) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = Prefs(app)
    private val historyStore = HistoryStore(app)
    private val renderer = WebViewRenderer(app)

    // ---------------------------------------------------------------- Build tab
    var input by mutableStateOf("")
    val queue = mutableStateListOf<QueueItem>().apply { addAll(prefs.queue) }
    var crawl by mutableStateOf(prefs.crawl)
        private set
    var siteRules by mutableStateOf(prefs.siteRules)
        private set
    var format by mutableStateOf(prefs.format)
        private set
    var separateFiles by mutableStateOf(prefs.separateFiles)
        private set
    var removeBuilt by mutableStateOf(prefs.removeBuilt)
        private set
    var ai by mutableStateOf(prefs.ai)
        private set

    // ---------------------------------------------------------------- Format tab (saved, except the password)
    var options by mutableStateOf(prefs.options)
        private set
    /** Full-screen page preview (opened from the Format tab). */
    var showPreview by mutableStateOf(false)

    // ---------------------------------------------------------------- current run
    var running by mutableStateOf(false); private set
    /** The user paused the run: the crawler waits before its next page. */
    var paused by mutableStateOf(false); private set
    private val pausedFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
    var progress by mutableFloatStateOf(0f); private set
    var status by mutableStateOf(""); private set
    val runLog = mutableStateListOf<String>()
    var result by mutableStateOf<RunResult?>(null); private set
    /** Links (or parts) that failed in the last run. */
    val failures = mutableStateListOf<Failure>()
    private var lastItems: List<ItemResult>? = null
    private var lastSettings: CrawlSettings = crawl

    /** Shown while the crawler waits for a decision about following lots of links. */
    var linkWarning by mutableStateOf<LinkWarning?>(null); private set
    private var linkAnswer: CompletableDeferred<FollowDecision>? = null
    /** Flagged problems from the last run (rate limits, link explosions, limits reached). */
    val runWarnings = mutableStateListOf<String>()

    // Hub scan / test first link / verify in browser
    var scanning by mutableStateOf(false); private set
    var found by mutableStateOf<List<Found>?>(null)
    var probing by mutableStateOf(false); private set
    var probe by mutableStateOf<Probe?>(null)
    /** A page to open visibly so the user can pass a bot check or sign in. */
    var verifyUrl by mutableStateOf<String?>(null)

    // ---------------------------------------------------------------- History tab
    val history = mutableStateListOf<HistoryEntry>().apply { addAll(historyStore.load()) }
    var keepHistory by mutableStateOf(prefs.keepHistory); private set

    private var job: Job? = null

    // ================================================================ settings
    fun updateOptions(o: PdfOptions) { options = o; prefs.options = o }
    fun resetOptions() = updateOptions(PdfOptions(password = options.password))
    fun updateCrawl(c: CrawlSettings) { crawl = c; prefs.crawl = c }
    fun updateFormat(f: OutputFormat) { format = f; prefs.format = f }
    fun updateSeparate(on: Boolean) { separateFiles = on; prefs.separateFiles = on }
    fun updateRemoveBuilt(on: Boolean) { removeBuilt = on; prefs.removeBuilt = on }
    fun updateAi(a: AiSettings) { ai = a; prefs.ai = a }

    // ---------------------------------------------------------------- recipes
    val customRecipes = mutableStateListOf<CustomRecipe>().apply { addAll(prefs.recipes) }

    /** Applies a recipe's settings (the password you typed stays). */
    fun applyRecipe(o: PdfOptions, c: CrawlSettings, f: OutputFormat, separate: Boolean) {
        updateOptions(o.copy(password = options.password)); updateCrawl(c); updateFormat(f); updateSeparate(separate)
    }

    fun applyCustomRecipe(r: CustomRecipe) = applyRecipe(PdfOptions.fromJson(r.options),
        CrawlSettings.fromJson(r.crawl), runCatching { OutputFormat.valueOf(r.format) }.getOrDefault(OutputFormat.PDF), r.separate)

    fun saveCustomRecipe(name: String, note: String) {
        customRecipes.add(0, CustomRecipe(System.currentTimeMillis(), name.trim().ifEmpty { "My recipe" },
            note.trim(), options.copy(password = "").toJson(), crawl.toJson(), format.name, separateFiles))
        prefs.recipes = customRecipes.toList()
    }

    fun deleteCustomRecipe(id: Long) { customRecipes.removeAll { it.id == id }; prefs.recipes = customRecipes.toList() }

    /** Host whose saved rules the Website settings refer to: the first selected link's site. */
    val rulesHost: String? get() = queue.firstOrNull { it.selected }?.url?.let(Urls::hostKey)?.takeIf { it.isNotEmpty() }

    fun saveRulesForHost(host: String) { siteRules = siteRules + (host to crawl); prefs.siteRules = siteRules }
    fun forgetRulesForHost(host: String) { siteRules = siteRules - host; prefs.siteRules = siteRules }
    fun loadRulesForHost(host: String) { siteRules[host]?.let { updateCrawl(it) } }

    fun changeKeepHistory(on: Boolean) {
        keepHistory = on; prefs.keepHistory = on
        if (!on) clearHistory()
    }

    /** Copies a .ttf/.otf the user picked into app storage and selects it. Returns a message for a snackbar. */
    fun importFont(uri: Uri): String {
        val name = Files.displayName(app, uri) ?: "Custom font"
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

    // ================================================================ queue
    private fun saveQueue() { prefs.queue = queue.toList() }

    private fun addItems(items: List<QueueItem>): Pair<Int, Int> {
        val existing = queue.map { Urls.normalize(it.url) }.toMutableSet()
        var added = 0; var dup = 0
        for (it in items) {
            if (!existing.add(Urls.normalize(it.url))) { dup++; continue }
            queue += it; added++
        }
        saveQueue()
        return added to dup
    }

    private fun addedMessage(added: Int, dup: Int) = buildList {
        add("Added $added link${if (added == 1) "" else "s"}")
        if (dup > 0) add("$dup already in the queue")
    }.joinToString(" · ")

    /** Adds every link found in [text] (any messy paste) to the queue. Returns a short message for a snackbar. */
    fun addLinks(text: String = input): String {
        val found = Urls.extractLinks(text)
        if (found.isEmpty()) return "No links found in that text"
        val (added, dup) = addItems(found.map { QueueItem(it) })
        if (text === input) input = ""
        return addedMessage(added, dup)
    }

    fun importFile(uri: Uri): String = try {
        val r = Imports.import(app, uri)
        if (r.items.isEmpty()) r.message else { val (a, d) = addItems(r.items); r.message + " · " + addedMessage(a, d) }
    } catch (e: Exception) {
        "Couldn't import that file: ${e.message ?: e.javaClass.simpleName}"
    }

    fun addFound(items: List<Found>): String {
        val (a, d) = addItems(items.map { QueueItem(it.url, it.title.takeIf { t -> t != Urls.pathQuery(it.url) } ?: "") })
        found = null
        return addedMessage(a, d)
    }

    fun move(i: Int, delta: Int) {
        val j = i + delta
        if (running || i !in queue.indices || j !in queue.indices) return
        val item = queue.removeAt(i); queue.add(j, item); saveQueue()
    }

    fun remove(i: Int) { if (!running && i in queue.indices) { queue.removeAt(i); saveQueue() } }
    fun clearQueue() { if (!running) { queue.clear(); saveQueue() } }
    fun rename(i: Int, title: String) { if (i in queue.indices) { queue[i] = queue[i].copy(title = title.trim()); saveQueue() } }
    fun toggle(i: Int) { if (!running && i in queue.indices) { queue[i] = queue[i].copy(selected = !queue[i].selected); saveQueue() } }
    fun selectAll(on: Boolean) { if (!running) { for (i in queue.indices) queue[i] = queue[i].copy(selected = on); saveQueue() } }
    fun clearRunLog() { if (!running) runLog.clear() }
    fun dismissWarnings() = runWarnings.clear()
    fun dismissResult() { result = null; failures.clear() }

    private suspend fun askAboutLinks(w: LinkWarning): FollowDecision = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<FollowDecision>()
        linkAnswer = answer
        linkWarning = w
        try { answer.await() } finally { linkWarning = null; linkAnswer = null }
    }

    fun answerLinkWarning(d: FollowDecision) { linkAnswer?.complete(d) }

    private fun log(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        scope.launch(Dispatchers.Main.immediate) {
            runLog += "$stamp  $line"
            while (runLog.size > 2000) runLog.removeAt(0)
        }
    }

    // ================================================================ crawl helpers
    private val cookies: (String) -> String? = { url -> try { CookieManager.getInstance().getCookie(url) } catch (e: Exception) { null } }
    private val local: (String) -> String? = { url -> Imports.localHtml(app, url) }

    private var lastNotify = 0L
    private fun setProgress(p: Float, msg: String) {
        scope.launch(Dispatchers.Main.immediate) { progress = p; if (!pausedFlow.value) status = msg }
        val now = System.currentTimeMillis()
        if (now - lastNotify > 900 && !pausedFlow.value) { lastNotify = now; CrawlService.update(app, msg, (p * 100).toInt(), false) }
    }

    /**
     * Plain requests use the phone's own browser identity when the browser engine is on, so a site that let the
     * WebView in (Cloudflare & co. tie their cookie to it) also accepts the fast requests that follow.
     */
    private val webUserAgent: String? by lazy {
        try { android.webkit.WebSettings.getDefaultUserAgent(app) } catch (e: Exception) { null }
    }

    private fun withUa(s: CrawlSettings) =
        if (s.renderJs && s.userAgent == DEFAULT_USER_AGENT) webUserAgent?.let { s.copy(userAgent = it) } ?: s else s

    private fun crawler(settingsIn: CrawlSettings): Crawler {
        val settings = withUa(settingsIn)
        renderer.autoScroll = settings.autoScroll
        renderer.clickSelector = settings.clickSelector
        return Crawler(settings, ::log, { item, total, part, partTotal, msg ->
            val frac = when {
                partTotal != null && partTotal > 0 -> (part.toFloat() / partTotal).coerceAtMost(1f)
                part > 0 -> (1 - Math.pow(0.85, part.toDouble())).toFloat().coerceAtMost(0.9f)
                else -> 0f
            }
            setProgress(((item + frac) / maxOf(1, total)).coerceIn(0f, 1f) * 0.85f, msg)
        }, if (settings.renderJs) renderer else null, ::askAboutLinks, siteRules, cookies, local, pauseGate)
            .also { it.fingerprints.putAll(prefs.fingerprints); activeCrawlers += it }
    }

    private val activeCrawlers = mutableListOf<Crawler>()

    /** Keeps what content selectors matched (for self-healing), then forgets the run's crawlers. */
    private fun saveFingerprints() {
        val all = HashMap(prefs.fingerprints)
        activeCrawlers.forEach { all.putAll(it.fingerprints) }
        activeCrawlers.clear()
        prefs.fingerprints = all.entries.toList().takeLast(200).associate { it.key to it.value }
    }

    // ================================================================ test first link & hub scan
    fun testFirst(): String? {
        val url = queue.firstOrNull { it.selected }?.url ?: input.let { Urls.extractLinks(it).firstOrNull() }
            ?: return "Add a link first"
        if (running || probing) return null
        probing = true; probe = null
        scope.launch {
            try {
                probe = withContext(Dispatchers.IO) { crawler(crawl.copy(followLinks = false)).probe(url) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                probe = Probe(url, "", 0, emptyList(), Diagnosis.OTHER, e.message)
            } finally {
                probing = false
                withContext(NonCancellable) { renderer.reset() }
            }
        }
        return null
    }

    fun scan(url: String): String? {
        val u = Urls.extractLinks(url).firstOrNull() ?: return "Paste the address of a page to scan"
        if (running || scanning) return null
        scanning = true; found = null
        scope.launch {
            try {
                val f = Fetcher(withUa(crawl), ::log, if (crawl.renderJs) renderer else null, cookies, local)
                found = withContext(Dispatchers.IO) { Discover(f, ::log).scan(u, crawl.onlyMatching, crawl.skipMatching) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                log("Scan failed: ${e.message}"); found = emptyList()
            } finally {
                scanning = false
                withContext(NonCancellable) { renderer.reset() }
            }
        }
        return null
    }

    // ================================================================ runs
    /**
     * Runs [work] (crawling, updating…) with progress, the background service and history, then builds the file(s).
     * [historyTitle]/[links] describe the run.
     */
    private fun launch(links: List<String>, settings: CrawlSettings, opts: PdfOptions, fmt: OutputFormat, separate: Boolean,
                       builtQueue: List<QueueItem> = emptyList(), work: suspend () -> List<ItemResult>?) {
        running = true; progress = 0f; status = "Starting…"; result = null
        runLog.clear(); runWarnings.clear(); failures.clear()
        CrawlService.start(app)
        val started = System.currentTimeMillis()
        job = scope.launch {
            var entryStatus = HistoryEntry.Status.FAILED
            var message = ""
            var res: RunResult? = null
            var items: List<ItemResult>? = null
            var cacheFile: String? = null
            try {
                items = work() ?: throw NothingToBuild("Nothing new to build.")
                lastItems = items; lastSettings = settings
                cacheFile = withContext(Dispatchers.IO) { ResultCache.save(app, started, items) }
                collectFailures(items)
                if (items.isNotEmpty() && items.all { it.error != null })
                    throw NothingToBuild("Nothing could be read, so no file was made. See what needs attention below.")
                res = produce(items, opts, settings, fmt, separate)
                result = res
                progress = 1f
                status = "Saved to Downloads/LinkBinder · " + summary(res)
                entryStatus = HistoryEntry.Status.DONE
                message = summary(res)
                if (removeBuilt && builtQueue.isNotEmpty()) {
                    val built = builtQueue.map { Urls.normalize(it.url) }.toSet()
                    queue.removeAll { Urls.normalize(it.url) in built }; saveQueue()
                }
            } catch (e: NothingToBuild) {
                status = e.message ?: ""; progress = 0f; entryStatus = HistoryEntry.Status.CANCELLED; message = status
                log(status)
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
                    pausedFlow.value = false; paused = false
                    saveFingerprints()
                    running = false
                    CrawlService.stop(app)
                    val its = items
                    if (keepHistory) addHistory(HistoryEntry(
                        id = started, time = started, title = res?.names?.firstOrNull()?.substringBeforeLast('.')?.replace('_', ' ')
                            ?: titleFor(links), links = links, status = entryStatus, message = message, pages = res?.pages ?: 0,
                        pdfUri = res?.uris?.firstOrNull()?.toString(), fileName = res?.names?.firstOrNull(),
                        log = runLog.takeLast(HistoryStore.MAX_LOG_LINES), format = fmt.label,
                        files = res?.uris?.map { it.toString() } ?: emptyList(), sizeBytes = res?.sizeBytes ?: -1,
                        words = res?.words ?: 0, settings = settings.toJson(), cacheFile = cacheFile,
                        series = its?.any { it.parts.size > 1 || it.kind.startsWith("chain") || it.kind.startsWith("index") } ?: false,
                    ))
                    Imports.cleanup(app, queue.map { it.url } + links)
                }
            }
        }
    }

    private fun summary(r: RunResult): String = buildList {
        if (r.names.size > 1) add("${r.names.size} files")
        if (r.pages > 0) add("${r.pages} pages")
        add(Files.humanSize(r.sizeBytes))
        add("%,d words".format(r.words))
    }.filter { it.isNotEmpty() }.joinToString(" · ")

    private fun collectFailures(items: List<ItemResult>) {
        failures.clear()
        for (it in items) {
            if (it.error != null) failures += Failure(it.url, it.title, it.diagnosis ?: Diagnosis.OTHER, it.error ?: "")
            else if (it.diagnosis == Diagnosis.EMPTY) failures += Failure(it.url, it.title, Diagnosis.EMPTY, "No readable text was found")
            for (p in it.parts) if (p.error != null) failures += Failure(p.url, p.title, Diagnosis.OTHER, p.error)
        }
    }

    /** Returns an error message for the UI, or null when the run started. */
    fun start(): String? {
        if (running) return null
        if (input.isNotBlank()) addLinks()
        if (queue.isEmpty()) return "Add at least one link to the queue first."
        val chosen = queue.filter { it.selected }
        if (chosen.isEmpty()) return "Tick at least one link to build."
        val urls = chosen.map { it.url }
        val settings = crawl
        launch(urls, settings, options, format, separateFiles, chosen) {
            log("Starting: ${urls.size} link(s) in queue order.")
            val c = crawler(settings)
            try { withContext(Dispatchers.IO) { c.run(urls, chosen.map { it.title }) } }
            finally { runWarnings.addAll(c.warnings) }
        }
        return null
    }

    /** Fetches the failed links/parts of the last run again ([withJs]: in the browser engine) and rebuilds. */
    fun retryFailed(withJs: Boolean = false, slower: Boolean = false): String? {
        val items = lastItems ?: return "Nothing to retry"
        if (running) return null
        var settings = lastSettings
        if (withJs) settings = settings.copy(fetchMode = FetchMode.JS)
        if (slower) settings = settings.copy(delaySec = maxOf(4.0, settings.delaySec * 2))
        launch(items.map { it.url }, settings, options, format, separateFiles) {
            val c = crawler(settings)
            val out = items.map { it.copy(parts = it.parts.toMutableList()) }.toMutableList()
            val todo = out.indices.filter { out[it].error != null || out[it].diagnosis == Diagnosis.EMPTY }
            log("Retrying ${todo.size} link(s)" + if (withJs) " with JavaScript rendering" else "")
            if (todo.isNotEmpty()) {
                val again = withContext(Dispatchers.IO) { c.run(todo.map { out[it].url }, todo.map { i -> queue.firstOrNull { q -> q.url == out[i].url }?.title ?: "" }) }
                todo.forEachIndexed { k, i -> out[i] = again[k] }
            }
            for (item in out) for ((j, p) in item.parts.withIndex()) if (p.error != null) {
                log("Retrying part: ${p.url}")
                try { item.parts[j] = withContext(Dispatchers.IO) { c.refetchPart(p) } } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("  ✗ ${e.message}") }
            }
            runWarnings.addAll(c.warnings)
            out
        }
        return null
    }

    /** Builds the last run again without its failed links ("Build anyway with 117/120"). */
    fun buildWithoutFailed(): String? {
        val items = lastItems ?: return "Nothing to build"
        if (running) return null
        val ok = items.filter { it.error == null }
        if (ok.isEmpty()) return "Every link failed"
        launch(ok.map { it.url }, lastSettings, options, format, separateFiles) {
            ok.map { it.copy(parts = it.parts.filter { p -> p.error == null }.toMutableList()) }
        }
        return null
    }

    fun cancel() { pausedFlow.value = false; paused = false; job?.cancel(); status = "Cancelling…" }

    fun togglePause() {
        if (!running) return
        val p = !pausedFlow.value
        pausedFlow.value = p; paused = p
        val msg = if (p) "Paused — tap Resume to continue" else "Resuming…"
        status = msg
        CrawlService.update(app, msg, (progress * 100).toInt(), p)
    }

    private val pauseGate: suspend () -> Unit = {
        if (pausedFlow.value) {
            log("Paused.")
            pausedFlow.first { !it }
            log("Resumed.")
        }
    }

    private fun titleFor(urls: List<String>) =
        if (urls.size == 1) Urls.hostKey(urls[0]) else "${urls.size} links · ${Urls.hostKey(urls[0])}…"

    /** "My Title", or the page's own title, or "First title + 4 more". */
    private fun docTitle(items: List<ItemResult>, opts: PdfOptions): String = opts.title.ifBlank {
        val ok = items.filter { it.error == null }.ifEmpty { items }
        when {
            ok.isEmpty() -> "LinkBinder"
            ok.size == 1 -> ok[0].title
            else -> "${ok[0].title.take(50)} + ${ok.size - 1} more"
        }
    }

    // ================================================================ output
    private suspend fun produce(items: List<ItemResult>, opts: PdfOptions, settings: CrawlSettings, fmt: OutputFormat,
                                separate: Boolean): RunResult {
        if (ai.enabled && ai.model.isNotBlank()) {
            status = "AI step…"
            log("AI step: ${ai.task.label} (${ai.model})")
            val failed = Ai.process(items, ai, ::log) { i, n -> setProgress(0.85f + 0.05f * i / maxOf(1, n), "AI step: ${i + 1} of $n") }
            if (failed > 0) runWarnings += "The AI step failed for $failed chapter(s); their original text was kept."
        }
        val images: Map<String, LoadedImage> = if (settings.images != ImageMode.TEXT) {
            val urls = items.flatMap { it.parts }.flatMap { it.blocks }.filter { it.kind == Block.Kind.IMG }.map { it.html }
            if (urls.isNotEmpty()) log("Downloading ${urls.distinct().size} image(s)…")
            Images.load(urls, settings.images, settings.userAgent, ::log) { i, n -> setProgress(0.9f + 0.03f * i / maxOf(1, n), "Image ${i + 1} of $n") }
        } else emptyMap()
        val jpegs = images.mapValues { it.value.jpeg }
        val sizes = images.mapValues { it.value.size }

        setProgress(0.94f, "Building ${fmt.label}…")
        log("Building ${fmt.label}…")
        val groups = if (separate && items.size > 1) items.map { listOf(it) } else listOf(items)
        val uris = mutableListOf<Uri>(); val names = mutableListOf<String>()
        var pages = 0; var bytes = 0L
        for (group in groups) {
            val title = if (groups.size > 1) group[0].title else docTitle(group, opts)
            val o = opts.copy(title = title)
            val meta = ExportMeta(title, opts.author, opts.showSourceUrl, opts.captureDate)
            val ext = when {
                fmt == OutputFormat.MARKDOWN && MarkdownExporter.needsZip(group, false, jpegs) -> "zip"
                else -> fmt.ext
            }
            val name = fileBase(title) + "." + ext
            val target = Files.create(app, name)
            withContext(Dispatchers.IO) {
                when (fmt) {
                    OutputFormat.PDF -> {
                        val built = withContext(Dispatchers.Default) { PdfBuilder(o, sizes).build(group) }
                        pages += built.pageCount
                        Files.write(app, target) { out -> PdfFinisher.finish(app, built, o, out, jpegs) }
                        if (o.password.isNotEmpty()) log("Encrypted with AES-256.")
                    }
                    OutputFormat.EPUB -> Files.write(app, target) { out -> EpubExporter.write(group, meta, jpegs, out) }
                    OutputFormat.MARKDOWN -> Files.write(app, target) { out ->
                        if (ext == "zip") MarkdownExporter.zip(group, meta, false, jpegs, out)
                        else out.write(MarkdownExporter.single(group, meta).toByteArray())
                    }
                    OutputFormat.MARKDOWN_SPLIT -> Files.write(app, target) { out -> MarkdownExporter.zip(group, meta, true, jpegs, out) }
                }
            }
            val size = Files.size(app, target)
            if (size > 0) bytes += size
            log("Saved: Downloads/LinkBinder/$name (${Files.humanSize(size)})")
            uris += target; names += name
        }
        return RunResult(uris, names, bytes, pages, wordCount(items), fmt)
    }

    // ================================================================ history
    private fun addHistory(e: HistoryEntry) {
        history.add(0, e)
        while (history.size > HistoryStore.MAX_ENTRIES) history.removeAt(history.lastIndex).also { ResultCache.delete(it.cacheFile) }
        historyStore.save(history)
    }

    fun deleteHistory(id: Long) {
        history.firstOrNull { it.id == id }?.let { ResultCache.delete(it.cacheFile) }
        history.removeAll { it.id == id }
        historyStore.save(history)
    }

    fun clearHistory() { history.forEach { ResultCache.delete(it.cacheFile) }; history.clear(); historyStore.clear() }

    fun deletePdf(entry: HistoryEntry): Boolean {
        val all = (entry.files.ifEmpty { listOfNotNull(entry.pdfUri) }).map(Uri::parse)
        var ok = all.isNotEmpty()
        for (u in all) ok = Files.delete(app, u) && ok
        val i = history.indexOfFirst { it.id == entry.id }
        if (i >= 0) { history[i] = entry.copy(pdfUri = null, files = emptyList()); historyStore.save(history) }
        if (result?.uris?.any { it in all } == true) result = null
        return ok
    }

    fun pdfExists(entry: HistoryEntry): Boolean =
        entry.pdfUri?.let { Files.exists(app, Uri.parse(it)) } ?: false

    fun hasCache(entry: HistoryEntry) = entry.cacheFile?.let { File(it).isFile } == true

    /** Re-exports a past run in another format (or with the current Format options), from its cached pages. */
    fun rebuild(entry: HistoryEntry, fmt: OutputFormat): String? {
        if (running) return "Wait for the current run to finish"
        val items = ResultCache.load(entry.cacheFile) ?: return "This run's pages are no longer cached"
        val settings = CrawlSettings.fromJson(entry.settings)
        launch(entry.links, settings, options, fmt, separateFiles) { log("Rebuilding from cached pages as ${fmt.label}."); items }
        return null
    }

    /**
     * "Check for new chapters": re-reads each series' index (or follows "next" from its last part), then builds the
     * full updated book, or only the new chapters ([newOnly]).
     */
    fun updateSeries(entry: HistoryEntry, newOnly: Boolean): String? {
        if (running) return "Wait for the current run to finish"
        val items = ResultCache.load(entry.cacheFile) ?: return "This run's pages are no longer cached; build it again instead"
        val settings = CrawlSettings.fromJson(entry.settings)
        launch(entry.links, settings, options, format, separateFiles) {
            val c = crawler(settings)
            var total = 0
            val fresh = items.map { item ->
                if (item.error != null) return@map item.copy(parts = mutableListOf())
                log("Checking “${item.title}” for new chapters…")
                val parts = try { withContext(Dispatchers.IO) { c.update(item) } } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("  ✗ ${e.message}"); emptyList() }
                total += parts.size
                if (newOnly) item.copy(title = item.title + " — new chapters", parts = parts.toMutableList())
                else item.copy(parts = (item.parts + parts).toMutableList())
            }
            runWarnings.addAll(c.warnings)
            if (total == 0) {
                runWarnings += "No new chapters were found."
                null
            } else {
                log("$total new chapter(s).")
                if (newOnly) fresh.filter { it.parts.isNotEmpty() } else fresh
            }
        }
        return null
    }

    fun open(uri: Uri): String? = Files.open(app, uri)
    fun share(uri: Uri) = Files.share(app, uri)
}
