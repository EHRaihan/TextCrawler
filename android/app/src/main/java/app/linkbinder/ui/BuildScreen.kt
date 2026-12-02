package app.linkbinder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbinder.MainViewModel
import app.linkbinder.engine.FollowDecision

@Composable
fun BuildScreen(vm: MainViewModel, notify: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    var confirmClear by remember { mutableStateOf(false) }
    var showWebsite by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionTitle("Add links", Modifier.padding(start = 4.dp, bottom = 6.dp))
            OutlinedTextField(
                value = vm.input, onValueChange = { vm.input = it }, enabled = !vm.running,
                placeholder = { Text("Paste links — or any message, e-mail or list that contains them", color = Muted) },
                minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { notify(vm.addLinks()) }, enabled = !vm.running && vm.input.isNotBlank()) { Text("Add to queue") }
                Gap(8)
                TextButton(onClick = {
                    val text = clipboard.getText()?.text.orEmpty()
                    if (text.isBlank()) notify("Clipboard is empty") else notify(vm.addLinks(text))
                }, enabled = !vm.running) { Text("Paste & add") }
            }
        }

        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                SectionTitle("Queue · top = first in the PDF", Modifier.padding(start = 4.dp).weight(1f))
                Text(if (vm.queue.isEmpty()) "empty" else "${vm.queue.size} link${if (vm.queue.size == 1) "" else "s"}",
                    color = Muted, fontSize = 12.sp)
            }
        }
        if (vm.queue.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AntMark(44, alpha = 0.25f)
                Text("No links yet. Paste them above, or share a page to LinkBinder from your browser.",
                    color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                AssistChip(onClick = {
                    val text = clipboard.getText()?.text.orEmpty()
                    if (text.isBlank()) notify("Clipboard is empty") else notify(vm.addLinks(text))
                }, label = { Text("Paste from clipboard") }, enabled = !vm.running)
            }
        }
        itemsIndexed(vm.queue, key = { i, u -> "$i|$u" }) { i, url ->
            Row(
                Modifier.fillMaxWidth().background(CardBg, ButtonShape).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${i + 1}.", color = Muted, fontSize = 13.sp, modifier = Modifier.width(26.dp))
                Text(url.substringAfter("://"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontSize = 14.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = { vm.move(i, -1) }, enabled = !vm.running && i > 0) { Icon(Icons.Filled.KeyboardArrowUp, "Move up") }
                IconButton(onClick = { vm.move(i, +1) }, enabled = !vm.running && i < vm.queue.lastIndex) { Icon(Icons.Filled.KeyboardArrowDown, "Move down") }
                IconButton(onClick = { vm.remove(i) }, enabled = !vm.running) { Icon(Icons.Filled.Close, "Remove", tint = Muted) }
            }
        }
        if (vm.queue.isNotEmpty()) item {
            TextButton(onClick = { confirmClear = true }, enabled = !vm.running) { Text("Clear queue", color = Muted) }
        }

        item {
            Panel {
                Row(Modifier.fillMaxWidth().clickable { showWebsite = !showWebsite }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Website settings", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Text(if (showWebsite) "Hide" else "Selectors, JavaScript, speed", color = Muted, fontSize = 12.sp)
                }
                if (showWebsite) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp)) {
                    val c = vm.crawl
                    SettingSwitch("Render JavaScript pages", c.renderJs, { vm.crawl = c.copy(renderJs = it) },
                        hint = "Uses the phone's built-in browser engine for pages that need it")
                    SettingSwitch("Respect robots.txt", c.respectRobots, { vm.crawl = c.copy(respectRobots = it) },
                        hint = "Skip pages a site asks crawlers not to open (recommended; links you add are always opened)")
                    SettingText("Sub-part links (CSS or XPath)", c.linkSelector, { vm.crawl = c.copy(linkSelector = it) }, "auto")
                    SettingText("Content body (CSS or XPath)", c.contentSelector, { vm.crawl = c.copy(contentSelector = it) }, "auto")
                    SettingText("Next-page link (CSS or XPath)", c.nextSelector, { vm.crawl = c.copy(nextSelector = it) }, "auto")
                    SettingSlider("Delay between requests", c.delaySec.toFloat(), 0f..10f, 0.5f,
                        { "%.1f s".format(it) }, { vm.crawl = c.copy(delaySec = it.toDouble()) })
                    SettingSlider("Max pages per link", c.maxPagesPerLink.toFloat(), 10f..1000f, 10f,
                        { it.toInt().toString() }, { vm.crawl = c.copy(maxPagesPerLink = it.toInt()) })
                    SettingSlider("Retries on network errors", c.retries.toFloat(), 0f..6f, 1f,
                        { it.toInt().toString() }, { vm.crawl = c.copy(retries = it.toInt()) })
                }
            }
        }

        item {
            Panel {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    val c = vm.crawl
                    SettingSwitch("Follow every link on the page", c.followLinks, { vm.crawl = c.copy(followLinks = it) },
                        hint = if (c.followLinks) "Opens each link in the page's content one by one, in order"
                        else "Off: chapter lists and “next” links are detected automatically. Keep off for Wikipedia-style sites.",
                        enabled = !vm.running)
                    if (c.followLinks) SettingSlider("How deep to follow", c.followDepth.toFloat(), 1f..3f, 1f,
                        { if (it.toInt() == 1) "1 · links on the page" else "${it.toInt()} · links of links" },
                        { vm.crawl = c.copy(followDepth = it.toInt()) }, enabled = !vm.running)
                }
            }
        }

        item {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                if (!vm.running) Button(
                    onClick = { vm.start()?.let(notify) }, modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = ButtonShape,
                ) { Text("Build PDF${if (vm.queue.isNotEmpty()) " (${vm.queue.size})" else ""}", fontWeight = FontWeight.SemiBold) }
                else OutlinedButton(onClick = { vm.cancel() }, modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = ButtonShape) { Text("Cancel") }
                if (vm.running || vm.progress > 0f) LinearProgressIndicator(
                    progress = { vm.progress }, color = Accent, trackColor = Hairline,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                if (vm.status.isNotEmpty()) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (vm.running) { AntMark(18); Gap(6) }
                    Text(vm.status, color = Muted, fontSize = 13.sp, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
                }
                vm.lastPdf?.let { uri ->
                    Row(Modifier.padding(top = 8.dp)) {
                        Button(onClick = { vm.open(uri)?.let(notify) }, modifier = Modifier.weight(1f)) { Text("Open PDF") }
                        Gap(8)
                        OutlinedButton(onClick = { vm.share(uri) }, modifier = Modifier.weight(1f)) { Text("Share") }
                    }
                }
            }
        }

        if (vm.runLog.isNotEmpty()) item {
            Panel {
                Row(Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Details of this run", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Text(if (showDetails) "Hide" else "${vm.runLog.size} lines", color = Muted, fontSize = 12.sp)
                    if (!vm.running) TextButton(onClick = { vm.clearRunLog(); showDetails = false }) { Text("Clear", color = Muted) }
                }
                if (showDetails) Box(
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).background(Subtle)
                        .verticalScroll(rememberScrollState(Int.MAX_VALUE)).padding(12.dp),
                ) {
                    Text(vm.runLog.takeLast(300).joinToString("\n"), fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp, color = Color(0xFF374151), lineHeight = 15.sp)
                }
            }
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear queue?") }, text = { Text("Remove all ${vm.queue.size} links from the queue.") },
        confirmButton = { TextButton(onClick = { vm.clearQueue(); confirmClear = false }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        containerColor = Color.White,
    )

    // The crawler is paused, waiting for a decision about a page with lots of links.
    vm.linkWarning?.let { w ->
        val host = w.url.substringAfter("://").substringBefore('/')
        AlertDialog(
            onDismissRequest = { },
            title = { Text("⚠ This page has a lot of links") },
            text = {
                Column {
                    Text(
                        "$host links to ${w.links} other pages" +
                            (if (w.depth > 1) ", and following them ${w.depth} levels deep could mean about " +
                                "${if (w.estimate >= 1_000_000) "a million" else "%,d".format(w.estimate)} pages" else "") +
                            ". Sites like Wikipedia link to almost everything, so this can take very long or never really end." +
                            "\n\nWhat should LinkBinder do?",
                        fontSize = 14.sp,
                    )
                    Column(Modifier.padding(top = 12.dp)) {
                        Button(onClick = { vm.answerLinkWarning(FollowDecision.FIRST_N) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Follow only the first ${w.firstN} links")
                        }
                        OutlinedButton(onClick = { vm.answerLinkWarning(FollowDecision.THIS_PAGE_ONLY) },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) { Text("Don't follow — this page only") }
                        OutlinedButton(onClick = { vm.answerLinkWarning(FollowDecision.ALL_UP_TO_LIMIT) },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) { Text("Follow all (stop at ${w.limit} pages)") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.answerLinkWarning(FollowDecision.CANCEL) }) { Text("Cancel run", color = Bad) } },
            containerColor = Color.White,
        )
    }

    // Flagged problems from the run that just finished.
    if (!vm.running && vm.runWarnings.isNotEmpty()) AlertDialog(
        onDismissRequest = { vm.dismissWarnings() },
        title = { Text("Heads-up") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.runWarnings.forEach { Text("• $it", fontSize = 14.sp, modifier = Modifier.padding(bottom = 8.dp)) }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dismissWarnings() }) { Text("OK") } },
        containerColor = Color.White,
    )
}

