package app.linkbinder.export

import app.linkbinder.engine.Extractor
import app.linkbinder.engine.Urls
import app.linkbinder.model.Block
import app.linkbinder.model.ItemResult
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What every export needs besides the pages themselves. */
data class ExportMeta(
    val title: String,
    val author: String = "",
    val showSource: Boolean = true,
    val captureDate: Boolean = false,
    val capturedAt: Date = Date(),
)

/** Downloaded (already compressed) images by URL; the exporters only write what they're given. */
typealias ImageBytes = Map<String, ByteArray>

private fun isoDate(d: Date) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d)
private fun longDate(d: Date) = SimpleDateFormat("d MMMM yyyy", Locale.US).format(d)

fun wordCount(items: List<ItemResult>): Int = items.sumOf { item ->
    item.parts.sumOf { p -> p.blocks.sumOf { b -> if (b.kind == Block.Kind.IMG) 0 else Extractor.plain(b.html).split(Regex("\\s+")).count { it.isNotBlank() } } }
}

/** Rough LLM token estimate for English text (~0.75 words per token). */
fun tokenEstimate(words: Int): Int = (words / 0.75).toInt()

fun slug(text: String, max: Int = 50): String =
    text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(max).trim('-').ifEmpty { "page" }

/** File-name friendly version of a title ("LearnCpp Ch 1–5" -> "LearnCpp_Ch_1-5"). */
fun fileBase(text: String): String =
    text.replace(Regex("[–—]"), "-").replace("+", " and ").replace("&", " and ").replace(Regex("[^\\w\\- ]+"), "").trim().replace(Regex("\\s+"), "_").take(60).ifEmpty { "LinkBinder" }

private fun imageExt(bytes: ByteArray): String = when {
    bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "png"
    bytes.size > 3 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "gif"
    bytes.size > 11 && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
    else -> "jpg"
}

/** Assigns stable file names (img_001.jpg…) to the images actually used. */
private class ImageNames(images: ImageBytes, items: List<ItemResult>) {
    val names = LinkedHashMap<String, String>()
    init {
        var n = 0
        for (b in items.flatMap { it.parts }.flatMap { it.blocks }) if (b.kind == Block.Kind.IMG) {
            val bytes = images[b.html] ?: continue
            if (b.html !in names) names[b.html] = "img_%03d.%s".format(++n, imageExt(bytes))
        }
    }
}

// ================================================================== Markdown
object MarkdownExporter {
    private val ENT = mapOf("&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&nbsp;" to " ")

    private fun unescape(t: String): String { var s = t; ENT.forEach { (k, v) -> s = s.replace(k, v) }; return s }

    /** Our inline HTML -> Markdown. */
    fun inline(html: String): String {
        var t = html
        t = t.replace(Regex("<a href=\"([^\"]*)\">(.*?)</a>")) { "[${it.groupValues[2]}](${unescape(it.groupValues[1])})" }
        t = t.replace(Regex("</?b>"), "**").replace(Regex("</?i>"), "*").replace(Regex("</?s>"), "~~")
        t = t.replace("<br>", "  \n").replace(Regex("<[^>]+>"), "")
        return unescape(t).replace("**  **", "").trim()
    }

    private fun blocks(sb: StringBuilder, blocks: List<Block>, headingShift: Int, images: Map<String, String>) {
        var lastList = false
        for (b in blocks) {
            val isList = b.kind == Block.Kind.LI
            if (lastList && !isList) sb.append('\n')
            when (b.kind) {
                Block.Kind.P -> sb.append(inline(b.html)).append("\n\n")
                Block.Kind.H -> sb.append("#".repeat((b.level - 1 + headingShift).coerceIn(1, 6))).append(' ')
                    .append(Extractor.plain(b.html).trim()).append("\n\n")
                Block.Kind.LI -> {
                    val indent = "  ".repeat(b.level)
                    val bullet = when {
                        b.marker == "☐" -> "- [ ]"
                        b.marker.endsWith(".") && b.marker.dropLast(1).all { it.isDigit() } -> b.marker
                        else -> "-"
                    }
                    sb.append(indent).append(bullet).append(' ').append(inline(b.html).replace("\n", "\n$indent  ")).append('\n')
                }
                Block.Kind.QUOTE -> sb.append(inline(b.html).lines().joinToString("\n") { "> $it" }).append("\n\n")
                Block.Kind.PRE -> sb.append("```\n").append(Extractor.plain(b.html).trimEnd()).append("\n```\n\n")
                Block.Kind.HR -> sb.append("---\n\n")
                Block.Kind.IMG -> {
                    val path = images[b.html]?.let { "./_assets/$it" } ?: b.html
                    sb.append("![").append(b.marker.replace(Regex("[\\[\\]]"), "")).append("](").append(path).append(")\n\n")
                }
                Block.Kind.CAPTION -> sb.append('*').append(Extractor.plain(b.html).trim()).append("*\n\n")
                Block.Kind.COMMENT -> {
                    val q = ">".repeat(b.level + 1) + " "
                    sb.append(q).append("**").append(b.marker).append("**\n")
                    inline(b.html).lines().forEach { sb.append(q).append(it).append('\n') }
                    sb.append('\n')
                }
                Block.Kind.BOX -> sb.append("> **").append(b.marker.ifEmpty { "Note" }).append(":** ").append(inline(b.html)).append("\n\n")
            }
            lastList = isList
        }
        if (lastList) sb.append('\n')
    }

    private fun yaml(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun item(sb: StringBuilder, item: ItemResult, level: Int, meta: ExportMeta, images: Map<String, String>) {
        sb.append("#".repeat(level)).append(' ').append(item.title.trim()).append("\n\n")
        val sub = buildList {
            if (item.byline.isNotBlank()) add(item.byline)
            if (meta.showSource) add("Source: <${item.url}>")
            if (meta.captureDate) add("Captured ${longDate(meta.capturedAt)}")
        }
        if (sub.isNotEmpty()) sb.append('*').append(sub.joinToString(" · ")).append("*\n\n")
        if (item.error != null) { sb.append("*This link could not be retrieved: ${item.error}*\n\n"); return }
        val multi = item.parts.size > 1
        for (p in item.parts) {
            if (multi) sb.append("#".repeat(level + 1)).append(' ').append(if (p.isIntro) "Introduction" else p.title.trim()).append("\n\n")
            if (p.error != null) sb.append("*This part could not be retrieved: ${p.error}*\n\n")
            blocks(sb, p.blocks, if (multi) level + 1 else level, images)
        }
    }

    /** One Markdown document with everything (front matter for the whole collection). */
    fun single(items: List<ItemResult>, meta: ExportMeta, images: ImageBytes = emptyMap()): String {
        val names = ImageNames(images, items).names
        val sb = StringBuilder()
        sb.append("---\n").append("title: ").append(yaml(meta.title)).append('\n')
        if (meta.author.isNotBlank()) sb.append("author: ").append(yaml(meta.author)).append('\n')
        sb.append("captured_at: ").append(isoDate(meta.capturedAt)).append('\n')
        sb.append("word_count: ").append(wordCount(items)).append('\n')
        sb.append("sources:\n"); items.forEach { sb.append("  - ").append(it.url).append('\n') }
        sb.append("---\n\n# ").append(meta.title).append("\n\n")
        items.forEach { item(sb, it, 2, meta, names) }
        return sb.toString().replace(Regex("\n{3,}"), "\n\n")
    }

    /** One file per link (NN-title.md, each with front matter); used for "Split by chapter" and RAG tools. */
    fun perItem(items: List<ItemResult>, meta: ExportMeta, images: ImageBytes = emptyMap()): List<Pair<String, String>> {
        val names = ImageNames(images, items).names
        return items.mapIndexed { i, it ->
            val sb = StringBuilder("---\n")
            sb.append("title: ").append(yaml(it.title)).append('\n')
            sb.append("source_url: ").append(it.url).append('\n')
            sb.append("captured_at: ").append(isoDate(meta.capturedAt)).append('\n')
            sb.append("word_count: ").append(wordCount(listOf(it))).append('\n')
            sb.append("---\n\n")
            item(sb, it, 1, meta, names)
            "%02d-%s.md".format(i + 1, slug(it.title)) to sb.toString().replace(Regex("\n{3,}"), "\n\n")
        }
    }

    /** True when the export should be a .zip (several files, or images to bundle). */
    fun needsZip(items: List<ItemResult>, split: Boolean, images: ImageBytes) =
        split || ImageNames(images, items).names.isNotEmpty()

    /** A .zip with the Markdown file(s) and an _assets/ folder (Obsidian/Logseq-ready). */
    fun zip(items: List<ItemResult>, meta: ExportMeta, split: Boolean, images: ImageBytes, out: OutputStream) {
        val names = ImageNames(images, items).names
        ZipOutputStream(out).use { z ->
            val files = if (split) perItem(items, meta, images) else listOf(fileBase(meta.title) + ".md" to single(items, meta, images))
            for ((name, text) in files) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
            for ((url, name) in names) { z.putNextEntry(ZipEntry("_assets/$name")); z.write(images.getValue(url)); z.closeEntry() }
        }
    }
}

// ================================================================== EPUB 3
object EpubExporter {
    private fun x(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** Our inline HTML is already escaped; make it valid XHTML. */
    private fun xhtml(html: String) = html.replace("<br>", "<br/>").replace("&nbsp;", "&#160;")
        .replace(Regex("&(?!(amp|lt|gt|quot|#\\d+|#x[0-9a-fA-F]+);)"), "&amp;")

    private fun body(blocks: List<Block>, shift: Int, images: Map<String, String>, links: Map<String, String>): String {
        val sb = StringBuilder()
        var openList: String? = null
        fun closeList() { openList?.let { sb.append("</$it>\n") }; openList = null }
        for (b in blocks) {
            if (b.kind != Block.Kind.LI) closeList()
            var h = xhtml(b.html).replace(Regex("<a href=\"([^\"]*)\">")) { m ->
                val target = links[Urls.normalize(m.groupValues[1].replace("&amp;", "&"))]
                "<a href=\"${target ?: m.groupValues[1]}\">"
            }
            when (b.kind) {
                Block.Kind.P -> sb.append("<p>").append(h).append("</p>\n")
                Block.Kind.H -> { val l = (b.level + shift).coerceIn(2, 6); sb.append("<h$l>").append(h).append("</h$l>\n") }
                Block.Kind.LI -> {
                    val tag = if (b.marker.endsWith(".")) "ol" else "ul"
                    if (openList != tag) { closeList(); sb.append(if (b.marker == "☐") "<ul class=\"check\">\n" else "<$tag>\n"); openList = tag }
                    if (b.marker == "☐") h = "☐ $h"
                    sb.append("<li>").append(h).append("</li>\n")
                }
                Block.Kind.QUOTE -> sb.append("<blockquote><p>").append(h).append("</p></blockquote>\n")
                Block.Kind.PRE -> sb.append("<pre><code>").append(xhtml(b.html)).append("</code></pre>\n")
                Block.Kind.HR -> sb.append("<hr/>\n")
                Block.Kind.IMG -> images[b.html]?.let { sb.append("<figure><img src=\"images/$it\" alt=\"${x(b.marker)}\"/></figure>\n") }
                Block.Kind.CAPTION -> sb.append("<p class=\"caption\">").append(h).append("</p>\n")
                Block.Kind.COMMENT -> sb.append("<div class=\"comment\" style=\"margin-left:${b.level * 12}px\"><p class=\"meta\">")
                    .append(x(b.marker)).append("</p><p>").append(h).append("</p></div>\n")
                Block.Kind.BOX -> sb.append("<div class=\"box\"><p><b>").append(x(b.marker)).append("</b></p><p>").append(h).append("</p></div>\n")
            }
        }
        closeList()
        return sb.toString()
    }

    private const val CSS = """body{font-family:serif;line-height:1.5;margin:0 4%}h1,h2,h3{font-family:sans-serif;line-height:1.2}
.source{font-size:.8em;color:#555}pre{background:#f2f2f2;padding:.6em;white-space:pre-wrap;font-size:.85em}
blockquote{margin-left:1.2em;font-style:italic}figure{margin:1em 0;text-align:center}img{max-width:100%}
.caption{font-size:.85em;font-style:italic;text-align:center}.comment{border-left:2px solid #ccc;padding-left:.6em;margin-top:.6em}
.meta{font-size:.8em;color:#555;margin:0}.box{border:1px solid #ccc;padding:.4em .8em;margin:1em 0}ul.check{list-style:none;padding-left:.5em}"""

    fun write(items: List<ItemResult>, meta: ExportMeta, images: ImageBytes, out: OutputStream) {
        val names = ImageNames(images, items).names
        val id = "urn:uuid:" + UUID.randomUUID()
        // Internal links: any link to a page that's in this book jumps to it.
        val links = HashMap<String, String>()
        items.forEachIndexed { i, it ->
            links[Urls.normalize(it.url)] = "chap_${i + 1}.xhtml"
            it.parts.forEachIndexed { j, p -> links.putIfAbsent(Urls.normalize(p.url), "chap_${i + 1}.xhtml#p$j") }
        }
        val chapters = items.mapIndexed { i, item ->
            val sb = StringBuilder()
            sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<!DOCTYPE html>\n<html xmlns=\"http://www.w3.org/1999/xhtml\" ")
                .append("xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>").append(x(item.title))
                .append("</title><link rel=\"stylesheet\" href=\"style.css\"/></head><body>\n")
            sb.append("<h1>").append(x(item.title)).append("</h1>\n")
            val sub = buildList {
                if (item.byline.isNotBlank()) add(x(item.byline))
                if (meta.showSource) add("<a href=\"${x(item.url)}\">${x(item.url)}</a>")
                if (meta.captureDate) add("Captured ${longDate(meta.capturedAt)}")
            }
            if (sub.isNotEmpty()) sb.append("<p class=\"source\">").append(sub.joinToString(" · ")).append("</p>\n")
            if (item.error != null) sb.append("<p><i>This link could not be retrieved: ${x(item.error ?: "")}</i></p>\n")
            val multi = item.parts.size > 1
            item.parts.forEachIndexed { j, p ->
                if (multi) sb.append("<h2 id=\"p$j\">").append(x(if (p.isIntro) "Introduction" else p.title)).append("</h2>\n")
                else sb.append("<span id=\"p$j\"></span>")
                if (p.error != null) sb.append("<p><i>This part could not be retrieved: ${x(p.error)}</i></p>\n")
                sb.append(body(p.blocks, if (multi) 1 else 0, names, links))
            }
            sb.append("</body></html>\n")
            "chap_${i + 1}.xhtml" to sb.toString()
        }
        val nav = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<!DOCTYPE html>\n<html xmlns=\"http://www.w3.org/1999/xhtml\" " +
            "xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>Contents</title></head><body>\n<nav epub:type=\"toc\" id=\"toc\"><h1>Contents</h1><ol>\n")
        items.forEachIndexed { i, item ->
            nav.append("<li><a href=\"chap_${i + 1}.xhtml\">").append(x(item.title)).append("</a>")
            if (item.parts.size > 1) {
                nav.append("<ol>")
                item.parts.forEachIndexed { j, p -> nav.append("<li><a href=\"chap_${i + 1}.xhtml#p$j\">").append(x(if (p.isIntro) "Introduction" else p.title)).append("</a></li>") }
                nav.append("</ol>")
            }
            nav.append("</li>\n")
        }
        nav.append("</ol></nav></body></html>\n")

        val mediaType = mapOf("jpg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp")
        val opf = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"id\">\n<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
        opf.append("<dc:identifier id=\"id\">$id</dc:identifier>\n<dc:title>${x(meta.title)}</dc:title>\n<dc:language>en</dc:language>\n")
        if (meta.author.isNotBlank()) opf.append("<dc:creator>${x(meta.author)}</dc:creator>\n")
        opf.append("<meta property=\"dcterms:modified\">${SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(meta.capturedAt)}</meta>\n</metadata>\n<manifest>\n")
        opf.append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>\n")
        chapters.forEachIndexed { i, (name, _) -> opf.append("<item id=\"c${i + 1}\" href=\"$name\" media-type=\"application/xhtml+xml\"/>\n") }
        names.values.forEachIndexed { i, n -> opf.append("<item id=\"i${i + 1}\" href=\"images/$n\" media-type=\"${mediaType[n.substringAfterLast('.')]}\"/>\n") }
        opf.append("</manifest>\n<spine>\n<itemref idref=\"nav\"/>\n")
        chapters.indices.forEach { opf.append("<itemref idref=\"c${it + 1}\"/>\n") }
        opf.append("</spine>\n</package>\n")

        ZipOutputStream(out).use { z ->
            val mimetype = "application/epub+zip".toByteArray()
            z.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mimetype.size.toLong(); compressedSize = size
                crc = CRC32().apply { update(mimetype) }.value
            })
            z.write(mimetype); z.closeEntry()
            fun put(name: String, data: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
            put("META-INF/container.xml", ("<?xml version=\"1.0\"?>\n<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">" +
                "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").toByteArray())
            put("OEBPS/content.opf", opf.toString().toByteArray())
            put("OEBPS/nav.xhtml", nav.toString().toByteArray())
            put("OEBPS/style.css", CSS.toByteArray())
            chapters.forEach { (name, text) -> put("OEBPS/$name", text.toByteArray()) }
            names.forEach { (url, n) -> put("OEBPS/images/$n", images.getValue(url)) }
        }
    }

    fun bytes(items: List<ItemResult>, meta: ExportMeta, images: ImageBytes = emptyMap()): ByteArray =
        ByteArrayOutputStream().also { write(items, meta, images, it) }.toByteArray()
}
