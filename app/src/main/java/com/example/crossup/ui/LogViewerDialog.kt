package com.example.crossup.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.crossup.GameLog
import com.example.crossup.logging.LogEntry
import com.example.crossup.logging.LogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogViewerDialog(
    entries: List<LogEntry>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    var minLevel by remember { mutableStateOf(LogLevel.DEBUG) }
    var selectedTag by remember { mutableStateOf("") }
    var selectedMatch by remember { mutableStateOf("") }
    var anomaliesOnly by remember { mutableStateOf(false) }
    var showDigest by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var copiedNotice by remember { mutableStateOf(false) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
    val anomalyRx = remember {
        Regex(
            "sapma|çelişki|animasyon|hayalet|plan dışı|zaman aşımı|timedOut|pencere|düşük kapsam|" +
                "kaçırılan|rakip canlı|desen yedeği|önizleme|düzeltilen|otomatik tekrar|SON4|ÖN-SON4|PAS|MatchDigest",
            RegexOption.IGNORE_CASE
        )
    }
    val tagChips = remember {
        listOf(
            "" to "Tümü",
            "Perf" to "Perf",
            "Score" to "Score",
            "Planner" to "Planner",
            "Learn" to "Öğren",
            "Audit" to "Audit",
            "Clue" to "Clue",
            "Vision" to "Vision",
            "TfliteIcon" to "GörselAI",
            "GitHubSync" to "GitHub",
            "CloudSync" to "Bulut",
            "Notes" to "Notes",
            "Frame" to "Frame",
            "Game" to "Game"
        )
    }
    val matchChips = remember(entries) {
        val rx = Regex("M#\\d+")
        val ids = entries.mapNotNull { rx.find(it.traceId)?.value }.distinct()
        listOf("" to "Tüm maçlar") + ids.map { it to it }
    }

    val filtered = remember(entries, minLevel, selectedTag, selectedMatch, anomaliesOnly, query) {
        val needle = query.trim().lowercase()
        entries.filter { e ->
            e.level.priority >= minLevel.priority &&
                (selectedTag.isEmpty() || e.tag.equals(selectedTag, ignoreCase = true)) &&
                (selectedMatch.isEmpty() || e.traceId.contains(selectedMatch)) &&
                (!anomaliesOnly || e.level.priority >= LogLevel.WARN.priority || anomalyRx.containsMatchIn(e.message)) &&
                (needle.isEmpty() ||
                    e.tag.lowercase().contains(needle) ||
                    e.message.lowercase().contains(needle) ||
                    e.traceId.lowercase().contains(needle))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        title = {
            Text("Canlı Log İnceleyici (${filtered.size}/${entries.size})")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LogViewerFilterBar(
                    minLevel = minLevel,
                    onMinLevelChange = { minLevel = it },
                    anomaliesOnly = anomaliesOnly,
                    onAnomaliesToggle = { anomaliesOnly = !anomaliesOnly },
                    showDigest = showDigest,
                    onDigestToggle = { showDigest = !showDigest },
                    tagChips = tagChips,
                    selectedTag = selectedTag,
                    onTagChange = { selectedTag = it },
                    matchChips = matchChips,
                    selectedMatch = selectedMatch,
                    onMatchChange = { selectedMatch = it },
                    query = query,
                    onQueryChange = { query = it }
                )
                if (showDigest) {
                    Surface(
                        tonalElevation = 2.dp,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = GameLog.sessionDigest(),
                            modifier = Modifier.padding(8.dp),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                LogViewerEntryList(filtered = filtered, timeFmt = timeFmt)
                if (copiedNotice) {
                    Text(
                        "Panoya kopyalandı.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Kapat") }
        },
        dismissButton = {
            LogViewerActions(
                entries = entries,
                filtered = filtered,
                selectedMatch = selectedMatch,
                timeFmt = timeFmt,
                onCopied = { copiedNotice = true },
                onRefresh = {
                    copiedNotice = false
                    onRefresh()
                }
            )
        }
    )
}

@Composable
private fun LogViewerActions(
    entries: List<LogEntry>,
    filtered: List<LogEntry>,
    selectedMatch: String,
    timeFmt: SimpleDateFormat,
    onCopied: () -> Unit,
    onRefresh: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            val digest = GameLog.sessionDigest()
            val matchLines = entries
                .filter { e ->
                    (selectedMatch.isEmpty() || e.traceId.contains(selectedMatch)) &&
                        (e.tag == "Audit" || e.tag == "Match" || e.message.contains("MatchDigest"))
                }
                .joinToString("\n") { it.formatLine(timeFmt.format(Date(it.timestampMs))) }
            val txt = if (matchLines.isNotEmpty()) "$digest\n---\n$matchLines" else digest
            clipboard.setText(AnnotatedString(txt))
            onCopied()
        }) { Text("Özet Kopyala") }
        OutlinedButton(onClick = {
            val txt = filtered.joinToString("\n") { it.formatLine(timeFmt.format(Date(it.timestampMs))) }
            clipboard.setText(AnnotatedString(txt))
            onCopied()
        }) { Text("Kopyala") }
        OutlinedButton(onClick = onRefresh) { Text("Yenile") }
    }
}

@Composable
private fun LogViewerEntryList(
    filtered: List<LogEntry>,
    timeFmt: SimpleDateFormat
) {
    Surface(
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 380.dp)
    ) {
        if (filtered.isEmpty()) {
            Text(
                "Eşleşen log kaydı yok.",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(
                modifier = Modifier.padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filtered) { entry ->
                    val line = entry.formatLine(timeFmt.format(Date(entry.timestampMs)))
                    val color = when (entry.level) {
                        LogLevel.ERROR -> MaterialTheme.colorScheme.error
                        LogLevel.WARN -> MaterialTheme.colorScheme.tertiary
                        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
                        LogLevel.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = line,
                        color = color,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

@Composable
private fun LogViewerFilterBar(
    minLevel: LogLevel,
    onMinLevelChange: (LogLevel) -> Unit,
    anomaliesOnly: Boolean,
    onAnomaliesToggle: () -> Unit,
    showDigest: Boolean,
    onDigestToggle: () -> Unit,
    tagChips: List<Pair<String, String>>,
    selectedTag: String,
    onTagChange: (String) -> Unit,
    matchChips: List<Pair<String, String>>,
    selectedMatch: String,
    onMatchChange: (String) -> Unit,
    query: String,
    onQueryChange: (String) -> Unit
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(LogLevel.entries) { lvl ->
            FilterChip(
                selected = minLevel == lvl,
                onClick = { onMinLevelChange(lvl) },
                label = { Text(lvl.labelTr, style = MaterialTheme.typography.labelSmall) }
            )
        }
        item {
            FilterChip(
                selected = anomaliesOnly,
                onClick = onAnomaliesToggle,
                label = { Text("Anomaliler", style = MaterialTheme.typography.labelSmall) }
            )
        }
        item {
            FilterChip(
                selected = showDigest,
                onClick = onDigestToggle,
                label = { Text("Özet", style = MaterialTheme.typography.labelSmall) }
            )
        }
    }
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(tagChips) { (tag, label) ->
            FilterChip(
                selected = selectedTag == tag,
                onClick = { onTagChange(tag) },
                label = { Text(label, style = MaterialTheme.typography.labelSmall) }
            )
        }
    }
    if (matchChips.size > 1) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(matchChips) { (mId, label) ->
                FilterChip(
                    selected = selectedMatch == mId,
                    onClick = { onMatchChange(mId) },
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
    }
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Etiket, izleme (#A) veya metin ara") },
        singleLine = true
    )
}
