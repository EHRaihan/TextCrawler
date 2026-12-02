package app.linkbinder.engine

import app.linkbinder.model.Block
import org.jsoup.nodes.Document
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Deterministic extraction from schema.org JSON-LD (<script type="application/ld+json">): recipe cards, Q&A pairs,
 * how-to steps, and the author/date of articles. No AI, no network.
 */
object Structured {
    class Result(val title: String, val blocks: List<Block>, val kind: String)

    /** Every JSON-LD node on the page, flattening @graph arrays and top-level lists. */
    fun nodes(doc: Document): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        fun add(v: Any?) {
            when (v) {
                is List<*> -> v.forEach(::add)
                is Map<*, *> -> {
                    val m = MiniJson.obj(v) ?: return
                    out += m
                    if (m["@graph"] != null) add(m["@graph"])
                }
            }
        }
        for (s in doc.select("script[type=application/ld+json]")) add(MiniJson.parse(s.data().trim()))
        return out
    }

    private fun types(n: Map<String, Any?>): Set<String> =
        MiniJson.list(n["@type"]).map { MiniJson.str(it).substringAfterLast('/').lowercase() }.toSet()

    private fun find(doc: Document, vararg type: String): Map<String, Any?>? =
        nodes(doc).firstOrNull { n -> types(n).any { it in type } }

    /** JSON-LD strings often carry HTML and entities ("can&#039;t"): decode to text, then escape for our blocks. */
    private fun esc(t: String) = Extractor.esc(org.jsoup.parser.Parser.unescapeEntities(Extractor.plain(t), false)
        .replace(Regex("\\s+"), " ").trim()
        // Recipe plugins leave empty or doubled brackets: "(, thinly sliced)", "((optional))".
        .replace(Regex("\\(\\s*,\\s*"), "(").replace(Regex("\\(\\(([^()]*)\\)\\)"), "($1)").replace(Regex("\\s+\\)"), ")"))

    /** "PT1H30M" -> "1 h 30 min". */
    fun duration(iso: String): String {
        val m = Regex("^P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?$", RegexOption.IGNORE_CASE).find(iso.trim())
            ?: return iso
        val (d, h, mi) = Triple(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0, m.groupValues[3].toIntOrNull() ?: 0)
        val hours = d * 24 + h + mi / 60
        val mins = mi % 60
        return listOfNotNull(if (hours > 0) "$hours h" else null, if (mins > 0) "$mins min" else null)
            .joinToString(" ").ifEmpty { iso }
    }

    // ------------------------------------------------------------ recipes
    private val FRACTIONS = mapOf('½' to 0.5, '⅓' to 1.0 / 3, '⅔' to 2.0 / 3, '¼' to 0.25, '¾' to 0.75, '⅛' to 0.125,
        '⅜' to 0.375, '⅝' to 0.625, '⅞' to 0.875, '⅕' to 0.2, '⅙' to 1.0 / 6)
    private val QTY = Regex("^\\s*(\\d+\\s+\\d+/\\d+|\\d+/\\d+|\\d+(?:[.,]\\d+)?\\s*[½⅓⅔¼¾⅛⅜⅝⅞⅕⅙]?|[½⅓⅔¼¾⅛⅜⅝⅞⅕⅙])" +
        "(?:\\s*(?:-|–|to)\\s*(\\d+(?:[.,]\\d+)?|\\d+/\\d+))?")

    private fun parseQty(t: String): Double? {
        val s = t.trim()
        FRACTIONS[s.lastOrNull()]?.let { f -> return (s.dropLast(1).trim().replace(',', '.').toDoubleOrNull() ?: 0.0) + f }
        if (' ' in s && '/' in s) { val (w, f) = s.split(Regex("\\s+"), 2); return (w.toDoubleOrNull() ?: 0.0) + (parseQty(f) ?: 0.0) }
        if ('/' in s) { val (a, b) = s.split('/'); return (a.toDoubleOrNull() ?: return null) / (b.toDoubleOrNull() ?: return null) }
        return s.replace(',', '.').toDoubleOrNull()
    }

    /** 0.5 -> "½", 1.25 -> "1 ¼", 2.0 -> "2", 0.4 -> "0.4". */
    fun formatQty(v: Double): String {
        val whole = v.toLong()
        val frac = v - whole
        val nice = listOf(0.0 to "", 0.25 to "¼", 1.0 / 3 to "⅓", 0.5 to "½", 2.0 / 3 to "⅔", 0.75 to "¾", 1.0 to "")
            .minBy { abs(it.first - frac) }
        if (abs(nice.first - frac) < 0.04) {
            val w = if (nice.first == 1.0) whole + 1 else whole
            return when {
                nice.second.isEmpty() -> "$w"
                w == 0L -> nice.second
                else -> "$w ${nice.second}"
            }
        }
        return ((v * 10).roundToInt() / 10.0).toString().removeSuffix(".0")
    }

    /** Multiplies the leading quantity of an ingredient line ("1 ½ cups flour" × 2 -> "3 cups flour"). */
    fun scaleIngredient(line: String, factor: Double): String {
        if (factor == 1.0) return line
        val m = QTY.find(line) ?: return line
        val a = parseQty(m.groupValues[1]) ?: return line
        val b = m.groupValues[2].takeIf { it.isNotEmpty() }?.let(::parseQty)
        val scaled = formatQty(a * factor) + (b?.let { "–" + formatQty(it * factor) } ?: "")
        return scaled + line.substring(m.range.last + 1).let { if (it.startsWith(" ") || it.isEmpty()) it else " $it" }
    }

    fun recipe(doc: Document, scale: Double = 1.0): Result? {
        val r = find(doc, "recipe") ?: return null
        val ingredients = MiniJson.list(r["recipeIngredient"] ?: r["ingredients"]).map { MiniJson.str(it).trim() }.filter { it.isNotEmpty() }
        val steps = mutableListOf<Pair<String?, String>>()   // (section, step)
        fun addSteps(v: Any?, section: String?) {
            for (s in MiniJson.list(v)) {
                val m = MiniJson.obj(s)
                when {
                    m == null -> MiniJson.str(s).split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { steps += section to it }
                    "howtosection" in types(m) -> addSteps(m["itemListElement"], MiniJson.str(m["name"]).ifEmpty { null })
                    else -> MiniJson.str(m["text"] ?: m["name"]).trim().takeIf { it.isNotEmpty() }?.let { steps += section to it }
                }
            }
        }
        addSteps(r["recipeInstructions"], null)
        if (ingredients.isEmpty() && steps.isEmpty()) return null

        val title = MiniJson.str(r["name"]).ifEmpty { doc.title() }
        val blocks = mutableListOf<Block>()
        MiniJson.str(r["description"]).takeIf { it.isNotBlank() }?.let { blocks += Block(Block.Kind.P, "<i>${esc(it)}</i>") }
        val facts = buildList {
            MiniJson.str(r["prepTime"]).takeIf { it.isNotBlank() }?.let { add("<b>Prep</b> ${esc(duration(it))}") }
            MiniJson.str(r["cookTime"]).takeIf { it.isNotBlank() }?.let { add("<b>Cook</b> ${esc(duration(it))}") }
            MiniJson.str(r["totalTime"]).takeIf { it.isNotBlank() }?.let { add("<b>Total</b> ${esc(duration(it))}") }
            val yields = MiniJson.list(r["recipeYield"]).map { MiniJson.str(it) }.filter { it.isNotBlank() }
            yields.maxByOrNull { it.length }?.let { raw ->
                val y = raw.trim().replace(Regex("^(makes|serves|yields?|servings?)[:\\s]+", RegexOption.IGNORE_CASE), "")
                add("<b>Makes</b> ${esc(if (scale != 1.0) scaleIngredient(y, scale) else y)}" + if (scale != 1.0) " (×${formatQty(scale)})" else "")
            }
        }
        if (facts.isNotEmpty()) blocks += Block(Block.Kind.BOX, facts.joinToString(" &nbsp;·&nbsp; "), marker = "At a glance")
        if (ingredients.isNotEmpty()) {
            blocks += Block(Block.Kind.H, "Ingredients" + if (scale != 1.0) " (×${formatQty(scale)})" else "", 2)
            ingredients.forEach { blocks += Block(Block.Kind.LI, esc(scaleIngredient(org.jsoup.parser.Parser.unescapeEntities(Extractor.plain(it), false), scale)), marker = "☐") }
        }
        if (steps.isNotEmpty()) {
            blocks += Block(Block.Kind.H, "Method", 2)
            var section: String? = null
            var n = 0
            for ((sec, step) in steps) {
                if (sec != section) { section = sec; if (sec != null) blocks += Block(Block.Kind.H, esc(sec), 3) }
                n++
                blocks += Block(Block.Kind.LI, esc(step), marker = "$n.")
            }
        }
        MiniJson.obj(r["nutrition"])?.let { nut ->
            val items = nut.filterKeys { !it.startsWith("@") }.mapNotNull { (k, v) ->
                val value = MiniJson.str(v).trim()
                if (value.isEmpty()) null else k.removeSuffix("Content").replace(Regex("([a-z])([A-Z])"), "$1 $2")
                    .replaceFirstChar { it.uppercase() } + ": " + value
            }
            if (items.isNotEmpty()) {
                blocks += Block(Block.Kind.H, "Nutrition", 3)
                blocks += Block(Block.Kind.P, esc(items.joinToString(" · ")))
            }
        }
        return Result(Extractor.plain(title), blocks, "recipe")
    }

    // ------------------------------------------------------------ FAQ / Q&A and HowTo
    fun faq(doc: Document): Result? {
        val pairs = mutableListOf<Pair<String, String>>()
        for (n in nodes(doc)) {
            val t = types(n)
            val questions = when {
                "faqpage" in t -> MiniJson.list(n["mainEntity"])
                "qapage" in t -> MiniJson.list(n["mainEntity"])
                else -> continue
            }
            for (q in questions) {
                val qm = MiniJson.obj(q) ?: continue
                val name = MiniJson.str(qm["name"]).ifEmpty { MiniJson.str(qm["text"]) }
                val ans = MiniJson.obj(qm["acceptedAnswer"]) ?: MiniJson.obj(MiniJson.list(qm["suggestedAnswer"]).firstOrNull())
                val text = MiniJson.str(ans?.get("text"))
                if (name.isNotBlank() && text.isNotBlank()) pairs += name to text
            }
        }
        if (pairs.size < 2) return null
        val blocks = pairs.flatMap { (q, a) ->
            listOf(Block(Block.Kind.H, esc(q), 3)) + Jsoupish.paragraphs(a).map { Block(Block.Kind.P, esc(it)) }
        }
        return Result(doc.title(), blocks, "Q&A")
    }

    fun howTo(doc: Document): Result? {
        val h = find(doc, "howto") ?: return null
        val blocks = mutableListOf<Block>()
        MiniJson.str(h["description"]).takeIf { it.isNotBlank() }?.let { blocks += Block(Block.Kind.P, esc(it)) }
        MiniJson.str(h["totalTime"]).takeIf { it.isNotBlank() }?.let { blocks += Block(Block.Kind.BOX, "<b>Total time</b> ${esc(duration(it))}", marker = "At a glance") }
        for ((key, label) in listOf("tool" to "Tools", "supply" to "Supplies")) {
            val items = MiniJson.list(h[key]).map { MiniJson.str(it) }.filter { it.isNotBlank() }
            if (items.isNotEmpty()) { blocks += Block(Block.Kind.H, label, 2); items.forEach { blocks += Block(Block.Kind.LI, esc(it), marker = "•") } }
        }
        val steps = mutableListOf<String>()
        fun add(v: Any?) {
            for (s in MiniJson.list(v)) {
                val m = MiniJson.obj(s)
                if (m != null && "howtosection" in types(m)) add(m["itemListElement"])
                else MiniJson.str(m?.get("text") ?: m?.get("name") ?: s).trim().takeIf { it.isNotEmpty() }?.let { steps += it }
            }
        }
        add(h["step"])
        if (steps.isEmpty()) return null
        blocks += Block(Block.Kind.H, "Steps", 2)
        steps.forEachIndexed { i, s -> blocks += Block(Block.Kind.LI, esc(s), marker = "${i + 1}.") }
        return Result(MiniJson.str(h["name"]).ifEmpty { doc.title() }, blocks, "how-to")
    }

    /** "By Jane Doe · 3 March 2024" from Article/BlogPosting/NewsArticle JSON-LD, or meta tags. */
    fun byline(doc: Document): String {
        val a = find(doc, "article", "blogposting", "newsarticle", "techarticle", "scholarlyarticle", "report")
        val author = a?.let { MiniJson.list(it["author"]).map { x -> MiniJson.str(x) }.filter { s -> s.isNotBlank() }.joinToString(", ") }
            ?.ifBlank { null } ?: doc.selectFirst("meta[name=author]")?.attr("content")?.trim()?.ifBlank { null }
        val date = (a?.let { MiniJson.str(it["datePublished"]) }?.ifBlank { null }
            ?: doc.selectFirst("meta[property=article:published_time]")?.attr("content"))?.take(10)?.ifBlank { null }
        return listOfNotNull(author?.let { "By ${Extractor.plain(it).take(80)}" }, date).joinToString(" · ")
    }
}

/** Splits HTML/plain answer text into paragraphs. */
internal object Jsoupish {
    fun paragraphs(html: String): List<String> =
        org.jsoup.Jsoup.parse(html).body().let { b ->
            val ps = b.select("p, li").map { it.text().trim() }.filter { it.isNotEmpty() }
            ps.ifEmpty { listOf(b.text().trim()).filter { it.isNotEmpty() } }
        }
}
