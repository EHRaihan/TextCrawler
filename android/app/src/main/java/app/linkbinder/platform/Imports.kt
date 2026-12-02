package app.linkbinder.platform

import android.content.Context
import android.net.Uri
import app.linkbinder.engine.LOCAL_HOST
import app.linkbinder.engine.Urls
import app.linkbinder.model.QueueItem
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.zip.ZipInputStream

/**
 * Imports files into the queue: link lists (.txt, .csv incl. Pocket exports, browser bookmarks.html, Markdown) become
 * links; saved web pages (.html) and HTML exports (.zip, e.g. Notion) become local pages that are read like web pages,
 * with links between them kept working.
 */
object Imports {
    private const val MAX_ZIP_FILES = 500
    private const val MAX_ZIP_BYTES = 80L * 1024 * 1024

    class Result(val items: List<QueueItem>, val message: String)

    private fun root(context: Context) = File(context.filesDir, "imports").apply { mkdirs() }

    /** The stored HTML behind a https://local.linkbinder/... URL, or null. */
    fun localHtml(context: Context, url: String): String? {
        if (Urls.hostKey(url) != LOCAL_HOST) return null
        val rel = URLDecoder.decode(Urls.pathQuery(url).substringBefore('?').trimStart('/'), "UTF-8")
        if (".." in rel) return null
        val f = File(root(context), rel)
        return if (f.isFile) f.readText() else null
    }

    private fun localUrl(id: String, rel: String) =
        "https://$LOCAL_HOST/$id/" + rel.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun looksLikeLinkList(html: String): Boolean {
        if ("NETSCAPE-Bookmark-file" in html.take(2000)) return true
        val links = Regex("<a\\s[^>]*href", RegexOption.IGNORE_CASE).findAll(html).count()
        val text = html.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").length
        return links >= 10 && text / links < 80
    }

    private fun titleOf(html: String) =
        Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)
            ?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim() ?: ""

    fun import(context: Context, uri: Uri): Result {
        val name = Files.displayName(context, uri) ?: "import"
        val ext = name.substringAfterLast('.', "").lowercase()
        val resolver = context.contentResolver
        return when (ext) {
            "zip" -> importZip(context, uri, name)
            "html", "htm", "xhtml" -> {
                val html = resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return Result(emptyList(), "Couldn't read $name")
                if (looksLikeLinkList(html)) links(html, name)
                else {
                    val id = "f" + System.currentTimeMillis()
                    File(root(context), "$id/$name").apply { parentFile?.mkdirs(); writeText(html) }
                    Result(listOf(QueueItem(localUrl(id, name), titleOf(html))), "Added the page “${titleOf(html).ifBlank { name }}”")
                }
            }
            else -> {
                val text = resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return Result(emptyList(), "Couldn't read $name")
                links(text, name)
            }
        }
    }

    private fun links(text: String, name: String): Result {
        // Pocket CSV: title,url,... — keep titles when the columns are there.
        val lines = text.lines()
        val header = lines.firstOrNull()?.lowercase()?.split(',')?.map { it.trim('"', ' ') } ?: emptyList()
        val urlCol = header.indexOfFirst { it == "url" || it == "given_url" || it == "resolved_url" }
        val titleCol = header.indexOfFirst { it == "title" || it == "given_title" || it == "resolved_title" }
        if (urlCol >= 0) {
            val items = lines.drop(1).mapNotNull { line ->
                val cols = csv(line)
                val u = cols.getOrNull(urlCol)?.let { Urls.extractLinks(it).firstOrNull() } ?: return@mapNotNull null
                QueueItem(u, cols.getOrNull(titleCol)?.takeIf { titleCol >= 0 && it != u } ?: "")
            }.distinctBy { Urls.normalize(it.url) }
            return Result(items, "Found ${items.size} link(s) in $name")
        }
        val urls = Urls.extractLinks(text)
        return Result(urls.map { QueueItem(it) }, if (urls.isEmpty()) "No links found in $name" else "Found ${urls.size} link(s) in $name")
    }

    private fun csv(line: String): List<String> {
        val out = mutableListOf<String>(); val sb = StringBuilder(); var q = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && q && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                c == ',' && !q -> { out += sb.toString(); sb.setLength(0) }
                else -> sb.append(c)
            }
            i++
        }
        out += sb.toString()
        return out
    }

    private fun importZip(context: Context, uri: Uri, name: String): Result {
        val id = "z" + System.currentTimeMillis()
        val dir = File(root(context), id)
        val pages = mutableListOf<Pair<String, String>>()   // rel path, title
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val rel = e.name.replace('\\', '/').trimStart('/')
                    if (e.isDirectory || ".." in rel || rel.startsWith("__MACOSX")) continue
                    val lower = rel.lowercase()
                    if (!(lower.endsWith(".html") || lower.endsWith(".htm"))) continue
                    if (pages.size >= MAX_ZIP_FILES || total > MAX_ZIP_BYTES) break
                    val bytes = z.readBytes()
                    total += bytes.size
                    val f = File(dir, rel).apply { parentFile?.mkdirs() }
                    f.writeBytes(bytes)
                    pages += rel to titleOf(bytes.toString(Charsets.UTF_8))
                }
            }
        } ?: return Result(emptyList(), "Couldn't read $name")
        if (pages.isEmpty()) return Result(emptyList(), "No .html pages inside $name")
        // Index pages first, then by folder depth and name (Notion: parent page before its sub-pages).
        val ordered = pages.sortedWith(compareBy<Pair<String, String>>({ !it.first.substringAfterLast('/').lowercase().startsWith("index") },
            { it.first.count { c -> c == '/' } }, { it.first.lowercase() }))
        return Result(ordered.map { (rel, title) -> QueueItem(localUrl(id, rel), title) }, "Added ${pages.size} page(s) from $name")
    }

    /** Removes imported files no longer in the queue or in a recent build. */
    fun cleanup(context: Context, keepUrls: Collection<String>) {
        val keepIds = keepUrls.filter { Urls.hostKey(it) == LOCAL_HOST }.map { Urls.pathQuery(it).trimStart('/').substringBefore('/') }.toSet()
        root(context).listFiles()?.filter { it.name !in keepIds && System.currentTimeMillis() - it.lastModified() > 7L * 24 * 3600 * 1000 }
            ?.forEach { it.deleteRecursively() }
    }
}
