package app.linkbinder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbinder.MainViewModel
import app.linkbinder.model.LayoutPreset
import app.linkbinder.model.NumberFormat
import app.linkbinder.model.PageSize
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.RunningHeader

/** A use-case recipe: a short "what it's for", how to collect the links, and one tap to set the PDF up for it. */
private class Recipe(val title: String, val forWhat: String, val how: String, val setsUp: String,
                     val apply: (PdfOptions) -> PdfOptions)

private val recipes = listOf(
    Recipe(
        "Offline book", "Web novels, serials, multi-chapter stories",
        "Paste the story's chapter list, or just chapter 1. LinkBinder finds the chapters, or follows each " +
            "“Next” link to the end, and binds them in order.",
        "Book preset · cover · contents · chapter headings · bookmarks",
    ) { LayoutPreset.BOOK.applyTo(it).copy(coverPage = true, tableOfContents = true, showPartHeadings = true,
        bookmarks = true, newPagePerLink = true) },
    Recipe(
        "Study pack", "Coding docs, tutorials, course notes",
        "Paste the tutorial's index page, or each lesson in order. Code blocks keep their line breaks in monospace.",
        "Clean Modern · every part in the contents · bookmarks · clickable links · source under titles",
    ) { LayoutPreset.MODERN.applyTo(it).copy(tableOfContents = true, tocListsParts = true, bookmarks = true,
        webLinks = true, showSourceUrl = true) },
    Recipe(
        "AI / NotebookLM bundle", "Feeding many pages to NotebookLM, Claude or ChatGPT",
        "Put up to dozens of pages in the queue. You get one small, text-only PDF that AI tools read cleanly, " +
            "with no menus, ads or comments.",
        "Compact Print · no cover · no contents · plain links · source under titles",
    ) { LayoutPreset.COMPACT.applyTo(it).copy(coverPage = false, tableOfContents = false, webLinks = false,
        showSourceUrl = true, showPartHeadings = true, pageNumbers = false) },
    Recipe(
        "Weekend reading digest", "Articles you collect during the week",
        "While browsing, tap Share → LinkBinder on any article: it's added to the queue. At the weekend, build once.",
        "Phone Reader · each article on a new page · bookmarks",
    ) { LayoutPreset.PHONE.applyTo(it).copy(newPagePerLink = true, bookmarks = true, coverPage = true) },
    Recipe(
        "Research archive", "Keeping sources before they change or vanish",
        "Add the pages you cite. Each one is kept with its source link under the title, so you can quote it later.",
        "A4 · source links · section name in the header · “Page 3 of 20”",
    ) { LayoutPreset.MODERN.applyTo(it).copy(pageSize = PageSize.A4, showSourceUrl = true,
        runningHeader = RunningHeader.SECTION_TITLE, pageNumbers = true, numberFormat = NumberFormat.PAGE_N_OF_TOTAL) },
)

private val quickStart = listOf(
    "Collect" to "Paste links (any text that contains them works: a message, an e-mail, a list), or Share a page " +
        "from your browser to LinkBinder.",
    "Order" to "The queue is the book's order, top first. Move links with ▲ ▼, remove with ✕.",
    "Build" to "Pick a look on the Format tab, then tap Build PDF. It's saved in Downloads/LinkBinder and kept in History.",
)

private val features = listOf(
    "One link, whole series" to "Give LinkBinder a chapter list or the first chapter. It works out whether the " +
        "page is a single article, an index of parts, or a chain of “Next” pages, and collects all of it.",
    "Follow every link (Build tab)" to "Opens each link in a page's text one by one, 1–3 levels deep. It asks " +
        "before following more than 40 links. Keep it off for Wikipedia-style sites.",
    "Website settings (Build tab)" to "Render JavaScript pages, respect robots.txt, a delay between requests, " +
        "and CSS/XPath selectors for sites that need a hint.",
    "Live preview (Format tab)" to "Every change shows at once on a sample page. Tap it to see it full-screen and pinch to zoom.",
    "Fonts" to "Serif, sans-serif or monospace, or load your own .ttf / .otf. Fonts are embedded with only the letters used.",
    "Navigation" to "Contents with page numbers (clickable or plain), sidebar bookmarks, and web links that stay tappable.",
    "Protection" to "An AES-256 password, and print/copy restrictions. The password is never saved.",
    "History" to "Every run is kept: open, share or delete its PDF, and see which links went in.",
)

private val troubleshooting = listOf(
    "The PDF is blank or text is missing" to "The site builds its pages with JavaScript. In Website settings, " +
        "turn on Render JavaScript pages.",
    "Menus, comments or ads got into the text" to "In Website settings, set Content body to the CSS class of the " +
        "article (e.g. .entry-content), so only that part is kept.",
    "Only the first chapter came out" to "Paste the chapter list page instead, or set Sub-part links / Next-page link " +
        "in Website settings. Follow every link also works for simple index pages.",
    "“Rate-limited” (HTTP 429) warning" to "The site asked LinkBinder to slow down. Raise Delay between requests " +
        "to 3–5 s and build again.",
    "It's following far too many pages" to "Turn off Follow every link, or lower How deep to follow. Max pages per link caps any run.",
    "A page needs a login or a bot check" to "LinkBinder can't sign in for you. Save the page in your browser and " +
        "share its text, or skip that link.",
    "Forgot the PDF password" to "It can't be recovered (that's what AES-256 means). Build the PDF again with a new one.",
)

@Composable
fun GuideScreen(vm: MainViewModel, notify: (String) -> Unit, openFormat: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Group("Quick start") {
                quickStart.forEachIndexed { i, (title, text) ->
                    Row(Modifier.padding(vertical = 10.dp)) {
                        Box(Modifier.size(24.dp).background(AccentMuted, CircleShape), contentAlignment = Alignment.Center) {
                            Text("${i + 1}", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(title, color = Ink, fontWeight = FontWeight.Medium)
                            Text(text, color = Muted, fontSize = 13.sp)
                        }
                    }
                    if (i < quickStart.lastIndex) Divider()
                }
            }
        }
        item { SectionTitle("Recipes · one tap sets up the PDF", Modifier.padding(start = 4.dp)) }
        items(recipes) { r ->
            Panel {
                Column(Modifier.padding(16.dp)) {
                    Text(r.title, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(r.forWhat, color = Muted, fontSize = 13.sp)
                    Text(r.how, color = Ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(r.setsUp, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    Button(onClick = {
                        vm.updateOptions(r.apply(vm.options))
                        notify("${r.title} applied — check it on the Format tab")
                        openFormat()
                    }, shape = ButtonShape, modifier = Modifier.padding(top = 10.dp)) { Text("Apply recipe") }
                }
            }
        }
        item {
            Group("What LinkBinder can do") {
                features.forEachIndexed { i, (title, text) ->
                    Column(Modifier.padding(vertical = 10.dp)) {
                        Text(title, color = Ink, fontWeight = FontWeight.Medium)
                        Text(text, color = Muted, fontSize = 13.sp)
                    }
                    if (i < features.lastIndex) Divider()
                }
            }
        }
        item { SectionTitle("Troubleshooting", Modifier.padding(start = 4.dp)) }
        items(troubleshooting) { (problem, fix) ->
            Drawer(problem, "Tap for the fix") { Text(fix, color = Ink, fontSize = 14.sp) }
        }
        item {
            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AntMark(28)
                Text("LinkBinder · runs entirely on this phone", color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp))
                Text("No accounts, no tracking. Only the pages you add are opened.", color = Muted, fontSize = 12.sp,
                    textAlign = TextAlign.Center)
            }
        }
    }
}
