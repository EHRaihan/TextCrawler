package app.linkbinder.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbinder.MainViewModel
import app.linkbinder.model.Block
import app.linkbinder.model.FontChoice
import app.linkbinder.model.ItemResult
import app.linkbinder.model.LayoutPreset
import app.linkbinder.model.MarginPreset
import app.linkbinder.model.NumberFormat
import app.linkbinder.model.NumberPosition
import app.linkbinder.model.Orientation
import app.linkbinder.model.PageSize
import app.linkbinder.model.ParagraphStyle
import app.linkbinder.model.Part
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.RunningHeader
import app.linkbinder.model.TextAlign
import app.linkbinder.pdf.PdfBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun OptionsScreen(vm: MainViewModel, notify: (String) -> Unit) {
    val o = vm.options
    val set: (PdfOptions) -> Unit = vm::updateOptions

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { PresetChips(o, set) }
        item { PreviewCard(o, onExpand = { vm.showPreview = true }) }
        item {
            Group("Document") {
                SettingText("Title", o.title, { set(o.copy(title = it)) }, "Compiled Reading")
                SettingText("Author", o.author, { set(o.copy(author = it)) }, "optional")
                SettingSwitch("Cover page", o.coverPage, { set(o.copy(coverPage = it)) })
                SettingSwitch("Table of contents", o.tableOfContents, { set(o.copy(tableOfContents = it)) },
                    hint = "With page numbers")
                SettingSwitch("Clickable links", o.clickableToc, { set(o.copy(clickableToc = it)) },
                    hint = "Tap an entry to jump to it. Off for plain printouts", enabled = o.tableOfContents, indent = 20)
                SettingSwitch("List every part in the contents", o.tocListsParts, { set(o.copy(tocListsParts = it)) },
                    enabled = o.tableOfContents, indent = 20)
                SettingSwitch("PDF sidebar bookmarks", o.bookmarks, { set(o.copy(bookmarks = it)) },
                    hint = "Each link in the reader's outline, parts nested underneath")
                SettingSwitch("Start each link on a new page", o.newPagePerLink, { set(o.copy(newPagePerLink = it)) })
                SettingSwitch("Show part headings", o.showPartHeadings, { set(o.copy(showPartHeadings = it)) },
                    hint = "“Chapter 1”, “Part 2”… between parts")
                SettingSwitch("Show source link under each title", o.showSourceUrl, { set(o.copy(showSourceUrl = it)) })
                SettingSwitch("Show capture date", o.captureDate, { set(o.copy(captureDate = it)) },
                    hint = "“Captured 2 December 2026” under each title, for archiving")
            }
        }
        item {
            Group("Page & typography") {
                SettingChoice("Paper size", o.pageSize, PageSize.entries, { it.label }, { set(o.copy(pageSize = it)) })
                SettingChoice("Orientation", o.orientation, Orientation.entries, { it.label }, { set(o.copy(orientation = it)) })
                SettingChoice("Margins", o.margin, MarginPreset.entries, { it.label }, { set(o.copy(margin = it)) })
                if (o.margin == MarginPreset.CUSTOM) SettingSlider("Custom margin", o.customMarginMm, 6f..50f, 1f,
                    { "${it.toInt()} mm" }, { set(o.copy(customMarginMm = it)) })
                FontSetting(vm, notify)
                SettingSlider("Font size", o.fontSize, 8f..20f, 0.5f, { "%.1f pt".format(it) }, { set(o.copy(fontSize = it)) })
            }
        }
        item {
            Drawer("Fine-tune text", "${"%.2f".format(o.lineSpacing)}× lines · ${o.align.label} · ${o.paragraphStyle.label}") {
                SettingSlider("Line height", o.lineSpacing, 1.0f..2.2f, 0.05f, { "%.2f×".format(it) }, { set(o.copy(lineSpacing = it)) })
                SettingChoice("Alignment", o.align, TextAlign.entries, { it.label }, { set(o.copy(align = it)) })
                SettingChoice("Paragraphs", o.paragraphStyle, ParagraphStyle.entries, { it.label }, { set(o.copy(paragraphStyle = it)) })
                SettingSwitch("Hyphenation", o.hyphenate, { set(o.copy(hyphenate = it)) }, hint = "Smoother justified text")
                SettingSwitch("Keep web links clickable", o.webLinks, { set(o.copy(webLinks = it)) },
                    hint = "Links in the text open in the browser. Off: plain text")
            }
        }
        item {
            val summary = buildList {
                add(if (o.pageNumbers) "Page numbers ${o.numberPosition.label.lowercase()}" else "No page numbers")
                if (o.runningHeader != RunningHeader.NONE) add("header")
                if (o.watermark.isNotBlank()) add("watermark")
            }.joinToString(" · ")
            Drawer("Headers, footers & watermark", summary) {
                SettingSwitch("Page numbers", o.pageNumbers, { set(o.copy(pageNumbers = it)) })
                SettingChoice("Number position", o.numberPosition, NumberPosition.entries, { it.label },
                    { set(o.copy(numberPosition = it)) }, enabled = o.pageNumbers)
                SettingChoice("Number style", o.numberFormat, NumberFormat.entries, { it.label },
                    { set(o.copy(numberFormat = it)) }, enabled = o.pageNumbers)
                SettingChoice("Running header", o.runningHeader, RunningHeader.entries, { it.label },
                    { set(o.copy(runningHeader = it)) })
                SettingText("Watermark text", o.watermark, { set(o.copy(watermark = it)) }, "e.g. CONFIDENTIAL — empty for none")
                SettingSlider("Watermark opacity", o.watermarkOpacity, 0.02f..0.4f, 0.02f, { "${(it * 100).toInt()}%" },
                    { set(o.copy(watermarkOpacity = it)) }, enabled = o.watermark.isNotBlank())
            }
        }
        item {
            val summary = when {
                o.password.isNotEmpty() -> "AES-256 password set"
                !o.allowPrinting || !o.allowCopying -> "Restricted, no password"
                else -> "Off"
            }
            Drawer("Protection", summary) {
                SettingText("Password (AES-256)", o.password, { set(o.copy(password = it)) }, "leave empty for none", password = true)
                if (o.password.isNotEmpty() && o.password.length < 8)
                    Text("Short passwords can be guessed — 8+ characters recommended.", color = Bad, fontSize = 12.sp)
                SettingSwitch("Allow printing", o.allowPrinting, { set(o.copy(allowPrinting = it)) })
                SettingSwitch("Allow copying text", o.allowCopying, { set(o.copy(allowCopying = it)) })
                Text("The password is never saved. Print/copy blocks are enforced by readers that respect them.",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
        }
        item {
            OutlinedButton(onClick = { vm.resetOptions() }, modifier = Modifier.fillMaxWidth(), shape = ButtonShape) {
                Text("Reset to defaults")
            }
        }
    }

    if (vm.showPreview) FullPreview(o) { vm.showPreview = false }
}

@Composable
private fun PresetChips(o: PdfOptions, set: (PdfOptions) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Column {
        SectionTitle("Presets", Modifier.padding(start = 4.dp, bottom = 6.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LayoutPreset.entries.forEach { p ->
                FilterChip(
                    selected = p.matches(o),
                    onClick = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); set(p.applyTo(o)) },
                    label = { Text(p.label) },
                    shape = ButtonShape,
                    colors = FilterChipDefaults.filterChipColors(containerColor = CardBg, selectedContainerColor = AccentMuted,
                        selectedLabelColor = Accent, labelColor = Ink),
                    border = null,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ live preview
private val sampleItems: List<ItemResult> by lazy {
    val p1 = "The road out of the valley was older than anyone in the village could remember. It followed the river " +
        "for a while, then climbed through <i>pine woods</i> where the air turned cold and still, and the only " +
        "sound was the creak of the cart and the <b>slow breathing</b> of the horse."
    val p2 = "By evening they reached the ridge. Below them the plain opened out, gold and grey, crossed by roads " +
        "that led to towns they had only read about in <a href=\"https://example.com/atlas\">the old atlas</a>. " +
        "Nobody spoke. There was nothing to say that the view did not already say better."
    val p3 = "They made camp under the last of the trees and agreed to start again at first light, before the heat."
    listOf(ItemResult("https://example.com/stories/chapter-1", "Chapter 1: The Long Road",
        mutableListOf(Part("Chapter 1", "https://example.com/stories/chapter-1", mutableListOf(
            Block(Block.Kind.P, p1), Block(Block.Kind.H, "Over the ridge", 2), Block(Block.Kind.P, p2),
            Block(Block.Kind.P, p3), Block(Block.Kind.P, p1), Block(Block.Kind.P, p2),
        )))))
}

/** What the preview draws: the first content page, as it will look (no cover or contents in front of it). */
private fun previewOptions(o: PdfOptions) = o.copy(coverPage = false, tableOfContents = false, password = "")

@Composable
private fun rememberPreview(o: PdfOptions, widthPx: Int): Bitmap? {
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(o, widthPx) {
        if (widthPx <= 0) return@LaunchedEffect
        delay(60)   // coalesce slider drags
        bmp = withContext(Dispatchers.Default) {
            runCatching { PdfBuilder(previewOptions(o)).preview(sampleItems, widthPx) }.getOrNull()
        }
    }
    return bmp
}

@Composable
private fun PreviewCard(o: PdfOptions, onExpand: () -> Unit) {
    Column {
        SectionTitle("Live preview · tap to enlarge", Modifier.padding(start = 4.dp, bottom = 6.dp))
        BoxWithConstraints(Modifier.fillMaxWidth().background(CanvasBg).clickable(onClick = onExpand).padding(vertical = 4.dp),
            contentAlignment = Alignment.Center) {
            val pageW = maxWidth * 0.58f
            val px = with(LocalDensity.current) { pageW.roundToPx() } * 2   // 2× for crisp small text
            val bmp = rememberPreview(o, px)
            val ratio = PageAspect.of(o)
            Box(Modifier.width(pageW).aspectRatio(1f / ratio).shadow(3.dp, RoundedCornerShape(2.dp)).background(Color.White)) {
                bmp?.let { Image(it.asImageBitmap(), contentDescription = "Preview of a page", modifier = Modifier.fillMaxSize()) }
            }
        }
    }
}

private object PageAspect {
    fun of(o: PdfOptions): Float {
        val w = o.pageSize.widthPt; val h = o.pageSize.heightPt
        return if (o.orientation == Orientation.LANDSCAPE) w / h else h / w
    }
}

@Composable
private fun FullPreview(o: PdfOptions, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var ox by remember { mutableFloatStateOf(0f) }
        var oy by remember { mutableFloatStateOf(0f) }
        BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xF01C1C1E))) {
            val pageW = minOf(maxWidth * 0.92f, maxHeight * 0.85f / PageAspect.of(o))
            val px = with(LocalDensity.current) { pageW.roundToPx() } * 2
            val bmp = rememberPreview(o, px)
            Box(Modifier.align(Alignment.Center).width(pageW).aspectRatio(1f / PageAspect.of(o))
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 4f)
                        ox = if (scale == 1f) 0f else ox + pan.x; oy = if (scale == 1f) 0f else oy + pan.y
                    }
                }
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = ox, translationY = oy)
                .background(Color.White)) {
                bmp?.let { Image(it.asImageBitmap(), contentDescription = "Preview of a page", modifier = Modifier.fillMaxSize()) }
            }
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${o.pageSize.label} · ${o.font.label.substringBefore(" (")} ${"%.1f".format(o.fontSize)} pt · pinch to zoom",
                    color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Close", color = Color.White, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

// ------------------------------------------------------------------ font picker
@Composable
private fun FontSetting(vm: MainViewModel, notify: (String) -> Unit) {
    val o = vm.options
    var open by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) notify(vm.importFont(uri))
    }
    fun labelOf(f: FontChoice) = if (f == FontChoice.CUSTOM) o.customFontName.ifBlank { "Custom font" } else f.label
    Row(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Font", Modifier.weight(1f), color = Ink)
        Text(labelOf(o.font), color = Muted)
        Text("  ›", color = Muted)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Font") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val choices = FontChoice.entries.filter { it != FontChoice.CUSTOM || o.customFontPath.isNotBlank() }
                choices.forEach { c ->
                    Row(Modifier.fillMaxWidth().clickable { vm.updateOptions(o.copy(font = c)); open = false }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = c == o.font, onClick = { vm.updateOptions(o.copy(font = c)); open = false })
                        Text(labelOf(c))
                    }
                }
                Divider()
                TextButton(onClick = { open = false; picker.launch(arrayOf("*/*")) }, modifier = Modifier.padding(top = 4.dp)) {
                    Text("Load custom font (.ttf / .otf)…")
                }
                Text("Fonts are embedded in the PDF, only with the letters it uses.", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        containerColor = Color.White,
    )
}
