package app.linkbinder.platform

import android.content.Context
import app.linkbinder.model.Block
import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.ItemResult
import app.linkbinder.model.Part
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.QueueItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Output file type. */
enum class OutputFormat(val label: String, val ext: String) {
    PDF("PDF", "pdf"), EPUB("EPUB e-book", "epub"), MARKDOWN("Markdown", "md"),
    MARKDOWN_SPLIT("Markdown, one file per link (.zip)", "zip"),
}

/** One finished (or failed/cancelled) run, shown as a single compact card in History. */
data class HistoryEntry(
    val id: Long,
    val time: Long,
    val title: String,
    val links: List<String>,
    val status: Status,
    val message: String,
    val pages: Int,
    val pdfUri: String?,
    val fileName: String?,
    val log: List<String>,
    val format: String = "PDF",
    /** Every file this run produced (one per link when "separate files" was on). */
    val files: List<String> = emptyList(),
    val sizeBytes: Long = -1,
    val words: Int = 0,
    /** The crawl settings used, so "Check for new chapters" crawls the same way. */
    val settings: String = "",
    /** Extracted pages are cached here, so updates and rebuilds don't download them again. */
    val cacheFile: String? = null,
    /** Some links are series (index or chain): "Check for new chapters" makes sense. */
    val series: Boolean = false,
) {
    enum class Status { DONE, FAILED, CANCELLED }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("time", time); put("title", title); put("links", JSONArray(links))
        put("status", status.name); put("message", message); put("pages", pages)
        put("pdfUri", pdfUri ?: ""); put("fileName", fileName ?: ""); put("log", JSONArray(log))
        put("format", format); put("files", JSONArray(files)); put("sizeBytes", sizeBytes); put("words", words)
        put("settings", settings); put("cacheFile", cacheFile ?: ""); put("series", series)
    }

    companion object {
        private fun strings(a: JSONArray?) = a?.let { List(it.length()) { i -> it.optString(i) } } ?: emptyList()

        fun fromJson(o: JSONObject) = HistoryEntry(
            id = o.optLong("id"), time = o.optLong("time"), title = o.optString("title"),
            links = strings(o.optJSONArray("links")),
            status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.FAILED),
            message = o.optString("message"), pages = o.optInt("pages"),
            pdfUri = o.optString("pdfUri").ifEmpty { null }, fileName = o.optString("fileName").ifEmpty { null },
            log = strings(o.optJSONArray("log")),
            format = o.optString("format", "PDF"), files = strings(o.optJSONArray("files")),
            sizeBytes = o.optLong("sizeBytes", -1), words = o.optInt("words"), settings = o.optString("settings"),
            cacheFile = o.optString("cacheFile").ifEmpty { null }, series = o.optBoolean("series"),
        )
    }
}

/** History lives in the app's private storage and can be deleted entry by entry or all at once. */
class HistoryStore(context: Context) {
    private val file = File(context.filesDir, "history.json")

    fun load(): List<HistoryEntry> = try {
        if (!file.exists()) emptyList()
        else JSONArray(file.readText()).let { a -> List(a.length()) { HistoryEntry.fromJson(a.getJSONObject(it)) } }
    } catch (e: Exception) {
        emptyList()
    }

    fun save(entries: List<HistoryEntry>) {
        val arr = JSONArray()
        entries.take(MAX_ENTRIES).forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, "history.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file)
    }

    fun clear() { file.delete() }

    companion object { const val MAX_ENTRIES = 100; const val MAX_LOG_LINES = 400 }
}

/** Extracted pages on disk (JSON), so a build can be retried, updated or re-exported without downloading again. */
object ResultCache {
    private fun dir(context: Context) = File(context.filesDir, "runs").apply { mkdirs() }

    private fun block(b: Block) = JSONObject().apply { put("k", b.kind.name); put("h", b.html); put("l", b.level); put("m", b.marker) }
    private fun part(p: Part) = JSONObject().apply {
        put("title", p.title); put("url", p.url); put("error", p.error ?: ""); put("intro", p.isIntro)
        put("blocks", JSONArray().apply { p.blocks.forEach { put(block(it)) } })
    }

    fun toJson(items: List<ItemResult>): String = JSONArray().apply {
        items.forEach { i ->
            put(JSONObject().apply {
                put("url", i.url); put("title", i.title); put("error", i.error ?: ""); put("diag", i.diagnosis?.name ?: "")
                put("byline", i.byline); put("kind", i.kind)
                put("parts", JSONArray().apply { i.parts.forEach { put(part(it)) } })
            })
        }
    }.toString()

    fun fromJson(json: String): List<ItemResult> {
        val a = JSONArray(json)
        return List(a.length()) { idx ->
            val o = a.getJSONObject(idx)
            val parts = o.getJSONArray("parts").let { pa ->
                MutableList(pa.length()) { j ->
                    val p = pa.getJSONObject(j)
                    val blocks = p.getJSONArray("blocks").let { ba ->
                        MutableList(ba.length()) { k ->
                            val b = ba.getJSONObject(k)
                            Block(runCatching { Block.Kind.valueOf(b.getString("k")) }.getOrDefault(Block.Kind.P),
                                b.optString("h"), b.optInt("l"), b.optString("m"))
                        }
                    }
                    Part(p.optString("title"), p.optString("url"), blocks, p.optString("error").ifEmpty { null }, p.optBoolean("intro"))
                }
            }
            ItemResult(o.optString("url"), o.optString("title"), parts, o.optString("error").ifEmpty { null },
                o.optString("diag").ifEmpty { null }?.let { d -> runCatching { Diagnosis.valueOf(d) }.getOrNull() },
                o.optString("byline"), o.optString("kind"))
        }
    }

    fun save(context: Context, id: Long, items: List<ItemResult>): String {
        val f = File(dir(context), "run_$id.json")
        f.writeText(toJson(items))
        // Keep the cache small: only the most recent runs.
        dir(context).listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_RUNS)?.forEach { it.delete() }
        return f.path
    }

    fun load(path: String?): List<ItemResult>? = try {
        path?.let { File(it) }?.takeIf { it.isFile }?.let { fromJson(it.readText()) }
    } catch (e: Exception) { null }

    fun delete(path: String?) { path?.let { File(it).delete() } }

    const val MAX_RUNS = 20
}

/** Settings for the optional AI step (off by default). The key stays on this phone. */
data class AiSettings(
    val enabled: Boolean = false,
    val baseUrl: String = "http://localhost:11434/v1",
    val model: String = "",
    val apiKey: String = "",
    val task: AiTask = AiTask.TLDR,
    val customPrompt: String = "",
) {
    fun toJson(): String = JSONObject().apply {
        put("enabled", enabled); put("baseUrl", baseUrl); put("model", model); put("apiKey", apiKey)
        put("task", task.name); put("customPrompt", customPrompt)
    }.toString()

    companion object {
        fun fromJson(s: String?): AiSettings = try {
            if (s.isNullOrBlank()) AiSettings() else JSONObject(s).let { o ->
                AiSettings(o.optBoolean("enabled"), o.optString("baseUrl", AiSettings().baseUrl), o.optString("model"),
                    o.optString("apiKey"), runCatching { AiTask.valueOf(o.optString("task")) }.getOrDefault(AiTask.TLDR),
                    o.optString("customPrompt"))
            }
        } catch (e: Exception) { AiSettings() }
    }
}

enum class AiTask(val label: String, val hint: String) {
    TLDR("Chapter TL;DR box", "3-bullet summary above each chapter; the full text stays"),
    DISTILL("Distill / summary only", "Core arguments, steps and takeaways instead of the full text"),
    CLEAN("Smart fluff cleaner", "Removes sponsor reads, promos and filler paragraphs"),
    CUSTOM("Custom prompt", "Your own one-line instruction"),
}

/** A recipe the user saved: every Format option (not the password), the website settings and the output. */
data class CustomRecipe(val id: Long, val name: String, val note: String, val options: String, val crawl: String,
                        val format: String, val separate: Boolean) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("note", note); put("options", options); put("crawl", crawl)
        put("format", format); put("separate", separate)
    }

    companion object {
        fun fromJson(o: JSONObject) = CustomRecipe(o.optLong("id"), o.optString("name"), o.optString("note"),
            o.optString("options"), o.optString("crawl"), o.optString("format", "PDF"), o.optBoolean("separate"))
    }
}

/** Options, queue and settings. The PDF password is never written to disk. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("linkbinder", Context.MODE_PRIVATE)

    var options: PdfOptions
        get() = PdfOptions.fromJson(sp.getString("pdf_options", null))
        set(value) { sp.edit().putString("pdf_options", value.copy(password = "").toJson()).apply() }

    var keepHistory: Boolean
        get() = sp.getBoolean("keep_history", true)
        set(value) { sp.edit().putBoolean("keep_history", value).apply() }

    var crawl: CrawlSettings
        get() = CrawlSettings.fromJson(sp.getString("crawl", null))
        set(value) { sp.edit().putString("crawl", value.toJson()).apply() }

    var queue: List<QueueItem>
        get() = try {
            JSONArray(sp.getString("queue", "[]")).let { a ->
                List(a.length()) { i -> a.getJSONObject(i).let { QueueItem(it.getString("u"), it.optString("t"), it.optBoolean("s", true)) } }
            }
        } catch (e: Exception) { emptyList() }
        set(value) {
            val a = JSONArray()
            value.forEach { a.put(JSONObject().apply { put("u", it.url); put("t", it.title); put("s", it.selected) }) }
            sp.edit().putString("queue", a.toString()).apply()
        }

    /** Saved website rules by host. */
    var siteRules: Map<String, CrawlSettings>
        get() = try {
            val o = JSONObject(sp.getString("site_rules", "{}") ?: "{}")
            o.keys().asSequence().associateWith { CrawlSettings.fromJson(o.getString(it)) }
        } catch (e: Exception) { emptyMap() }
        set(value) {
            val o = JSONObject(); value.forEach { (k, v) -> o.put(k, v.toJson()) }
            sp.edit().putString("site_rules", o.toString()).apply()
        }

    /** What each site's content selector matched last time, so it can be found again after a redesign. */
    var fingerprints: Map<String, String>
        get() = try {
            val o = JSONObject(sp.getString("fingerprints", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (e: Exception) { emptyMap() }
        set(value) { sp.edit().putString("fingerprints", JSONObject(value as Map<*, *>).toString()).apply() }

    var format: OutputFormat
        get() = runCatching { OutputFormat.valueOf(sp.getString("format", "PDF")!!) }.getOrDefault(OutputFormat.PDF)
        set(value) { sp.edit().putString("format", value.name).apply() }

    var separateFiles: Boolean
        get() = sp.getBoolean("separate_files", false)
        set(value) { sp.edit().putBoolean("separate_files", value).apply() }

    var removeBuilt: Boolean
        get() = sp.getBoolean("remove_built", false)
        set(value) { sp.edit().putBoolean("remove_built", value).apply() }

    var recipes: List<CustomRecipe>
        get() = try {
            JSONArray(sp.getString("recipes", "[]")).let { a -> List(a.length()) { CustomRecipe.fromJson(a.getJSONObject(it)) } }
        } catch (e: Exception) { emptyList() }
        set(value) { sp.edit().putString("recipes", JSONArray().apply { value.forEach { put(it.toJson()) } }.toString()).apply() }

    var ai: AiSettings
        get() = AiSettings.fromJson(sp.getString("ai", null))
        set(value) { sp.edit().putString("ai", value.toJson()).apply() }
}
