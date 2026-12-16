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
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.crossup.GameLog
import com.example.crossup.logging.LogEntry
import com.example.crossup.logging.LogLevel
import com.example.crossup.logging.StructuredEvent
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogViewerDialog(
    entries: List<LogEntry>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onShareBundle: (() -> Unit)? = null
) {
    var minLevel by remember { mutableStateOf(LogLevel.DEBUG) }
    var selectedTag by remember { mutableStateOf("") }
    var selectedEventCat by remember { mutableStateOf("") }
    var selectedMatch by remember { mutableStateOf("") }
    var anomaliesOnly by remember { mutableStateOf(false) }
    var showDigest by remember { mutableStateOf(false) }
    var eventsMode by remember { mutableStateOf(false) }
    var refreshSeq by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var copiedNotice by remember { mutableStateOf(false) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    val events = remember(entries, refreshSeq) { GameLog.recentEvents(200) }
    val matchChips = remember(entries, events) { buildMatchChips(entries, events) }
    val filtered = remember(entries, minLevel, selectedTag, selectedMatch, anomaliesOnly, query) {
        filterLogEntries(entries, minLevel, selectedTag, selectedMatch, anomaliesOnly, query)
    }
    val filteredEvents = remember(events, selectedEventCat, selectedMatch, query, anomaliesOnly) {
        filterStructuredEvents(events, selectedEventCat, selectedMatch, anomaliesOnly, query)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        title = {
            val countTxt = if (eventsMode) "${filteredEvents.size}/${events.size} olay" else "${filtered.size}/${entries.size}"
            Text("Canlı Log İnceleyici ($countTxt)")
        },
        text = {
            LogViewerDialogBody(
                eventsMode = eventsMode,
                onEventsModeToggle = { eventsMode = !eventsMode },
                minLevel = minLevel,
                onMinLevelChange = { minLevel = it },
                anomaliesOnly = anomaliesOnly,
                onAnomaliesToggle = { anomaliesOnly = !anomaliesOnly },
                showDigest = showDigest,
                onDigestToggle = { showDigest = !showDigest },
                selectedTag = selectedTag,
                onTagChange = { selectedTag = it },
                selectedEventCat = selectedEventCat,
                onEventCatChange = { selectedEventCat = it },
                matchChips = matchChips,
                selectedMatch = selectedMatch,
                onMatchChange = { selectedMatch = it },
                query = query,
                onQueryChange = { query = it },
                filtered = filtered,
                events = events,
                filteredEvents = filteredEvents,
                timeFmt = timeFmt,
                listState = listState,
                copiedNotice = copiedNotice
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!eventsMode && filtered.isNotEmpty()) {
                    TextButton(onClick = {
                        uiScope.launch { listState.animateScrollToItem(filtered.lastIndex) }
                    }) { Text("Son") }
                }
                TextButton(onClick = onDismiss) { Text("Kapat") }
            }
        },
        dismissButton = {
            LogViewerActions(
                entries = entries,
                filtered = filtered,
                events = events,
                eventsMode = eventsMode,
                filteredEvents = filteredEvents,
                selectedMatch = selectedMatch,
                timeFmt = timeFmt,
                onCopied = { copiedNotice = true },
                onRefresh = {
                    copiedNotice = false
                    refreshSeq++
                    onRefresh()
                },
                onShareBundle = onShareBundle
            )
        }
    )
}

private val LOG_ANOMALY_RX = Regex(
    "sapma|çelişki|animasyon|hayalet|plan dışı|zaman aşımı|timedOut|pencere|düşük kapsam|" +
        "kaçırılan|rakip canlı|desen yedeği|önizleme|düzeltilen|otomatik tekrar|SON4|ÖN-SON4|PAS|MatchDigest|yanlış harf",
    RegexOption.IGNORE_CASE
)

private val EVENT_CATEGORY_CHIPS = listOf(
    "" to "Tümü", "match" to "Maçlar", "plan" to "Plan", "bag" to "Torba/Son4", "score" to "Skor", "warn" to "Hata/Uyarı"
)

private fun matchesEventCategory(type: String, cat: String): Boolean = when (cat) {
    "" -> true
    "match" -> type in setOf("match_end", "match_audit", "match_strategy_audit", "session_summary", "service_run_start")
    "plan" -> type in setOf("turn_plan", "pre_endgame_decision", "opening_rollout_switch", "plan_deviation")
    "bag" -> type in setOf("bag_fair_split", "pre_endgame_decision", "projected_pending_fill")
    "score" -> type in setOf("score_drift", "score_reconciled", "score_animation_guarded", "opp_wrong_guess", "opp_wrong_reverted", "summary_score_guarded")
    "warn" -> type in setOf(
        "db_conflict_fallback", "modal_overlay_detected", "learn_modal_retry",
        "learn_low_coverage", "ghost_cell_downgraded", "stale_status_dropped"
    )
    else -> true
}

private fun formatEventLine(ev: StructuredEvent, timeFmt: SimpleDateFormat): String {
    val prefix = listOfNotNull(
        timeFmt.format(Date(ev.timestampMs)),
        if (ev.matchNo > 0) "M#${ev.matchNo}" else null,
        ev.traceId.takeIf { it.isNotEmpty() && !it.startsWith("M#${ev.matchNo}") }
    ).joinToString(" · ")
    val details = ev.fields.entries.joinToString(" ") { "${it.key}=${it.value}" }
    return if (details.isEmpty()) "$prefix [${ev.type}]" else "$prefix [${ev.type}] $details"
}
private val LOG_TAG_CHIPS = listOf(
    "" to "Tümü", "Perf" to "Perf", "Score" to "Score", "Planner" to "Planner",
    "Learn" to "Öğren", "Audit" to "Audit", "Clue" to "Clue", "Vision" to "Vision",
    "TfliteIcon" to "GörselAI", "GitHubSync" to "GitHub", "CloudSync" to "Bulut",
    "Notes" to "Notes", "Frame" to "Frame", "Game" to "Game"
)

private fun buildMatchChips(entries: List<LogEntry>, events: List<StructuredEvent>): List<Pair<String, String>> {
    val rx = Regex("M#\\d+")
    val ids = (entries.mapNotNull { rx.find(it.traceId)?.value } +
        events.filter { it.matchNo > 0 }.map { "M#${it.matchNo}" }).distinct()
    return listOf("" to "Tüm maçlar") + ids.map { it to it }
}

private fun filterLogEntries(
    entries: List<LogEntry>,
    minLevel: LogLevel,
    selectedTag: String,
    selectedMatch: String,
    anomaliesOnly: Boolean,
    query: String
): List<LogEntry> {
    val needle = query.trim().lowercase()
    return entries.filter { e ->
        e.level.priority >= minLevel.priority &&
            (selectedTag.isEmpty() || e.tag.equals(selectedTag, ignoreCase = true)) &&
            (selectedMatch.isEmpty() || e.traceId.contains(selectedMatch)) &&
            (!anomaliesOnly || e.level.priority >= LogLevel.WARN.priority || LOG_ANOMALY_RX.containsMatchIn(e.message)) &&
            (needle.isEmpty() ||
                e.tag.lowercase().contains(needle) ||
                e.message.lowercase().contains(needle) ||
                e.traceId.lowercase().contains(needle))
    }
}

private fun filterStructuredEvents(
    events: List<StructuredEvent>,
    selectedEventCat: String,
    selectedMatch: String,
    anomaliesOnly: Boolean,
    query: String
): List<StructuredEvent> {
    val matchNum = selectedMatch.removePrefix("M#").toIntOrNull() ?: 0
    val needle = query.trim().lowercase()
    return events.filter { ev ->
        matchesEventCategory(ev.type, selectedEventCat) &&
            (matchNum == 0 || ev.matchNo == matchNum || ev.traceId.contains(selectedMatch)) &&
            (!anomaliesOnly || isHighlightEvent(ev.type)) &&
            (needle.isEmpty() ||
                ev.type.lowercase().contains(needle) ||
                ev.traceId.lowercase().contains(needle) ||
                ev.fields.entries.any { it.key.lowercase().contains(needle) || it.value.toString().lowercase().contains(needle) })
    }
}

@Composable
private fun LogViewerDialogBody(
    eventsMode: Boolean,
    onEventsModeToggle: () -> Unit,
    minLevel: LogLevel,
    onMinLevelChange: (LogLevel) -> Unit,
    anomaliesOnly: Boolean,
    onAnomaliesToggle: () -> Unit,
    showDigest: Boolean,
    onDigestToggle: () -> Unit,
    selectedTag: String,
    onTagChange: (String) -> Unit,
    selectedEventCat: String,
    onEventCatChange: (String) -> Unit,
    matchChips: List<Pair<String, String>>,
    selectedMatch: String,
    onMatchChange: (String) -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    filtered: List<LogEntry>,
    events: List<StructuredEvent>,
    filteredEvents: List<StructuredEvent>,
    timeFmt: SimpleDateFormat,
    listState: androidx.compose.foundation.lazy.LazyListState,
    copiedNotice: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LogViewerFilterBar(
            eventsMode = eventsMode,
            onEventsModeToggle = onEventsModeToggle,
            minLevel = minLevel,
            onMinLevelChange = onMinLevelChange,
            anomaliesOnly = anomaliesOnly,
            onAnomaliesToggle = onAnomaliesToggle,
            showDigest = showDigest,
            onDigestToggle = onDigestToggle,
            tagChips = LOG_TAG_CHIPS,
            selectedTag = selectedTag,
            onTagChange = onTagChange,
            selectedEventCat = selectedEventCat,
            onEventCatChange = onEventCatChange,
            matchChips = matchChips,
            selectedMatch = selectedMatch,
            onMatchChange = onMatchChange,
            query = query,
            onQueryChange = onQueryChange
        )
        if (showDigest) {
            val matchDigest = remember(events) { buildMatchSummaryDigest(events) }
            val digestText = if (matchDigest.isNotEmpty()) {
                GameLog.sessionDigest() + "\n\nMaçlar Özeti:\n" + matchDigest
            } else {
                GameLog.sessionDigest()
            }
            Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = digestText,
                    modifier = Modifier.padding(8.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        if (eventsMode) {
            LogViewerEventList(filteredEvents = filteredEvents, timeFmt = timeFmt)
        } else {
            LogViewerEntryList(filtered = filtered, timeFmt = timeFmt, listState = listState)
        }
        if (copiedNotice) {
            Text(
                "Panoya kopyalandı.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

private fun isHighlightEvent(type: String): Boolean = type in setOf(
    "match_end", "match_audit", "match_strategy_audit", "score_drift",
    "opp_wrong_guess", "opp_wrong_reverted", "score_reconciled", "plan_deviation",
    "bag_fair_split", "pre_endgame_decision", "opening_rollout_switch", "learn_modal_retry",
    "modal_overlay_detected", "db_conflict_fallback", "projected_pending_fill", "session_summary"
)

@Composable
private fun LogViewerActions(
    entries: List<LogEntry>,
    filtered: List<LogEntry>,
    events: List<StructuredEvent>,
    eventsMode: Boolean,
    filteredEvents: List<StructuredEvent>,
    selectedMatch: String,
    timeFmt: SimpleDateFormat,
    onCopied: () -> Unit,
    onRefresh: () -> Unit,
    onShareBundle: (() -> Unit)? = null
) {
    val clipboard = LocalClipboardManager.current
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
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
            }) { Text("Özet") }
        }
        item {
            OutlinedButton(onClick = {
                val txt = buildAnomalyCopyText(entries, events, selectedMatch, timeFmt)
                clipboard.setText(AnnotatedString(txt))
                onCopied()
            }) { Text("Anomaliler") }
        }
        item {
            OutlinedButton(onClick = {
                val txt = if (eventsMode) {
                    filteredEvents.joinToString("\n") { formatEventLine(it, timeFmt) }
                } else {
                    filtered.joinToString("\n") { it.formatLine(timeFmt.format(Date(it.timestampMs))) }
                }
                clipboard.setText(AnnotatedString(txt))
                onCopied()
            }) { Text("Kopyala") }
        }
        item { OutlinedButton(onClick = onRefresh) { Text("Yenile") } }
        if (onShareBundle != null) {
            item { OutlinedButton(onClick = onShareBundle) { Text("Paket") } }
        }
    }
}

private fun buildMatchSummaryDigest(events: List<StructuredEvent>): String {
    val ends = events.filter { it.type == "match_end" }
    if (ends.isEmpty()) return ""
    val audits = events.filter { it.type == "match_audit" }.associateBy { it.fields["match"]?.toString() ?: it.matchNo.toString() }
    val strats = events.filter { it.type == "match_strategy_audit" }.associateBy { it.fields["match"]?.toString() ?: it.matchNo.toString() }
    return ends.joinToString("\n") { ev ->
        val mKey = (ev.fields["matchNo"] ?: ev.matchNo).toString()
        val a = audits[mKey]
        val s = strats[mKey]
        val acc = a?.fields?.get("accuracyPct")?.let { "%$it" } ?: "-"
        val eff = s?.fields?.get("efficiencyPct")?.let { "%$it" } ?: "-"
        val defGap = (s?.fields?.get("defenseGaps") as? Number)?.toInt() ?: 0
        val defTxt = if (defGap > 0) " savAçık=$defGap" else ""
        "M#$mKey ${ev.fields["myScore"]}-${ev.fields["oppScore"]} (${ev.fields["outcome"]}) doğruluk=$acc strateji=$eff$defTxt"
    }
}

private fun buildAnomalyCopyText(
    entries: List<LogEntry>,
    events: List<StructuredEvent>,
    selectedMatch: String,
    timeFmt: SimpleDateFormat
): String = buildString {
    appendLine(GameLog.sessionDigest())
    val matchFilter = selectedMatch.removePrefix("M#").toIntOrNull() ?: 0
    val anomEntries = entries.filter { e ->
        (selectedMatch.isEmpty() || e.traceId.contains(selectedMatch)) &&
            (e.level.priority >= LogLevel.WARN.priority || LOG_ANOMALY_RX.containsMatchIn(e.message))
    }
    if (anomEntries.isNotEmpty()) {
        appendLine("--- Anomali Logları (${anomEntries.size}) ---")
        for (e in anomEntries) appendLine(e.formatLine(timeFmt.format(Date(e.timestampMs))))
    }
    val anomEvents = events.filter { ev ->
        (matchFilter == 0 || ev.matchNo == matchFilter || ev.traceId.contains(selectedMatch)) &&
            isHighlightEvent(ev.type)
    }
    if (anomEvents.isNotEmpty()) {
        appendLine("--- Önemli Olaylar (${anomEvents.size}) ---")
        for (ev in anomEvents) appendLine(formatEventLine(ev, timeFmt))
    }
}

@Composable
private fun LogViewerEntryList(
    filtered: List<LogEntry>,
    timeFmt: SimpleDateFormat,
    listState: androidx.compose.foundation.lazy.LazyListState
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
                state = listState,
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
private fun LogViewerEventList(
    filteredEvents: List<StructuredEvent>,
    timeFmt: SimpleDateFormat
) {
    Surface(
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 380.dp)
    ) {
        if (filteredEvents.isEmpty()) {
            Text(
                "Kayıtlı yapılandırılmış olay yok.",
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(
                modifier = Modifier.padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filteredEvents.asReversed()) { ev ->
                    val prefix = listOfNotNull(
                        timeFmt.format(Date(ev.timestampMs)),
                        if (ev.matchNo > 0) "M#${ev.matchNo}" else null,
                        ev.traceId.takeIf { it.isNotEmpty() && !it.startsWith("M#${ev.matchNo}") }
                    ).joinToString(" · ")
                    val details = ev.fields.entries.joinToString("  ") { "${it.key}=${it.value}" }
                    val highlight = isHighlightEvent(ev.type)
                    Surface(
                        tonalElevation = if (highlight) 3.dp else 1.dp,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(6.dp)) {
                            Text(
                                text = "$prefix  [${ev.type}]",
                                fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall
                            )
                            if (details.isNotEmpty()) {
                                Text(
                                    text = details,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogViewerFilterBar(
    eventsMode: Boolean,
    onEventsModeToggle: () -> Unit,
    minLevel: LogLevel,
    onMinLevelChange: (LogLevel) -> Unit,
    anomaliesOnly: Boolean,
    onAnomaliesToggle: () -> Unit,
    showDigest: Boolean,
    onDigestToggle: () -> Unit,
    tagChips: List<Pair<String, String>>,
    selectedTag: String,
    onTagChange: (String) -> Unit,
    selectedEventCat: String,
    onEventCatChange: (String) -> Unit,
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
        item {
            FilterChip(
                selected = eventsMode,
                onClick = onEventsModeToggle,
                label = { Text("Olaylar", style = MaterialTheme.typography.labelSmall) }
            )
        }
        if (!eventsMode) {
            items(LogLevel.entries) { lvl ->
                FilterChip(
                    selected = minLevel == lvl,
                    onClick = { onMinLevelChange(lvl) },
                    label = { Text(lvl.labelTr, style = MaterialTheme.typography.labelSmall) }
                )
            }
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
    if (eventsMode) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(EVENT_CATEGORY_CHIPS) { (cat, label) ->
                FilterChip(
                    selected = selectedEventCat == cat,
                    onClick = { onEventCatChange(cat) },
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
    } else {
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
