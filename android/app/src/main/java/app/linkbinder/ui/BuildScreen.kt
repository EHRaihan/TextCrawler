package app.linkbinder.ui

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbinder.MainViewModel
import app.linkbinder.engine.FollowDecision
import app.linkbinder.engine.Urls
import app.linkbinder.model.Diagnosis
import app.linkbinder.model.ExtractMode
import app.linkbinder.model.FetchMode
import app.linkbinder.model.ImageMode
import app.linkbinder.platform.AiTask
import app.linkbinder.platform.Files
import app.linkbinder.platform.OutputFormat

@Composable
fun BuildScreen(vm: MainViewModel, notify: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    var confirmClear by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Int?>(null) }
    var scanAsk by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var draggingUrl by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val haptic = LocalHapticFeedback.current
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) notify(vm.importFile(uri))
    }
    fun pasteClipboard() {
        val text = clipboard.getText()?.text.orEmpty()
        if (text.isBlank()) notify("Clipboard is empty") else notify(vm.addLinks(text))
    }

    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------------------ link input
        item {
            Panel {
                OutlinedTextField(
                    value = vm.input, onValueChange = { vm.input = it }, enabled = !vm.running,
                    placeholder = { Text("Paste links — or any message, e-mail or list that contains them", color = Muted) },
                    minLines = 2, maxLines = 6, modifier = Modifier.fillMaxWidth().padding(10.dp),
                )
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { importer.launch(arrayOf("*/*")) }, enabled = !vm.running) { Text("Import file") }
                    TextButton(onClick = { scanAsk = true }, enabled = !vm.running && !vm.scanning) {
                        Text(if (vm.scanning) "Scanning…" else "Scan a page")
                    }
                    Box(Modifier.weight(1f))
                    if (vm.input.isBlank()) OutlinedButton(onClick = { pasteClipboard() }, enabled = !vm.running, shape = ButtonShape) { Text("Paste") }
                    else Button(onClick = { notify(vm.addLinks()) }, enabled = !vm.running, shape = ButtonShape) { Text("Add") }
                }
            }
        }

        // ------------------------------------------------------------ queue
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                val sel = vm.queue.count { it.selected }
                SectionTitle(if (vm.queue.isEmpty()) "Queue" else "Queue · ${vm.queue.size}" +
                    if (sel != vm.queue.size) " · $sel ticked" else "", Modifier.padding(start = 4.dp).weight(1f))
                if (vm.queue.isNotEmpty()) {
                    TextButton(onClick = { vm.selectAll(sel != vm.queue.size) }, enabled = !vm.running) {
                        Text(if (sel != vm.queue.size) "Tick all" else "Untick all", color = Muted, fontSize = 13.sp)
                    }
                    TextButton(onClick = { confirmClear = true }, enabled = !vm.running) { Text("Clear", color = Muted, fontSize = 13.sp) }
                }
            }
        }
        if (vm.queue.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AntMark(44, alpha = 0.25f)
                Text("No links yet. Paste them above, share a page to LinkBinder from your browser, or scan an index page.",
                    color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = { pasteClipboard() }, label = { Text("Paste from clipboard") }, enabled = !vm.running)
                    AssistChip(onClick = { scanAsk = true }, label = { Text("Scan an index page") }, enabled = !vm.running)
                }
            }
        }
        if (vm.queue.isNotEmpty()) item {
            Panel {
                vm.queue.forEachIndexed { i, q ->
                    if (i > 0) Divider()
                    key(q.url) { QueueRow(vm, q, dragging = draggingUrl == q.url, offset = if (draggingUrl == q.url) dragOffset else 0f,
                        onRename = { renaming = vm.queue.indexOfFirst { it.url == q.url } },
                        onDrag = { phase, dy, rowH ->
                            when (phase) {
                                0 -> { draggingUrl = q.url; dragOffset = 0f; haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                                1 -> {
                                    dragOffset += dy
                                    val idx = vm.queue.indexOfFirst { it.url == q.url }
                                    if (dragOffset > rowH * 0.6f && idx < vm.queue.lastIndex) {
                                        vm.move(idx, +1); dragOffset -= rowH; haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    } else if (dragOffset < -rowH * 0.6f && idx > 0) {
                                        vm.move(idx, -1); dragOffset += rowH; haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                                else -> { draggingUrl = null; dragOffset = 0f }
                            }
                        }) }
                }
            }
            Text("Drag ≡ to reorder. Tap a link to rename its chapter. Unticked links stay in the queue for later.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        }

        // ------------------------------------------------------------ settings (one pill, details in a sheet)
        item { SettingsPill(vm) { showSettings = true } }

        // ------------------------------------------------------------ build
        item {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                if (!vm.running) Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { vm.testFirst()?.let(notify) }, enabled = !vm.probing && vm.queue.isNotEmpty(),
                        modifier = Modifier.height(54.dp), shape = ButtonShape) { Text(if (vm.probing) "Testing…" else "Test 1st link") }
                    Gap(8)
                    val n = vm.queue.count { it.selected }
                    Button(onClick = { vm.start()?.let(notify) }, modifier = Modifier.weight(1f).height(54.dp), shape = ButtonShape) {
                        Text("Build ${vm.format.label.substringBefore(',').substringBefore(" e-book")}${if (n > 0) " ($n)" else ""}",
                            fontWeight = FontWeight.SemiBold)
                    }
                } else Row {
                    OutlinedButton(onClick = { vm.togglePause() }, modifier = Modifier.weight(1f).height(54.dp),
                        shape = ButtonShape) { Text(if (vm.paused) "Resume" else "Pause") }
                    Gap(8)
                    OutlinedButton(onClick = { vm.cancel() }, modifier = Modifier.weight(1f).height(54.dp),
                        shape = ButtonShape) { Text("Cancel") }
                }
                if (vm.running) AntCrawl(vm.progress, paused = vm.paused, modifier = Modifier.padding(top = 10.dp))
                if (vm.status.isNotEmpty() && (vm.running || vm.result == null)) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(vm.status, color = Muted, fontSize = 13.sp, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
                }
            }
        }
        vm.result?.let { r -> if (!vm.running) item { ResultCard(vm, r, notify) } }
        if (!vm.running && vm.failures.isNotEmpty()) item { FailuresCard(vm, notify) }

        if (vm.runLog.isNotEmpty()) item {
            Panel {
                Row(Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(horizontal = 16.dp, vertical = 10.dp),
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

    // ------------------------------------------------------------ dialogs
    if (showSettings) SettingsSheet(vm) { showSettings = false }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear queue?") }, text = { Text("Remove all ${vm.queue.size} links from the queue.") },
        confirmButton = { TextButton(onClick = { vm.clearQueue(); confirmClear = false }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        containerColor = Color.White,
    )

    renaming?.let { i ->
        val q = vm.queue.getOrNull(i)
        if (q == null) renaming = null else {
            var text by remember(i) { mutableStateOf(q.title) }
            AlertDialog(
                onDismissRequest = { renaming = null },
                title = { Text("Title in the book") },
                text = {
                    Column {
                        Text(q.url, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("The page's own title", color = Muted) },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                        Row(Modifier.padding(top = 4.dp)) {
                            TextButton(onClick = { repeat(i) { k -> vm.move(i - k, -1) }; renaming = null }, enabled = i > 0) { Text("Move to top") }
                            TextButton(onClick = { repeat(vm.queue.lastIndex - i) { k -> vm.move(i + k, +1) }; renaming = null },
                                enabled = i < vm.queue.lastIndex) { Text("Move to bottom") }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { vm.rename(i, text); renaming = null }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { vm.rename(i, ""); renaming = null }) { Text("Use page title") } },
                containerColor = Color.White,
            )
        }
    }

    if (scanAsk) {
        var url by remember { mutableStateOf(Urls.extractLinks(vm.input).firstOrNull() ?: vm.queue.firstOrNull()?.url ?: "") }
        AlertDialog(
            onDismissRequest = { scanAsk = false },
            title = { Text("Scan a page for links") },
            text = {
                Column {
                    Text("Paste a contents page, archive, docs home or site address. LinkBinder lists its chapter links, " +
                        "feed and sitemap entries so you can tick the ones you want.", fontSize = 14.sp, color = Muted)
                    OutlinedTextField(url, { url = it }, singleLine = true, placeholder = { Text("https://…", color = Muted) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton(onClick = { scanAsk = false; vm.scan(url)?.let(notify) }) { Text("Scan") } },
            dismissButton = { TextButton(onClick = { scanAsk = false }) { Text("Cancel") } },
            containerColor = Color.White,
        )
    }

    vm.found?.let { list -> FoundDialog(vm, list, notify) }
    vm.probe?.let { p ->
        AlertDialog(
            onDismissRequest = { vm.probe = null },
            title = { Text(if (p.error != null) "First link failed" else "First link: looks good") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (p.error != null) {
                        Text(p.diagnosis?.label ?: "Failed", fontWeight = FontWeight.SemiBold, color = Bad)
                        Text(p.error, fontSize = 13.sp, color = Muted, modifier = Modifier.padding(top = 4.dp))
                        Text(diagnosisHelp(p.diagnosis), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    } else {
                        Text(p.title, fontWeight = FontWeight.SemiBold)
                        Text("${p.kind} · %,d words on this page".format(p.words), color = Muted, fontSize = 13.sp)
                        if (p.diagnosis == Diagnosis.EMPTY) Text(diagnosisHelp(p.diagnosis), color = Bad, fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp))
                        p.preview.forEach {
                            Text(it.take(220) + if (it.length > 220) "…" else "", fontSize = 13.sp,
                                modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.probe = null }) { Text("OK") } },
            containerColor = Color.White,
        )
    }

    vm.verifyUrl?.let { url -> VerifyDialog(url, onDone = { vm.verifyUrl = null; vm.retryFailed()?.let(notify) },
        onCancel = { vm.verifyUrl = null }) }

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

private fun diagnosisHelp(d: Diagnosis?): String = when (d) {
    Diagnosis.NEEDS_JS, Diagnosis.EMPTY -> "The page builds its text with JavaScript. Set Fetching to “Always render JavaScript” " +
        "in Website settings, or use Retry with JS after building."
    Diagnosis.BOT_CHECK -> "The site shows a bot check. After building, tap “Verify in browser”, pass the check, then retry."
    Diagnosis.BLOCKED -> "The site refused LinkBinder (HTTP 403). In Auto mode it already tried the browser engine; after " +
        "building, “Open in browser” lets you pass any check, then retry."
    Diagnosis.LOGIN -> "The page needs you to be signed in. After building, tap “Sign in in browser”, sign in, then retry."
    Diagnosis.RATE_LIMITED -> "The site is asking for fewer requests. Raise the delay between requests and try later."
    Diagnosis.NOT_FOUND -> "The address doesn't exist (any more). Check the link."
    Diagnosis.NETWORK -> "Check the internet connection and try again."
    else -> "Check the link, or try again later."
}

// ---------------------------------------------------------------- output
@Composable
private fun OutputCard(vm: MainViewModel) {
    Panel {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            SettingChoice("Save as", vm.format, OutputFormat.entries, { it.label }, { vm.updateFormat(it) }, enabled = !vm.running)
            SettingSwitch("One file per link", vm.separateFiles, { vm.updateSeparate(it) }, enabled = !vm.running,
                hint = if (vm.separateFiles) "For unrelated articles" else "Off: one combined file, in queue order")
            SettingChoice("Images", vm.crawl.images, ImageMode.entries, { it.label }, { vm.updateCrawl(vm.crawl.copy(images = it)) },
                enabled = !vm.running)
            SettingSwitch("Remove built links from the queue", vm.removeBuilt, { vm.updateRemoveBuilt(it) },
                hint = "Use the queue as a read-later inbox")
        }
    }
}

// ---------------------------------------------------------------- website settings
@Composable
private fun WebsiteSettings(vm: MainViewModel) {
    val c = vm.crawl
    val set: (app.linkbinder.model.CrawlSettings) -> Unit = vm::updateCrawl
    val host = vm.rulesHost
    val custom = c.contentSelector.isNotBlank() || c.linkSelector.isNotBlank() || c.nextSelector.isNotBlank() ||
        c.excludeSelector.isNotBlank() || c.onlyMatching.isNotBlank() || c.skipMatching.isNotBlank() ||
        c.fetchMode != FetchMode.AUTO || c.extractMode != ExtractMode.FULL || c.autoScroll || c.clickSelector.isNotBlank()
    val summary = buildList {
        add(c.fetchMode.label.substringBefore(" ("))
        if (c.extractMode != ExtractMode.FULL) add(c.extractMode.label)
        if (custom) add("custom rules")
        if (host != null && host in vm.siteRules) add("saved for $host")
    }.joinToString(" · ")
    Drawer("Website settings", summary) {
        if (host != null) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
            if (custom || host in vm.siteRules) Box(Modifier.size(8.dp).background(Accent, CircleShape))
            Text(if (host in vm.siteRules) "  Saved rules for $host are used for its links." else "  Remember these settings for $host?",
                fontSize = 13.sp, color = Muted, modifier = Modifier.weight(1f))
        }
        if (host != null) Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { vm.saveRulesForHost(host) }) { Text(if (host in vm.siteRules) "Update rules" else "Save for this site") }
            if (host in vm.siteRules) {
                TextButton(onClick = { vm.loadRulesForHost(host) }) { Text("Load") }
                TextButton(onClick = { vm.forgetRulesForHost(host) }) { Text("Forget", color = Muted) }
            }
        }
        SectionTitle("Fetching", Modifier.padding(top = 8.dp))
        SettingChoice("Pages are read with", c.fetchMode, FetchMode.entries, { it.label }, { set(c.copy(fetchMode = it)) })
        SettingSwitch("Respect robots.txt", c.respectRobots, { set(c.copy(respectRobots = it)) },
            hint = "Skip pages a site asks crawlers not to open (links you add are always opened)")
        SettingSlider("Delay between requests", c.delaySec.toFloat(), 0f..10f, 0.5f,
            { "%.1f s".format(it) }, { set(c.copy(delaySec = it.toDouble())) })
        SettingSlider("Max pages per link", c.maxPagesPerLink.toFloat(), 10f..1000f, 10f,
            { it.toInt().toString() }, { set(c.copy(maxPagesPerLink = it.toInt())) })
        SettingSlider("Retries on network errors", c.retries.toFloat(), 0f..6f, 1f,
            { it.toInt().toString() }, { set(c.copy(retries = it.toInt())) })

        SectionTitle("What to keep", Modifier.padding(top = 12.dp))
        SettingChoice("Extract", c.extractMode, ExtractMode.entries, { it.label }, { set(c.copy(extractMode = it)) })
        if (c.extractMode == ExtractMode.KEYWORDS)
            SettingText("Keywords (comma-separated)", c.keywords, { set(c.copy(keywords = it)) }, "e.g. install, config")
        SettingSwitch("Clean recipe cards", c.cleanRecipes, { set(c.copy(cleanRecipes = it)) },
            hint = "Recipe pages become just ingredients and steps, without the life story")
        if (c.cleanRecipes) Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Servings ", color = Muted, fontSize = 13.sp)
            listOf(0.5, 1.0, 2.0, 3.0).forEach { f ->
                FilterChip(selected = c.recipeScale == f, onClick = { set(c.copy(recipeScale = f)) },
                    label = { Text(if (f == 0.5) "½×" else "${f.toInt()}×") }, shape = ButtonShape, border = null,
                    colors = FilterChipDefaults.filterChipColors(containerColor = Subtle, selectedContainerColor = AccentMuted,
                        selectedLabelColor = Accent))
            }
        }
        SettingSlider("Q&A: answers kept", c.threadAnswers.toFloat(), 0f..20f, 1f,
            { if (it.toInt() == 0) "all" else "top ${it.toInt()}" }, { set(c.copy(threadAnswers = it.toInt())) })
        SettingSlider("Comments under each post", c.threadComments.toFloat(), -1f..10f, 1f,
            { when (it.toInt()) { -1 -> "all"; 0 -> "none"; else -> "first ${it.toInt()}" } }, { set(c.copy(threadComments = it.toInt())) })
        SettingText("Content body (CSS or XPath)", c.contentSelector, { set(c.copy(contentSelector = it)) }, "auto")
        SettingText("Remove elements (CSS or XPath)", c.excludeSelector, { set(c.copy(excludeSelector = it)) },
            "e.g. .author-note, #comments")

        SectionTitle("Series & boundaries", Modifier.padding(top = 12.dp))
        SettingText("Sub-part links (CSS or XPath)", c.linkSelector, { set(c.copy(linkSelector = it)) }, "auto")
        SettingText("Next-page link (CSS or XPath)", c.nextSelector, { set(c.copy(nextSelector = it)) }, "auto")
        SettingText("Only URLs matching", c.onlyMatching, { set(c.copy(onlyMatching = it)) }, "e.g. /docs/*")
        SettingText("Skip URLs matching", c.skipMatching, { set(c.copy(skipMatching = it)) }, "e.g. */tag/*, /author/")

        SectionTitle("JavaScript pages", Modifier.padding(top = 12.dp))
        SettingSwitch("Auto-scroll infinite pages", c.autoScroll, { set(c.copy(autoScroll = it)) },
            hint = "Scrolls down until no more content loads", enabled = c.fetchMode != FetchMode.HTTP)
        SettingText("Click before extracting (CSS)", c.clickSelector, { set(c.copy(clickSelector = it)) }, "e.g. .load-more",
            enabled = c.fetchMode != FetchMode.HTTP)
        TextButton(onClick = { set(app.linkbinder.model.CrawlSettings(images = c.images)) }) { Text("Reset website settings", color = Muted) }
    }
}

// ---------------------------------------------------------------- AI
@Composable
private fun AiDrawer(vm: MainViewModel) {
    val a = vm.ai
    Drawer("AI processing (optional)", if (a.enabled) "${a.task.label} · ${a.model.ifBlank { "no model set" }}" else "Off") {
        SettingSwitch("Use an AI model after extracting", a.enabled, { vm.updateAi(a.copy(enabled = it)) },
            hint = "Off: LinkBinder never contacts anything but the pages you add")
        if (a.enabled) {
            SettingChoice("Task", a.task, AiTask.entries, { it.label }, { vm.updateAi(a.copy(task = it)) })
            Text(a.task.hint, color = Muted, fontSize = 12.sp)
            if (a.task == AiTask.CUSTOM) SettingText("Instruction", a.customPrompt, { vm.updateAi(a.copy(customPrompt = it)) },
                "e.g. Extract only dates, formulas and definitions")
            SettingText("Server address (OpenAI-compatible)", a.baseUrl, { vm.updateAi(a.copy(baseUrl = it)) }, "http://192.168.1.5:11434/v1")
            SettingText("Model", a.model, { vm.updateAi(a.copy(model = it)) }, "e.g. llama3.2, gpt-4o-mini, gemini-2.0-flash")
            SettingText("API key (if the service needs one)", a.apiKey, { vm.updateAi(a.copy(apiKey = it)) }, "kept on this phone", password = true)
            Text("Works with Ollama or LM Studio on your computer, or services like OpenRouter, Groq, OpenAI and Gemini " +
                "(their OpenAI-compatible address). The page text is sent to that address. If it fails, the original text is kept.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        }
    }
}

// ---------------------------------------------------------------- results
@Composable
private fun ResultCard(vm: MainViewModel, r: app.linkbinder.RunResult, notify: (String) -> Unit) {
    Panel {
        Column(Modifier.padding(16.dp)) {
            Text(if (r.names.size == 1) r.names[0] else "${r.names.size} files saved", fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val facts = buildList {
                add(Files.humanSize(r.sizeBytes))
                if (r.pages > 0) add("${r.pages} pages")
                add("%,d words".format(r.words))
                add("~%,d AI tokens".format(r.tokens))
            }.filter { it.isNotEmpty() }
            Text(facts.joinToString(" · "), color = Muted, fontSize = 13.sp, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
            Text("Saved in Downloads/LinkBinder", color = Muted, fontSize = 12.sp)
            Row(Modifier.padding(top = 10.dp)) {
                Button(onClick = { vm.open(r.uris[0])?.let(notify) }, shape = ButtonShape, modifier = Modifier.weight(1f)) {
                    Text(if (r.uris.size > 1) "Open first" else "Open")
                }
                Gap(8)
                OutlinedButton(onClick = { vm.share(r.uris[0]) }, shape = ButtonShape, modifier = Modifier.weight(1f)) { Text("Share") }
            }
            if (r.names.size > 1) r.names.drop(1).take(8).forEachIndexed { i, n ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(n, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.open(r.uris[i + 1])?.let(notify) }) { Text("Open") }
                }
            }
        }
    }
}

@Composable
private fun FailuresCard(vm: MainViewModel, notify: (String) -> Unit) {
    Panel {
        Column(Modifier.padding(16.dp)) {
            Text(if (vm.failures.size == 1) "1 link needs attention" else "${vm.failures.size} links need attention", fontWeight = FontWeight.SemiBold, color = Bad)
            vm.failures.take(12).forEach { f ->
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.diagnosis.label, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        Text(f.url.substringAfter("://"), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    when (f.diagnosis) {
                        Diagnosis.NEEDS_JS, Diagnosis.EMPTY -> TextButton(onClick = { vm.retryFailed(withJs = true)?.let(notify) }) { Text("Retry with JS") }
                        Diagnosis.BOT_CHECK, Diagnosis.LOGIN, Diagnosis.BLOCKED -> TextButton(onClick = { vm.verifyUrl = f.url }) { Text(f.diagnosis.fix) }
                        Diagnosis.RATE_LIMITED -> TextButton(onClick = { vm.retryFailed(slower = true)?.let(notify) }) { Text("Retry slower") }
                        Diagnosis.NOT_FOUND -> {}
                        else -> TextButton(onClick = { vm.retryFailed()?.let(notify) }) { Text("Retry") }
                    }
                }
            }
            Row(Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { vm.retryFailed()?.let(notify) }, shape = ButtonShape) { Text("Retry failed (${vm.failures.size})") }
                Gap(8)
                TextButton(onClick = { vm.buildWithoutFailed()?.let(notify) }) { Text("Build without them") }
            }
        }
    }
}

@Composable
private fun FoundDialog(vm: MainViewModel, list: List<app.linkbinder.engine.Found>, notify: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val checked = remember(list) { mutableStateOf(list.map { it.source != "page link" }.toBooleanArray()) }
    Dialog(onDismissRequest = { vm.found = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(0.94f).heightIn(max = 640.dp).background(Color.White, CardShape).padding(16.dp)) {
            Text(if (list.isEmpty()) "No links found" else "${list.size} links found", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            if (list.isEmpty()) {
                Text("Nothing usable on that page, its feed or sitemap. Check the address, or try Fetching = Always render JavaScript.",
                    color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                TextButton(onClick = { vm.found = null }) { Text("Close") }
                return@Column
            }
            OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search", color = Muted) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            val shown = list.indices.filter { i ->
                query.isBlank() || list[i].title.contains(query, true) || list[i].url.contains(query, true)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${checked.value.count { it }} ticked", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { checked.value = checked.value.copyOf().also { a -> shown.forEach { a[it] = true } } }) { Text("Tick shown") }
                TextButton(onClick = { checked.value = checked.value.copyOf().also { a -> shown.forEach { a[it] = false } } }) { Text("Untick shown") }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                itemsIndexed(shown) { _, i ->
                    val f = list[i]
                    Row(Modifier.fillMaxWidth().clickable { checked.value = checked.value.copyOf().also { it[i] = !it[i] } },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked.value[i], { v -> checked.value = checked.value.copyOf().also { it[i] = v } },
                            colors = CheckboxDefaults.colors(checkedColor = Accent))
                        Column(Modifier.weight(1f)) {
                            Text(f.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${f.source} · ${Urls.pathQuery(f.url)}", fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { vm.found = null }) { Text("Cancel") }
                Box(Modifier.weight(1f))
                Button(onClick = { notify(vm.addFound(list.filterIndexed { i, _ -> checked.value[i] })) },
                    enabled = checked.value.any { it }, shape = ButtonShape) {
                    Icon(Icons.Filled.Add, null); Gap(4); Text("Add ${checked.value.count { it }}")
                }
            }
        }
    }
}

/** A visible browser page to pass a bot check or sign in; its cookies are used for the retry, then cleared. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VerifyDialog(url: String, onDone: () -> Unit, onCancel: () -> Unit) {
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.White)) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text("Verify or sign in", fontWeight = FontWeight.SemiBold)
                    Text("Then tap Done to retry. Cookies are cleared after the run.", fontSize = 12.sp, color = Muted)
                }
                TextButton(onClick = onCancel) { Text("Cancel", color = Muted) }
                Button(onClick = onDone, shape = ButtonShape) { Text("Done") }
            }
            Divider()
            AndroidView(factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl(url)
                }
            }, modifier = Modifier.fillMaxSize(), onRelease = { it.destroy() })
        }
    }
}

/** One queue row. [onDrag] gets (0 = start, 1 = move, 2 = end, delta y, row height in px) from the ≡ handle. */
@Composable
private fun QueueRow(vm: MainViewModel, q: app.linkbinder.model.QueueItem, dragging: Boolean, offset: Float,
                     onRename: () -> Unit, onDrag: (Int, Float, Float) -> Unit) {
    var rowH by remember { mutableFloatStateOf(150f) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .onSizeChanged { rowH = it.height.toFloat() }
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer { translationY = offset; shadowElevation = if (dragging) 8f else 0f }
            .background(if (dragging) AccentMuted else CardBg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = q.selected, onCheckedChange = { vm.toggle(vm.queue.indexOf(q)) }, enabled = !vm.running,
            colors = CheckboxDefaults.colors(checkedColor = Accent))
        Column(Modifier.weight(1f).clickable(enabled = !vm.running, onClick = onRename).padding(vertical = 6.dp)) {
            Text(q.title.ifBlank { q.url.substringAfter("://").substringAfter('/').ifBlank { q.url.substringAfter("://") } },
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                color = if (q.selected) Ink else Muted)
            Text(Urls.hostKey(q.url).ifBlank { q.url }.replace(app.linkbinder.engine.LOCAL_HOST, "imported file"),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, color = Muted)
        }
        IconButton(onClick = { vm.remove(vm.queue.indexOf(q)) }, enabled = !vm.running) { Icon(Icons.Filled.Close, "Remove", tint = Muted) }
        // Drag handle: hold and move up/down to reorder.
        Box(Modifier.size(44.dp).pointerInput(vm.running) {
            if (vm.running) return@pointerInput
            detectDragGestures(
                onDragStart = { onDrag(0, 0f, rowH) },
                onDragEnd = { onDrag(2, 0f, rowH) },
                onDragCancel = { onDrag(2, 0f, rowH) },
                onDrag = { change, amount -> change.consume(); onDrag(1, amount.y, rowH) },
            )
        }, contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Menu, "Drag to reorder", tint = if (vm.running) Hairline else Muted)
        }
    }
}

/** One compact line for everything that shapes a build; tap it for the full settings sheet. */
@Composable
private fun SettingsPill(vm: MainViewModel, onOpen: () -> Unit) {
    val c = vm.crawl
    val custom = c.contentSelector.isNotBlank() || c.linkSelector.isNotBlank() || c.nextSelector.isNotBlank() ||
        c.excludeSelector.isNotBlank() || c.onlyMatching.isNotBlank() || c.skipMatching.isNotBlank() || c.followLinks ||
        c.extractMode != ExtractMode.FULL || vm.ai.enabled
    val js = when (c.fetchMode) { FetchMode.AUTO -> "JS when needed"; FetchMode.HTTP -> "no JS"; FetchMode.JS -> "JS on" }
    val summary = listOf(vm.format.label.substringBefore(',').substringBefore(" e-book"), c.images.label, js) +
        (if (vm.separateFiles) listOf("one file per link") else emptyList())
    Row(Modifier.fillMaxWidth().clip(CardShape).background(CardBg).clickable(onClick = onOpen).heightIn(min = 52.dp)
        .padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("⚙", color = Muted, fontSize = 18.sp)
        Gap(10)
        Column(Modifier.weight(1f)) {
            Text("Build settings", color = Ink, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(summary.joinToString(" · "), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (custom) { Box(Modifier.size(8.dp).background(Accent, CircleShape)); Gap(8) }
        Icon(Icons.Filled.KeyboardArrowUp, "Open settings", tint = Muted)
    }
}

/** Output, website settings, following links and AI: everything that used to crowd the Build tab. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(vm: MainViewModel, onClose: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onClose, containerColor = CanvasBg,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Build settings", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = Ink, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("Done", color = Accent) }
                }
            }
            item { SectionTitle("Output", Modifier.padding(start = 4.dp)) }
            item { OutputCard(vm) }
            item { SectionTitle("Reading the sites", Modifier.padding(start = 4.dp, top = 4.dp)) }
            item { WebsiteSettings(vm) }
            item {
                Panel {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        val c = vm.crawl
                        SettingSwitch("Follow every link on the page", c.followLinks, { vm.updateCrawl(c.copy(followLinks = it)) },
                            hint = if (c.followLinks) "Opens each link in the page's content one by one, in order"
                            else "Off: chapter lists and “next” links are detected automatically. Keep off for Wikipedia-style sites.",
                            enabled = !vm.running)
                        if (c.followLinks) SettingSlider("How deep to follow", c.followDepth.toFloat(), 1f..3f, 1f,
                            { if (it.toInt() == 1) "1 · links on the page" else "${it.toInt()} · links of links" },
                            { vm.updateCrawl(c.copy(followDepth = it.toInt())) }, enabled = !vm.running)
                    }
                }
            }
            item { AiDrawer(vm) }
        }
    }
}
