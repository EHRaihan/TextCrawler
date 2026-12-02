package app.linkbinder.engine

/**
 * Minimal robots.txt rules (RFC 9309): groups for "*" or our own agent, Allow/Disallow with
 * '*' wildcards and '$' end anchors, longest match wins, Allow wins ties.
 */
class Robots private constructor(private val rules: List<Pair<Boolean, Regex>>, private val lengths: List<Int>) {

    fun allows(pathAndQuery: String): Boolean {
        var best = -1
        var allowed = true
        for ((i, rule) in rules.withIndex()) {
            val (allow, re) = rule
            if (re.containsMatchIn(pathAndQuery)) {
                val len = lengths[i]
                if (len > best || (len == best && allow)) { best = len; allowed = allow }
            }
        }
        return allowed
    }

    companion object {
        private const val AGENT = "linkbinder"

        private fun toRegex(pattern: String): Regex {
            val anchored = pattern.endsWith("$")
            val body = if (anchored) pattern.dropLast(1) else pattern
            val re = body.split("*").joinToString(".*") { Regex.escape(it) }
            return Regex("^" + re + if (anchored) "$" else "")
        }

        fun parse(text: String): Robots {
            data class Group(val agents: MutableList<String> = mutableListOf(), val rules: MutableList<Pair<Boolean, String>> = mutableListOf())
            val groups = mutableListOf<Group>()
            var current: Group? = null
            var lastWasAgent = false
            for (raw in text.lineSequence()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                val key = line.substringBefore(':').trim().lowercase()
                val value = line.substringAfter(':', "").trim()
                when (key) {
                    "user-agent" -> {
                        if (current == null || !lastWasAgent) { current = Group(); groups += current }
                        current.agents += value.lowercase()
                        lastWasAgent = true
                    }
                    "allow", "disallow" -> {
                        lastWasAgent = false
                        val g = current ?: continue
                        if (value.isNotEmpty()) g.rules += (key == "allow") to value
                    }
                    else -> lastWasAgent = false
                }
            }
            val mine = groups.filter { g -> g.agents.any { it != "*" && AGENT.contains(it) } }
            val chosen = mine.ifEmpty { groups.filter { "*" in it.agents } }
            val rules = chosen.flatMap { it.rules }
            return Robots(rules.map { (allow, p) -> allow to toRegex(p) }, rules.map { it.second.length })
        }

        val ALLOW_ALL = Robots(emptyList(), emptyList())
    }
}
