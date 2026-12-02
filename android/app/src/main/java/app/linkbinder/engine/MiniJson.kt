package app.linkbinder.engine

/**
 * A small, forgiving JSON reader for the engine (JSON-LD blocks, Reddit's .json). Pure Kotlin so it also runs in
 * JVM unit tests, where Android's org.json is only a stub. Objects become Map<String, Any?>, arrays List<Any?>,
 * numbers Double, plus String / Boolean / null.
 */
object MiniJson {
    fun parse(text: String): Any? = try { Reader(text).run { val v = value(); v } } catch (e: Exception) { null }

    private class Reader(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalStateException("eof")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalStateException("bad char $c")
            }
        }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = str(); ws()
                if (s[i] != ':') throw IllegalStateException("colon"); i++
                m[k] = value(); ws()
                when (s[i]) { ',' -> i++; '}' -> { i++; return m }; else -> throw IllegalStateException("obj") }
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++; ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l += value(); ws()
                when (s[i]) { ',' -> i++; ']' -> { i++; return l }; else -> throw IllegalStateException("arr") }
            }
        }
        fun str(): String {
            if (s[i] != '"') throw IllegalStateException("quote")
            i++
            val sb = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDouble()
        }
    }

    // ------------------------------------------------------------ small helpers for walking parsed JSON
    @Suppress("UNCHECKED_CAST")
    fun obj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>
    fun list(v: Any?): List<Any?> = when (v) { null -> emptyList(); is List<*> -> v; else -> listOf(v) }
    fun str(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        is Double -> if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else v.toString()
        is Map<*, *> -> (v["name"] ?: v["text"] ?: v["@value"])?.let { str(it) } ?: ""
        is List<*> -> v.joinToString(", ") { str(it) }.trim(',', ' ')
        else -> v.toString()
    }
}
