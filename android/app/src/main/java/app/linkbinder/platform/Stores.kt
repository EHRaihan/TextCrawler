package app.linkbinder.platform

import android.content.Context
import app.linkbinder.model.PdfOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
) {
    enum class Status { DONE, FAILED, CANCELLED }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("time", time); put("title", title); put("links", JSONArray(links))
        put("status", status.name); put("message", message); put("pages", pages)
        put("pdfUri", pdfUri ?: ""); put("fileName", fileName ?: ""); put("log", JSONArray(log))
    }

    companion object {
        fun fromJson(o: JSONObject) = HistoryEntry(
            id = o.optLong("id"), time = o.optLong("time"), title = o.optString("title"),
            links = o.optJSONArray("links")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList(),
            status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.FAILED),
            message = o.optString("message"), pages = o.optInt("pages"),
            pdfUri = o.optString("pdfUri").ifEmpty { null }, fileName = o.optString("fileName").ifEmpty { null },
            log = o.optJSONArray("log")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList(),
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

/** PDF options and a few preferences. The PDF password is never written to disk. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("linkbinder", Context.MODE_PRIVATE)

    var options: PdfOptions
        get() = PdfOptions.fromJson(sp.getString("pdf_options", null))
        set(value) { sp.edit().putString("pdf_options", value.copy(password = "").toJson()).apply() }

    var keepHistory: Boolean
        get() = sp.getBoolean("keep_history", true)
        set(value) { sp.edit().putBoolean("keep_history", value).apply() }
}
