package app.linkbinder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbinder.MainViewModel
import app.linkbinder.model.CrawlSettings
import app.linkbinder.model.ExtractMode
import app.linkbinder.model.FetchMode
import app.linkbinder.model.ImageMode
import app.linkbinder.model.LayoutPreset
import app.linkbinder.model.NumberFormat
import app.linkbinder.model.PageSize
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.RunningHeader
import app.linkbinder.platform.OutputFormat

/** What a recipe sets. Every built-in recipe reads pages with JavaScript, since so many sites need it. */
private class Setup(val o: PdfOptions, val c: CrawlSettings, val f: OutputFormat, val separate: Boolean)

private class Recipe(val title: String, val forWhat: String, val how: String, val setsUp: String,
                     val make: (PdfOptions, CrawlSettings) -> Setup)

/** Website settings shared by all built-ins: JavaScript always on, the user's own selectors cleared. */
private fun base(c: CrawlSettings) = c.copy(fetchMode = FetchMode.JS, followLinks = false, extractMode = ExtractMode.FULL,
    linkSelector = "", nextSelector = "", contentSelector = "", excludeSelector = "", onlyMatching = "", skipMatching = "")

private val recipes = listOf(
    Recipe("Web novel or story", "AO3, Royal Road, FanFiction.net, Wattpad, Literotica, serials",
        "Paste chapter 1 or the story's contents page. LinkBinder uses an “Entire work / View all” page when the site has " +
            "one, otherwise follows the chapter list or the “Next” links to the end, inside that story only.",
        "Book layout (EB Garamond) · cover, contents, chapter headings · text only · gentle 2 s delay") { o, c ->
        Setup(LayoutPreset.BOOK.applyTo(o).copy(coverPage = true, tableOfContents = true, showPartHeadings = true, bookmarks = true,
            newPagePerLink = true), base(c).copy(images = ImageMode.TEXT, delaySec = 2.0, maxPagesPerLink = 600), OutputFormat.PDF, false)
    },
    Recipe("E-reader book", "The same stories on a Kindle, Kobo, Boox or e-reader app",
        "Like Web novel, but saved as an EPUB e-book that reflows on any screen; pictures in grayscale for e-ink.",
        "EPUB · grayscale images · chapter headings") { o, c ->
        Setup(o.copy(showPartHeadings = true), base(c).copy(images = ImageMode.GRAYSCALE, delaySec = 2.0, maxPagesPerLink = 600),
            OutputFormat.EPUB, false)
    },
    Recipe("Wiki article", "Wikipedia, Fandom and other wikis, Encyclopedia Dramatica",
        "Paste one or more articles. Footnote markers and [edit] links are removed; each article stays one section. " +
            "Keep “Follow every link” off: wikis link to everything.",
        "Clean Modern · compressed images · source and capture date · bookmarks") { o, c ->
        Setup(LayoutPreset.MODERN.applyTo(o).copy(showSourceUrl = true, captureDate = true, bookmarks = true, tableOfContents = true),
            base(c).copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 1), OutputFormat.PDF, false)
    },
    Recipe("Q&A thread", "Stack Overflow and every Stack Exchange site, Reddit threads",
        "Paste the question. You get the question, the accepted answer and the top-voted answers, each with its first " +
            "comments. The rest is counted (“12 more comments not included”), so huge threads stay readable. Code is kept.",
        "Clean Modern · top 5 answers · 3 comments each · code boxes") { o, c ->
        Setup(LayoutPreset.MODERN.applyTo(o).copy(showSourceUrl = true), base(c).copy(threadAnswers = 5, threadComments = 3,
            images = ImageMode.TEXT, maxPagesPerLink = 1), OutputFormat.PDF, false)
    },
    Recipe("Forum thread", "XenForo, phpBB and Discourse forums, all pages of a thread",
        "Paste the first page of the thread. Every page is followed; each post keeps its author and date, and long " +
            "quotes of earlier posts are shortened so nothing repeats.",
        "Phone Reader · every page (up to 300) · text only") { o, c ->
        Setup(LayoutPreset.PHONE.applyTo(o).copy(showPartHeadings = false), base(c).copy(images = ImageMode.TEXT,
            maxPagesPerLink = 300, delaySec = 1.5), OutputFormat.PDF, false)
    },
    Recipe("Docs & tutorials", "Coding docs, tutorial series, course notes",
        "Paste the tutorial's contents page (or its first lesson). The series is followed only inside its own section, " +
            "with code in grey boxes and every lesson in the contents.",
        "Clean Modern · compressed images · every part in the contents · clickable links") { o, c ->
        Setup(LayoutPreset.MODERN.applyTo(o).copy(tableOfContents = true, tocListsParts = true, bookmarks = true, webLinks = true),
            base(c).copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 300), OutputFormat.PDF, false)
    },
    Recipe("Code cheat sheet", "Pulling just the commands and code out of long docs",
        "Paste the pages; only code blocks are kept, each under the heading it belongs to.",
        "Compact Print · code & commands only") { o, c ->
        Setup(LayoutPreset.COMPACT.applyTo(o).copy(coverPage = false), base(c).copy(extractMode = ExtractMode.CODE,
            images = ImageMode.TEXT), OutputFormat.PDF, false)
    },
    Recipe("Cooking", "Recipe blogs and food sites",
        "Paste recipes. Each becomes a clean card (time, servings, ingredients as a checklist, numbered steps) without " +
            "the life story. Change servings in Website settings.",
        "Phone Reader · recipe cards · compressed images · one file per recipe") { o, c ->
        Setup(LayoutPreset.PHONE.applyTo(o).copy(coverPage = false, tableOfContents = false), base(c).copy(cleanRecipes = true,
            images = ImageMode.COMPRESSED, maxPagesPerLink = 1), OutputFormat.PDF, true)
    },
    Recipe("AI / NotebookLM bundle", "Feeding many pages to NotebookLM, Claude or ChatGPT",
        "Put dozens of pages in the queue. You get one small Markdown file with front matter and clean headings; the " +
            "result shows its word and token count.",
        "Markdown · text only · sources listed") { o, c ->
        Setup(o.copy(showSourceUrl = true), base(c).copy(images = ImageMode.TEXT), OutputFormat.MARKDOWN, false)
    },
    Recipe("Weekend reading digest", "Articles you collect during the week",
        "While browsing, tap Share → LinkBinder: each article goes into the queue. At the weekend, build once.",
        "Phone Reader · each article on a new page · bookmarks") { o, c ->
        Setup(LayoutPreset.PHONE.applyTo(o).copy(newPagePerLink = true, bookmarks = true, coverPage = true),
            base(c).copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 5), OutputFormat.PDF, false)
    },
    Recipe("Research archive", "Keeping sources before they change or vanish",
        "Add the pages you cite. Each is kept with its source link and the date it was captured.",
        "A4 · source and capture date · section name in the header · “Page 3 of 20”") { o, c ->
        Setup(LayoutPreset.MODERN.applyTo(o).copy(pageSize = PageSize.A4, showSourceUrl = true, captureDate = true,
            runningHeader = RunningHeader.SECTION_TITLE, pageNumbers = true, numberFormat = NumberFormat.PAGE_N_OF_TOTAL),
            base(c).copy(images = ImageMode.COMPRESSED, maxPagesPerLink = 20), OutputFormat.PDF, false)
    },
)

@Composable
fun RecipesScreen(vm: MainViewModel, notify: (String) -> Unit, openBuild: () -> Unit) {
    var saving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Long?>(null) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("One tap sets up the layout, the output and the website settings for a kind of reading. Every recipe " +
                "reads pages with JavaScript on.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                SectionTitle("Your recipes", Modifier.padding(start = 4.dp).weight(1f))
                TextButton(onClick = { saving = true }) { Text("+ Save current settings") }
            }
        }
        if (vm.customRecipes.isEmpty()) item {
            Text("Set things up the way you like on the Build and Format tabs, then save them here as your own recipe.",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(vm.customRecipes, key = { it.id }) { r ->
            Panel {
                Column(Modifier.padding(16.dp)) {
                    Text(r.name, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    if (r.note.isNotBlank()) Text(r.note, color = Muted, fontSize = 13.sp)
                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { vm.applyCustomRecipe(r); notify("${r.name} applied"); openBuild() }, shape = ButtonShape) {
                            Text("Apply")
                        }
                        Box(Modifier.weight(1f))
                        TextButton(onClick = { deleting = r.id }) { Text("Delete", color = Bad) }
                    }
                }
            }
        }
        item { SectionTitle("Built-in recipes", Modifier.padding(start = 4.dp, top = 8.dp)) }
        items(recipes) { r ->
            Panel {
                Column(Modifier.padding(16.dp)) {
                    Text(r.title, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(r.forWhat, color = Muted, fontSize = 13.sp)
                    Text(r.how, color = Ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(r.setsUp, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    OutlinedButton(onClick = {
                        val s = r.make(vm.options, vm.crawl)
                        vm.applyRecipe(s.o, s.c, s.f, s.separate)
                        notify("${r.title} applied")
                        openBuild()
                    }, shape = ButtonShape, modifier = Modifier.padding(top = 10.dp)) { Text("Apply recipe") }
                }
            }
        }
    }

    if (saving) {
        var name by remember { mutableStateOf("") }
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { saving = false },
            title = { Text("Save as a recipe") },
            text = {
                Column {
                    Text("Saves the current Format options (not the password), Save as / images / one file per link, and the " +
                        "Website settings.", color = Muted, fontSize = 13.sp)
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    OutlinedTextField(note, { note = it }, singleLine = true, label = { Text("What it's for (optional)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            },
            confirmButton = { TextButton(onClick = { vm.saveCustomRecipe(name, note); saving = false; notify("Recipe saved") }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { saving = false }) { Text("Cancel") } },
            containerColor = Color.White,
        )
    }
    deleting?.let { id ->
        val r = vm.customRecipes.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete “${r?.name ?: "recipe"}”?") },
            text = { Text("Only the recipe is removed; your current settings stay as they are.") },
            confirmButton = { TextButton(onClick = { vm.deleteCustomRecipe(id); deleting = null }) { Text("Delete", color = Bad) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
            containerColor = Color.White,
        )
    }
}
