package app.linkbinder.ui

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbinder.MainViewModel
import app.linkbinder.platform.HistoryEntry
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryScreen(vm: MainViewModel, notify: (String) -> Unit) {
    var confirmClearAll by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Group("History settings") {
                SettingSwitch("Keep a history of runs", vm.keepHistory, { vm.changeKeepHistory(it) },
                    hint = "Stored only on this phone. Turning it off deletes it.")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                SectionTitle("Past runs", Modifier.padding(start = 4.dp).weight(1f))
                if (vm.history.isNotEmpty()) TextButton(onClick = { confirmClearAll = true }) { Text("Clear all", color = Bad) }
            }
        }
        if (vm.history.isEmpty()) item {
            Text(if (vm.keepHistory) "Nothing here yet. Each run you start shows up as one entry."
                else "History is turned off.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(vm.history, key = { it.id }) { entry -> HistoryCard(vm, entry, notify) }
    }

    if (confirmClearAll) AlertDialog(
        onDismissRequest = { confirmClearAll = false },
        title = { Text("Clear all history?") },
        text = { Text("Removes all ${vm.history.size} entries and their logs. Your PDFs in Downloads/LinkBinder are kept.") },
        confirmButton = { TextButton(onClick = { vm.clearHistory(); confirmClearAll = false }) { Text("Clear all", color = Bad) } },
        dismissButton = { TextButton(onClick = { confirmClearAll = false }) { Text("Cancel") } },
        containerColor = Color.White,
    )
}

@Composable
private fun HistoryCard(vm: MainViewModel, e: HistoryEntry, notify: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var confirmDeletePdf by remember { mutableStateOf(false) }
    val exists = remember(e.pdfUri) { vm.pdfExists(e) }
    val color = when (e.status) {
        HistoryEntry.Status.DONE -> Good; HistoryEntry.Status.FAILED -> Bad; HistoryEntry.Status.CANCELLED -> Muted
    }

    OutlinedCard(shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Border), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Gap(8)
                Text(e.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(if (expanded) "Hide" else "Details", color = Muted, fontSize = 12.sp)
            }
            Text(
                "${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.time))} · " +
                    "${e.links.size} link${if (e.links.size == 1) "" else "s"} · ${e.message}" +
                    if (e.status == HistoryEntry.Status.DONE && !exists) " · PDF deleted" else "",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
            )
            if (expanded) {
                SectionTitle("Links", Modifier.padding(top = 12.dp, bottom = 4.dp))
                e.links.take(20).forEachIndexed { i, l ->
                    Text("${i + 1}. ${l.substringAfter("://")}", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (e.links.size > 20) Text("… and ${e.links.size - 20} more", fontSize = 12.sp, color = Muted)
                if (e.log.isNotEmpty()) {
                    SectionTitle("Log", Modifier.padding(top = 12.dp, bottom = 4.dp))
                    Box(Modifier.fillMaxWidth().heightIn(max = 240.dp).background(Subtle, RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState()).padding(10.dp)) {
                        Text(e.log.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp,
                            lineHeight = 14.sp, color = Color(0xFF374151))
                    }
                }
            }
        }
        Row(Modifier.padding(start = 6.dp, end = 6.dp, bottom = 4.dp)) {
            if (exists) {
                val uri = Uri.parse(e.pdfUri)
                TextButton(onClick = { vm.open(uri)?.let(notify) }) { Text("Open") }
                TextButton(onClick = { vm.share(uri) }) { Text("Share") }
                TextButton(onClick = { confirmDeletePdf = true }) { Text("Delete PDF", color = Muted) }
            }
            Box(Modifier.weight(1f))
            TextButton(onClick = { vm.deleteHistory(e.id) }) { Text("Remove", color = Bad) }
        }
    }

    if (confirmDeletePdf) AlertDialog(
        onDismissRequest = { confirmDeletePdf = false },
        title = { Text("Delete this PDF?") },
        text = { Text("${e.fileName ?: "The file"} will be permanently deleted from Downloads/LinkBinder.") },
        confirmButton = { TextButton(onClick = {
            notify(if (vm.deletePdf(e)) "PDF deleted" else "Couldn't delete it — remove it from your Downloads app")
            confirmDeletePdf = false
        }) { Text("Delete", color = Bad) } },
        dismissButton = { TextButton(onClick = { confirmDeletePdf = false }) { Text("Cancel") } },
        containerColor = Color.White,
    )
}
