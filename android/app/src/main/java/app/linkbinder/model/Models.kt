package app.linkbinder.model

/** One block of extracted content. [html] is escaped text with only b/i/u/s/sup/sub/br tags. */
data class Block(val kind: Kind, val html: String = "", val level: Int = 0, val marker: String = "") {
    enum class Kind { P, H, LI, QUOTE, PRE, HR }
}

data class Part(
    val title: String,
    val url: String,
    val blocks: MutableList<Block> = mutableListOf(),
    val error: String? = null,
    val isIntro: Boolean = false,
)

data class ItemResult(
    val url: String,
    var title: String,
    val parts: MutableList<Part> = mutableListOf(),
    var error: String? = null,
)

const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

data class CrawlSettings(
    val linkSelector: String = "",
    val contentSelector: String = "",
    val nextSelector: String = "",
    val delaySec: Double = 1.5,
    val retries: Int = 3,
    val timeoutSec: Int = 30,
    val renderJs: Boolean = true,
    val userAgent: String = DEFAULT_USER_AGENT,
    val maxPagesPerLink: Int = 300,
    /** Open every link in the page's content one by one (instead of auto-detecting parts). */
    val followLinks: Boolean = false,
    /** 1 = links on the page; 2 = also links on those pages; 3 = one level more. */
    val followDepth: Int = 1,
    /** Skip pages the site's robots.txt asks crawlers not to open. */
    val respectRobots: Boolean = true,
)
