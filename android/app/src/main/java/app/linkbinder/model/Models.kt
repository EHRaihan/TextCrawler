package app.linkbinder.model

/**
 * One block of extracted content. [html] is escaped text with only b/i/u/s/sup/sub/br and a[href] tags.
 * IMG: [html] is the image URL and [marker] its alt text. COMMENT: [level] is the reply depth, [marker] "author · time".
 * BOX: a framed summary (recipe facts, AI TL;DR); [marker] is its title.
 */
data class Block(val kind: Kind, val html: String = "", val level: Int = 0, val marker: String = "") {
    enum class Kind { P, H, LI, QUOTE, PRE, HR, IMG, CAPTION, COMMENT, BOX }
}

data class Part(
    val title: String,
    val url: String,
    val blocks: MutableList<Block> = mutableListOf(),
    val error: String? = null,
    val isIntro: Boolean = false,
)

/** Why a link failed, so the UI can offer the right fix. */
enum class Diagnosis(val label: String, val fix: String) {
    NEEDS_JS("Needs JavaScript rendering", "Retry with JS"),
    BOT_CHECK("Bot check / CAPTCHA", "Verify in browser"),
    BLOCKED("Blocked by the site", "Open in browser"),
    LOGIN("Login required", "Sign in in browser"),
    RATE_LIMITED("Rate-limited (HTTP 429)", "Retry slower"),
    NOT_FOUND("Page not found", ""),
    NETWORK("Network problem", "Retry"),
    EMPTY("No readable text", "Retry with JS"),
    OTHER("Failed", "Retry"),
}

data class ItemResult(
    val url: String,
    var title: String,
    val parts: MutableList<Part> = mutableListOf(),
    var error: String? = null,
    var diagnosis: Diagnosis? = null,
    /** Author / published date when the page says (JSON-LD or meta tags). */
    var byline: String = "",
    /** How the link was read: "single page", "index of 12 parts", "chain of 4 pages", "recipe"… */
    var kind: String = "",
)

/** How pages are downloaded. */
enum class FetchMode(val label: String) {
    AUTO("Auto (fast, JavaScript when needed)"), HTTP("Fast HTTP only"), JS("Always render JavaScript")
}

/** What part of each page is kept. */
enum class ExtractMode(val label: String) {
    FULL("Full clean text"), OUTLINE("Outline & key points"), CODE("Code & commands only"),
    KEYWORDS("Only sections with keywords"),
}

enum class ImageMode(val label: String) {
    TEXT("Text only"), COMPRESSED("Compressed images"), FULL("Full-quality images"), GRAYSCALE("Grayscale (E-Ink)")
}

const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

data class CrawlSettings(
    val linkSelector: String = "",
    val contentSelector: String = "",
    val nextSelector: String = "",
    /** CSS/XPath of elements to strip before extracting (author notes, comment boxes, banners…). */
    val excludeSelector: String = "",
    val delaySec: Double = 1.5,
    val retries: Int = 3,
    val timeoutSec: Int = 30,
    val fetchMode: FetchMode = FetchMode.AUTO,
    val userAgent: String = DEFAULT_USER_AGENT,
    val maxPagesPerLink: Int = 300,
    /** Open every link in the page's content one by one (instead of auto-detecting parts). */
    val followLinks: Boolean = false,
    /** 1 = links on the page; 2 = also links on those pages; 3 = one level more. */
    val followDepth: Int = 1,
    /** Skip pages the site's robots.txt asks crawlers not to open. */
    val respectRobots: Boolean = true,
    /** Discovered links must contain one of these (comma-separated, * wildcards). Empty = all. */
    val onlyMatching: String = "",
    /** Discovered links containing one of these are skipped. */
    val skipMatching: String = "",
    val extractMode: ExtractMode = ExtractMode.FULL,
    /** For [ExtractMode.KEYWORDS]: up to a few comma-separated words. */
    val keywords: String = "",
    /** Recipe pages (schema.org Recipe) become a clean recipe card. */
    val cleanRecipes: Boolean = true,
    /** Ingredient quantities are multiplied by this in recipe cards. */
    val recipeScale: Double = 1.0,
    val images: ImageMode = ImageMode.TEXT,
    /** JS rendering: scroll down until no more content loads (infinite-scroll pages). */
    val autoScroll: Boolean = false,
    /** JS rendering: click this element before reading the page ("Load more", "Show all"…). */
    val clickSelector: String = "",
    /** Q&A and forum threads: how many answers to keep (accepted first, then by votes); 0 = all. */
    val threadAnswers: Int = 5,
    /** Comments kept under each post; the rest are summarised as "N more comments". 0 = none, -1 = all. */
    val threadComments: Int = 3,
) {
    val renderJs: Boolean get() = fetchMode != FetchMode.HTTP

    fun toJson(): String = org.json.JSONObject().apply {
        put("linkSelector", linkSelector); put("contentSelector", contentSelector); put("nextSelector", nextSelector)
        put("excludeSelector", excludeSelector); put("delaySec", delaySec); put("retries", retries)
        put("fetchMode", fetchMode.name); put("maxPagesPerLink", maxPagesPerLink); put("followLinks", followLinks)
        put("followDepth", followDepth); put("respectRobots", respectRobots); put("onlyMatching", onlyMatching)
        put("skipMatching", skipMatching); put("extractMode", extractMode.name); put("keywords", keywords)
        put("cleanRecipes", cleanRecipes); put("recipeScale", recipeScale); put("images", images.name)
        put("autoScroll", autoScroll); put("clickSelector", clickSelector)
        put("threadAnswers", threadAnswers); put("threadComments", threadComments)
    }.toString()

    companion object {
        private inline fun <reified E : Enum<E>> org.json.JSONObject.enum(key: String, default: E): E =
            optString(key, default.name).let { v -> enumValues<E>().firstOrNull { it.name == v } ?: default }

        fun fromJson(json: String?): CrawlSettings {
            if (json.isNullOrBlank()) return CrawlSettings()
            return try {
                val o = org.json.JSONObject(json); val d = CrawlSettings()
                CrawlSettings(
                    linkSelector = o.optString("linkSelector"), contentSelector = o.optString("contentSelector"),
                    nextSelector = o.optString("nextSelector"), excludeSelector = o.optString("excludeSelector"),
                    delaySec = o.optDouble("delaySec", d.delaySec), retries = o.optInt("retries", d.retries),
                    fetchMode = o.enum("fetchMode", d.fetchMode), maxPagesPerLink = o.optInt("maxPagesPerLink", d.maxPagesPerLink),
                    followLinks = o.optBoolean("followLinks"), followDepth = o.optInt("followDepth", 1),
                    respectRobots = o.optBoolean("respectRobots", true), onlyMatching = o.optString("onlyMatching"),
                    skipMatching = o.optString("skipMatching"), extractMode = o.enum("extractMode", d.extractMode),
                    keywords = o.optString("keywords"), cleanRecipes = o.optBoolean("cleanRecipes", true),
                    recipeScale = o.optDouble("recipeScale", 1.0), images = o.enum("images", d.images),
                    autoScroll = o.optBoolean("autoScroll"), clickSelector = o.optString("clickSelector"),
                    threadAnswers = o.optInt("threadAnswers", d.threadAnswers), threadComments = o.optInt("threadComments", d.threadComments),
                )
            } catch (e: Exception) { CrawlSettings() }
        }
    }
}

/** One link in the Build queue. [title] (optional) replaces the page's own title in headings and contents. */
data class QueueItem(val url: String, val title: String = "", val selected: Boolean = true)
