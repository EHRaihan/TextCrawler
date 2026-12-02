package app.linkbinder.engine

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.util.Collections
import java.util.IdentityHashMap

class SelectorException(message: String) : Exception(message)

/** User-supplied CSS selectors, or XPath when they start with "/", "(/" or "xpath:". */
object Selectors {
    fun isXPath(sel: String): Boolean {
        val s = sel.trim()
        return s.startsWith("xpath:", ignoreCase = true) || s.startsWith("/") || s.startsWith("./") ||
            s.startsWith("(/") || s.startsWith("(.")
    }

    fun select(root: Element, selector: String): Elements {
        val s = selector.trim()
        return try {
            if (isXPath(s)) root.selectXpath(if (s.startsWith("xpath:", true)) s.substring(6).trim() else s)
            else root.select(s)
        } catch (e: Exception) {
            throw SelectorException("Invalid selector '$selector': ${e.message}")
        }
    }

    /** [(absoluteUrl, label)] in document order, de-duplicated. */
    fun links(doc: Document, selector: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val seen = HashSet<String>()
        for (el in select(doc, selector)) {
            val anchors = if (el.tagName() == "a") listOf(el) else el.select("a[href]")
            for (a in anchors) {
                val u = Urls.absolutize(doc.location(), a.attr("href")) ?: continue
                if (seen.add(Urls.normalize(u))) out += u to a.text().trim().replace(Regex("\\s+"), " ")
            }
        }
        return out
    }

    /** Outermost matched elements only (nested matches dropped). */
    fun outermost(doc: Document, selector: String): List<Element> {
        val matches = select(doc, selector)
        val set: MutableSet<Element> = Collections.newSetFromMap(IdentityHashMap())
        set.addAll(matches)
        return matches.filter { m -> m.parents().none { it in set } }
    }
}
