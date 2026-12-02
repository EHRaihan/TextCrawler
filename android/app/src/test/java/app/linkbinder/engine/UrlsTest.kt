package app.linkbinder.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pasting two or more links (in any messy form) must reliably fill the queue. */
class UrlsTest {
    @Test fun oneLinkPerLine() = assertEquals(
        listOf("https://a.com/one", "https://b.org/two"),
        Urls.extractLinks("https://a.com/one\nhttps://b.org/two\n"),
    )

    @Test fun severalLinksOnOneLine() = assertEquals(
        listOf("https://a.com/1", "https://a.com/2", "http://c.net/x"),
        Urls.extractLinks("https://a.com/1 https://a.com/2\thttp://c.net/x"),
    )

    @Test fun commaSeparatedAndGlued() = assertEquals(
        listOf("https://a.com/1", "https://a.com/2", "https://a.com/3"),
        Urls.extractLinks("https://a.com/1,https://a.com/2;https://a.com/3"),
    )

    @Test fun messyMessageWithPunctuation() = assertEquals(
        listOf("https://example.com/chapter-1", "https://example.com/chapter-2"),
        Urls.extractLinks("Hey! Read this: https://example.com/chapter-1. Then (https://example.com/chapter-2), ok?"),
    )

    @Test fun markdownAndHtml() = assertEquals(
        listOf("https://docs.site/a", "https://docs.site/b", "https://docs.site/c"),
        Urls.extractLinks("- [A](https://docs.site/a)\n* <https://docs.site/b>\n<a href=\"https://docs.site/c\">C</a>"),
    )

    @Test fun keepsBalancedParentheses() = assertEquals(
        listOf("https://en.wikipedia.org/wiki/Mercury_(planet)"),
        Urls.extractLinks("see https://en.wikipedia.org/wiki/Mercury_(planet)."),
    )

    @Test fun decodesEntitiesAndStripsTracking() = assertEquals(
        listOf("https://a.com/p?id=7&page=2", "https://b.com/x"),
        Urls.extractLinks("https://a.com/p?id=7&amp;utm_source=mail&amp;page=2 https://b.com/x?fbclid=abc&utm_medium=s"),
    )

    @Test fun deduplicatesKeepingOrder() = assertEquals(
        listOf("https://a.com/x", "https://b.com/y"),
        Urls.extractLinks("https://a.com/x https://b.com/y https://a.com/x/ https://A.com/x?utm_source=z"),
    )

    @Test fun bareDomainLinesButNotProse() = assertEquals(
        listOf("https://example.com/page", "https://www.test.org"),
        Urls.extractLinks("example.com/page\nwww.test.org\nI liked this.It was good\nnot a link"),
    )

    @Test fun keepsArchiveLinksWhole() = assertEquals(
        listOf("https://web.archive.org/web/2020/https://example.com/a"),
        Urls.extractLinks("https://web.archive.org/web/2020/https://example.com/a"),
    )

    @Test fun nothingFound() = assertEquals(emptyList<String>(), Urls.extractLinks("hello world, no links here"))
}
