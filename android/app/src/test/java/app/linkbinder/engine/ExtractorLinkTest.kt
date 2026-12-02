package app.linkbinder.engine

import org.jsoup.Jsoup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web links inside the body text are kept (absolute) so the PDF can make them clickable. */
class ExtractorLinkTest {
    @Test fun keepsAbsoluteWebLinks() {
        val filler = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt. ".repeat(4)
        val html = """<html><head><title>Links</title></head><body><article><h1>Links</h1>
            <p>$filler See <a href="../guide/intro.html">the intro</a> and <a href="https://other.org/x?a=1&amp;b=2">another site</a>.
            Footnote<a href="#cite-1">[1]</a> and <a href="javascript:void(0)">menu</a>.</p></article></body></html>"""
        val doc = Jsoup.parse(html, "https://site.com/docs/page.html")
        val blocks = Extractor.extract(doc).blocks
        val p = blocks.joinToString(" ") { it.html }
        assertTrue(p, p.contains("<a href=\"https://site.com/guide/intro.html\">the intro</a>"))
        assertTrue(p, p.contains("<a href=\"https://other.org/x?a=1&amp;b=2\">another site</a>"))
        assertFalse(p, p.contains("#cite-1"))
        assertFalse(p, p.contains("javascript:"))
        assertTrue(Extractor.plain(p).contains("See the intro and another site."))
    }
}
