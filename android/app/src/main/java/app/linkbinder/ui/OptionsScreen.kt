package app.linkbinder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbinder.MainViewModel
import app.linkbinder.model.FontChoice
import app.linkbinder.model.MarginPreset
import app.linkbinder.model.NumberFormat
import app.linkbinder.model.NumberPosition
import app.linkbinder.model.Orientation
import app.linkbinder.model.PageSize
import app.linkbinder.model.PageTheme
import app.linkbinder.model.ParagraphStyle
import app.linkbinder.model.PdfOptions
import app.linkbinder.model.RunningHeader
import app.linkbinder.model.TextAlign

@Composable
fun OptionsScreen(vm: MainViewModel) {
    val o = vm.options
    val set: (PdfOptions) -> Unit = vm::updateOptions

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item {
            Text("Saved automatically and used for every PDF. The password is never saved.",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        item {
            Group("Document") {
                SettingText("Title", o.title, { set(o.copy(title = it)) }, "Compiled Reading")
                SettingText("Author", o.author, { set(o.copy(author = it)) }, "optional")
                SettingSwitch("Cover page", o.coverPage, { set(o.copy(coverPage = it)) })
                SettingSwitch("Table of contents", o.tableOfContents, { set(o.copy(tableOfContents = it)) },
                    hint = "Clickable, with page numbers")
                SettingSwitch("List every part in the contents", o.tocListsParts, { set(o.copy(tocListsParts = it)) },
                    enabled = o.tableOfContents)
                SettingSwitch("Start each link on a new page", o.newPagePerLink, { set(o.copy(newPagePerLink = it)) })
                SettingSwitch("Show part headings", o.showPartHeadings, { set(o.copy(showPartHeadings = it)) },
                    hint = "“Chapter 1”, “Part 2”… between parts")
                SettingSwitch("Show source link under each title", o.showSourceUrl, { set(o.copy(showSourceUrl = it)) })
            }
        }
        item {
            Group("Page") {
                SettingChoice("Paper size", o.pageSize, PageSize.entries, { it.label }, { set(o.copy(pageSize = it)) })
                SettingChoice("Orientation", o.orientation, Orientation.entries, { it.label }, { set(o.copy(orientation = it)) })
                SettingChoice("Margins", o.margin, MarginPreset.entries, { it.label }, { set(o.copy(margin = it)) })
                if (o.margin == MarginPreset.CUSTOM) SettingSlider("Custom margin", o.customMarginMm, 6f..50f, 1f,
                    { "${it.toInt()} mm" }, { set(o.copy(customMarginMm = it)) })
            }
        }
        item {
            Group("Text") {
                SettingChoice("Font", o.font, FontChoice.entries, { it.label }, { set(o.copy(font = it)) })
                SettingSlider("Font size", o.fontSize, 8f..20f, 0.5f, { "%.1f pt".format(it) }, { set(o.copy(fontSize = it)) })
                SettingSlider("Line spacing", o.lineSpacing, 1.0f..2.2f, 0.05f, { "%.2f×".format(it) }, { set(o.copy(lineSpacing = it)) })
                SettingChoice("Alignment", o.align, TextAlign.entries, { it.label }, { set(o.copy(align = it)) })
                SettingChoice("Paragraphs", o.paragraphStyle, ParagraphStyle.entries, { it.label }, { set(o.copy(paragraphStyle = it)) })
                SettingSwitch("Hyphenation", o.hyphenate, { set(o.copy(hyphenate = it)) }, hint = "Smoother justified text")
                SettingChoice("Page colour", o.theme, PageTheme.entries, { it.label }, { set(o.copy(theme = it)) })
            }
        }
        item {
            Group("Header & footer") {
                SettingSwitch("Page numbers", o.pageNumbers, { set(o.copy(pageNumbers = it)) })
                SettingChoice("Number position", o.numberPosition, NumberPosition.entries, { it.label },
                    { set(o.copy(numberPosition = it)) }, enabled = o.pageNumbers)
                SettingChoice("Number style", o.numberFormat, NumberFormat.entries, { it.label },
                    { set(o.copy(numberFormat = it)) }, enabled = o.pageNumbers)
                SettingChoice("Running header", o.runningHeader, RunningHeader.entries, { it.label },
                    { set(o.copy(runningHeader = it)) })
            }
        }
        item {
            Group("Watermark") {
                SettingText("Watermark text", o.watermark, { set(o.copy(watermark = it)) }, "e.g. CONFIDENTIAL — leave empty for none")
                SettingSlider("Opacity", o.watermarkOpacity, 0.02f..0.4f, 0.02f, { "${(it * 100).toInt()}%" },
                    { set(o.copy(watermarkOpacity = it)) }, enabled = o.watermark.isNotBlank())
            }
        }
        item {
            Group("Protection") {
                SettingText("Password (AES-256)", o.password, { set(o.copy(password = it)) }, "leave empty for none", password = true)
                if (o.password.isNotEmpty() && o.password.length < 8)
                    Text("Short passwords can be guessed — 8+ characters recommended.", color = Bad, fontSize = 12.sp)
                SettingSwitch("Allow printing", o.allowPrinting, { set(o.copy(allowPrinting = it)) })
                SettingSwitch("Allow copying text", o.allowCopying, { set(o.copy(allowCopying = it)) })
                Text("Blocking printing or copying is enforced by PDF readers that respect it.",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
        }
        item {
            OutlinedButton(onClick = { vm.resetOptions() }, modifier = Modifier.fillMaxWidth()) { Text("Reset to defaults") }
        }
    }
}
