package app.linkbinder.model

import org.json.JSONObject

enum class PageSize(val label: String, val widthPt: Float, val heightPt: Float) {
    A4("A4", 595.28f, 841.89f),
    LETTER("US Letter", 612f, 792f),
    A5("A5", 419.53f, 595.28f),
    LEGAL("US Legal", 612f, 1008f),
    B5("B5", 498.9f, 708.66f),
    BOOK_6X9("6 × 9 in (book)", 432f, 648f),
    PHONE("Phone / mobile (9 × 16)", 360f, 640f),
    /** One long page per document (A4 width): nothing is ever split across a page break. */
    CONTINUOUS("Continuous scroll (no page breaks)", 595.28f, 841.89f),
}

enum class Orientation(val label: String) { PORTRAIT("Portrait"), LANDSCAPE("Landscape") }

enum class MarginPreset(val label: String, val mm: Float) {
    NARROW("Narrow (12.7 mm)", 12.7f),
    NORMAL("Normal (25.4 mm)", 25.4f),
    WIDE("Wide (38 mm)", 38.1f),
    NOTES("Wide right margin (for notes)", 18f),
    CUSTOM("Custom", 0f),
}

enum class FontChoice(val label: String) {
    SERIF("Serif (system)"), SANS("Roboto (system sans)"), EB_GARAMOND("EB Garamond (classic book)"),
    LORA("Lora (screen serif)"), OPEN_SANS("Open Sans (modern sans)"), LIBERATION_SERIF("Liberation Serif (academic)"),
    MONO("Monospace"), CUSTOM("Custom font"),
}

enum class TextAlign(val label: String) { JUSTIFIED("Justified"), LEFT("Left-aligned") }

enum class ParagraphStyle(val label: String) { SPACED("Space between paragraphs"), INDENTED("First-line indent") }

enum class NumberPosition(val label: String) {
    BOTTOM_CENTER("Bottom centre"), BOTTOM_RIGHT("Bottom right"), TOP_RIGHT("Top right")
}

enum class NumberFormat(val label: String) {
    NUMBER("3"), PAGE_N("Page 3"), N_OF_TOTAL("3 / 20"), PAGE_N_OF_TOTAL("Page 3 of 20");

    fun format(n: Int, total: Int) = when (this) {
        NUMBER -> "$n"
        PAGE_N -> "Page $n"
        N_OF_TOTAL -> "$n / $total"
        PAGE_N_OF_TOTAL -> "Page $n of $total"
    }
}

enum class RunningHeader(val label: String) {
    NONE("None"), DOCUMENT_TITLE("Document title"), SECTION_TITLE("Current section title")
}

/** Everything the user can customise about the generated PDF. Mirrors the desktop app's options. */
data class PdfOptions(
    // Document
    val title: String = "",
    val author: String = "",
    val coverPage: Boolean = true,
    val tableOfContents: Boolean = true,
    /** TOC entries jump to their page when tapped. Off for plain printouts. */
    val clickableToc: Boolean = true,
    val tocListsParts: Boolean = false,
    /** PDF outline in the reader's sidebar: one entry per link, parts nested underneath. */
    val bookmarks: Boolean = true,
    val newPagePerLink: Boolean = true,
    val showSourceUrl: Boolean = true,
    val showPartHeadings: Boolean = true,
    /** "Captured on <date>" under each title, for archiving. */
    val captureDate: Boolean = false,
    // Page
    val pageSize: PageSize = PageSize.A4,
    val orientation: Orientation = Orientation.PORTRAIT,
    val margin: MarginPreset = MarginPreset.NORMAL,
    val customMarginMm: Float = 20f,
    // Text
    val font: FontChoice = FontChoice.SERIF,
    val fontSize: Float = 11f,
    val lineSpacing: Float = 1.45f,
    val align: TextAlign = TextAlign.JUSTIFIED,
    val paragraphStyle: ParagraphStyle = ParagraphStyle.SPACED,
    val hyphenate: Boolean = true,
    /** Links inside the text stay tappable (they're plain text otherwise). */
    val webLinks: Boolean = true,
    /** Imported .ttf/.otf, copied into the app's storage; used when [font] is CUSTOM. */
    val customFontPath: String = "",
    val customFontName: String = "",
    // Header & footer
    val pageNumbers: Boolean = true,
    val numberPosition: NumberPosition = NumberPosition.BOTTOM_CENTER,
    val numberFormat: NumberFormat = NumberFormat.NUMBER,
    val runningHeader: RunningHeader = RunningHeader.NONE,
    // Watermark
    val watermark: String = "",
    val watermarkOpacity: Float = 0.08f,
    // Protection (password is never saved to disk)
    val password: String = "",
    val allowPrinting: Boolean = true,
    val allowCopying: Boolean = true,
) {
    val marginMm: Float get() = if (margin == MarginPreset.CUSTOM) customMarginMm else margin.mm

    fun toJson(): String = JSONObject().apply {
        put("title", title); put("author", author); put("coverPage", coverPage)
        put("tableOfContents", tableOfContents); put("tocListsParts", tocListsParts)
        put("clickableToc", clickableToc); put("bookmarks", bookmarks); put("webLinks", webLinks)
        put("customFontPath", customFontPath); put("customFontName", customFontName)
        put("newPagePerLink", newPagePerLink); put("showSourceUrl", showSourceUrl)
        put("showPartHeadings", showPartHeadings); put("captureDate", captureDate); put("pageSize", pageSize.name)
        put("orientation", orientation.name); put("margin", margin.name)
        put("customMarginMm", customMarginMm.toDouble()); put("font", font.name)
        put("fontSize", fontSize.toDouble()); put("lineSpacing", lineSpacing.toDouble())
        put("align", align.name); put("paragraphStyle", paragraphStyle.name)
        put("hyphenate", hyphenate); put("pageNumbers", pageNumbers)
        put("numberPosition", numberPosition.name); put("numberFormat", numberFormat.name)
        put("runningHeader", runningHeader.name); put("watermark", watermark)
        put("watermarkOpacity", watermarkOpacity.toDouble())
        put("allowPrinting", allowPrinting); put("allowCopying", allowCopying)
    }.toString()

    companion object {
        private inline fun <reified E : Enum<E>> JSONObject.enum(key: String, default: E): E =
            optString(key, default.name).let { v -> enumValues<E>().firstOrNull { it.name == v } ?: default }

        fun fromJson(json: String?): PdfOptions {
            if (json.isNullOrBlank()) return PdfOptions()
            return try {
                val o = JSONObject(json)
                val d = PdfOptions()
                PdfOptions(
                    title = o.optString("title", d.title),
                    author = o.optString("author", d.author),
                    coverPage = o.optBoolean("coverPage", d.coverPage),
                    tableOfContents = o.optBoolean("tableOfContents", d.tableOfContents),
                    tocListsParts = o.optBoolean("tocListsParts", d.tocListsParts),
                    clickableToc = o.optBoolean("clickableToc", d.clickableToc),
                    bookmarks = o.optBoolean("bookmarks", d.bookmarks),
                    webLinks = o.optBoolean("webLinks", d.webLinks),
                    customFontPath = o.optString("customFontPath", d.customFontPath),
                    customFontName = o.optString("customFontName", d.customFontName),
                    newPagePerLink = o.optBoolean("newPagePerLink", d.newPagePerLink),
                    showSourceUrl = o.optBoolean("showSourceUrl", d.showSourceUrl),
                    showPartHeadings = o.optBoolean("showPartHeadings", d.showPartHeadings),
                    captureDate = o.optBoolean("captureDate", d.captureDate),
                    pageSize = o.enum("pageSize", d.pageSize),
                    orientation = o.enum("orientation", d.orientation),
                    margin = o.enum("margin", d.margin),
                    customMarginMm = o.optDouble("customMarginMm", d.customMarginMm.toDouble()).toFloat(),
                    font = o.enum("font", d.font),
                    fontSize = o.optDouble("fontSize", d.fontSize.toDouble()).toFloat(),
                    lineSpacing = o.optDouble("lineSpacing", d.lineSpacing.toDouble()).toFloat(),
                    align = o.enum("align", d.align),
                    paragraphStyle = o.enum("paragraphStyle", d.paragraphStyle),
                    hyphenate = o.optBoolean("hyphenate", d.hyphenate),
                    pageNumbers = o.optBoolean("pageNumbers", d.pageNumbers),
                    numberPosition = o.enum("numberPosition", d.numberPosition),
                    numberFormat = o.enum("numberFormat", d.numberFormat),
                    runningHeader = o.enum("runningHeader", d.runningHeader),
                    watermark = o.optString("watermark", d.watermark),
                    watermarkOpacity = o.optDouble("watermarkOpacity", d.watermarkOpacity.toDouble()).toFloat(),
                    allowPrinting = o.optBoolean("allowPrinting", d.allowPrinting),
                    allowCopying = o.optBoolean("allowCopying", d.allowCopying),
                )
            } catch (e: Exception) {
                PdfOptions()
            }
        }
    }
}

/** One-tap layouts: each sets paper, margins, font, size, alignment and paragraph style together. */
enum class LayoutPreset(val label: String, val hint: String) {
    BOOK("Book", "6×9 in · serif 11 pt · justified · indented"),
    MODERN("Clean Modern", "A4 · sans 10.5 pt · left · spaced"),
    PHONE("Phone Reader", "9×16 · 13.5 pt · tight margins"),
    COMPACT("Compact Print", "A4 · 9.5 pt · narrow · tight lines");

    fun applyTo(o: PdfOptions): PdfOptions = when (this) {
        BOOK -> o.copy(pageSize = PageSize.BOOK_6X9, orientation = Orientation.PORTRAIT, margin = MarginPreset.CUSTOM,
            customMarginMm = 18f, font = FontChoice.EB_GARAMOND, fontSize = 11f, lineSpacing = 1.45f,
            align = TextAlign.JUSTIFIED, paragraphStyle = ParagraphStyle.INDENTED)
        MODERN -> o.copy(pageSize = PageSize.A4, orientation = Orientation.PORTRAIT, margin = MarginPreset.NORMAL,
            font = FontChoice.OPEN_SANS, fontSize = 10.5f, lineSpacing = 1.5f, align = TextAlign.LEFT,
            paragraphStyle = ParagraphStyle.SPACED)
        PHONE -> o.copy(pageSize = PageSize.PHONE, orientation = Orientation.PORTRAIT, margin = MarginPreset.CUSTOM,
            customMarginMm = 8f, fontSize = 13.5f, lineSpacing = 1.45f, align = TextAlign.LEFT,
            paragraphStyle = ParagraphStyle.SPACED)
        COMPACT -> o.copy(pageSize = PageSize.A4, orientation = Orientation.PORTRAIT, margin = MarginPreset.NARROW,
            fontSize = 9.5f, lineSpacing = 1.25f, align = TextAlign.JUSTIFIED, paragraphStyle = ParagraphStyle.SPACED)
    }

    /** True when the options still match this preset (the user hasn't changed one of its settings since). */
    fun matches(o: PdfOptions): Boolean {
        val p = applyTo(o)
        return p.pageSize == o.pageSize && p.orientation == o.orientation && p.margin == o.margin &&
            p.marginMm == o.marginMm && p.font == o.font && p.fontSize == o.fontSize && p.lineSpacing == o.lineSpacing &&
            p.align == o.align && p.paragraphStyle == o.paragraphStyle
    }
}
