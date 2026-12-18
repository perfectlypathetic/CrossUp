package com.example.crossup.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.crossup.Updater
import com.example.crossup.ai.BackupInterval
import com.example.crossup.ai.VisionModelDownloader
import com.example.crossup.game.MatchOutcome
import com.example.crossup.game.MatchRecord
import com.example.crossup.game.MatchStats
import com.example.crossup.game.formatMatchDuration
import com.example.crossup.logging.LogLevel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: MainUiState,
    onCalibrationBarReady: (CalibrationBarView) -> Unit,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenReview: () -> Unit,
    onOpenDictionary: () -> Unit,
    onDownloadVisionModel: () -> Unit,
    onUpdateDictionaryWord: (String, String, String) -> Unit,
    onDeleteDictionaryWord: (String, String) -> Unit,
    onDismissDictionary: () -> Unit,
    onConfirmWordsChange: (Boolean) -> Unit,
    onCheckUpdate: () -> Unit,
    onAcceptUpdate: (Updater.Release) -> Unit,
    onDeclineUpdate: (Int) -> Unit,
    onSyncGitHub: () -> Unit,
    onGitHubIntervalChange: (BackupInterval) -> Unit,
    onCloudCreate: () -> Unit,
    onCloudPick: () -> Unit,
    onSyncCloudNow: () -> Unit,
    onOpenDisconnectCloud: () -> Unit,
    onConfirmDisconnectCloud: () -> Unit,
    onDismissDisconnectCloud: () -> Unit,
    onExportDb: () -> Unit,
    onImportDb: () -> Unit,
    onLogEnabledChange: (Boolean) -> Unit,
    onLogMinLevelChange: (LogLevel) -> Unit,
    onTelemetryEnabledChange: (Boolean) -> Unit,
    onOpenLogViewer: () -> Unit,
    onDismissLogViewer: () -> Unit,
    onRefreshLogViewer: () -> Unit,
    onShareDiagBundle: () -> Unit,
    onShareLog: () -> Unit,
    onClearLogsRequest: () -> Unit,
    onConfirmClearLogs: () -> Unit,
    onDismissClearLogs: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onOpenGitHubToken: () -> Unit,
    onSaveGitHubToken: (String) -> Unit,
    onClearGitHubToken: () -> Unit,
    onDismissGitHubToken: () -> Unit,
    onOpenResetDb: () -> Unit,
    onConfirmResetDb: () -> Unit,
    onDismissResetDb: () -> Unit,
    onDismissPendingReminder: () -> Unit,
    onOpenDisplaySettings: () -> Unit,
    onDismissFilterBlocked: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("CrossUp", fontWeight = FontWeight.Bold)
                        Text(
                            state.updateStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StartControlCard(
                state = state,
                onCalibrationBarReady = onCalibrationBarReady,
                onStartCapture = onStartCapture,
                onStopCapture = onStopCapture,
                onOpenOverlaySettings = onOpenOverlaySettings,
                onOpenDisplaySettings = onOpenDisplaySettings
            )
            ConfirmWordsCard(
                state = state,
                onConfirmWordsChange = onConfirmWordsChange,
                onOpenReview = onOpenReview
            )
            StatusSummaryCard(
                state = state,
                onOpenDictionary = onOpenDictionary,
                onDownloadVisionModel = onDownloadVisionModel
            )
            if (state.matchSummary.isNotEmpty()) {
                MatchHistoryCard(
                    summary = state.matchSummary,
                    stats = state.matchStats,
                    recent = state.recentMatches
                )
            }
            SyncUpdateCard(
                isCloudConnected = state.isCloudConnected,
                hasGitHubToken = state.hasGitHubToken,
                ghBackupInterval = state.ghBackupInterval,
                onCheckUpdate = onCheckUpdate,
                onSyncGitHub = onSyncGitHub,
                onGitHubIntervalChange = onGitHubIntervalChange,
                onSyncCloudNow = onSyncCloudNow,
                onOpenDisconnectCloud = onOpenDisconnectCloud,
                onCloudCreate = onCloudCreate,
                onCloudPick = onCloudPick,
                onExportDb = onExportDb,
                onImportDb = onImportDb
            )
            DiagnosticsCard(
                logEnabled = state.logEnabled,
                logMinLevel = state.logMinLevel,
                logLine = state.logLine,
                telemetryEnabled = state.telemetryEnabled,
                telemetrySummary = state.telemetrySummary,
                integrityLine = state.integrityLine,
                onLogEnabledChange = onLogEnabledChange,
                onLogMinLevelChange = onLogMinLevelChange,
                onTelemetryEnabledChange = onTelemetryEnabledChange,
                onOpenLogViewer = onOpenLogViewer,
                onShareDiagBundle = onShareDiagBundle,
                onShareLog = onShareLog,
                onClearLogsRequest = onClearLogsRequest
            )
            AdvancedSettingsCard(
                expanded = state.advancedExpanded,
                onToggle = onToggleAdvanced,
                onOpenGitHubToken = onOpenGitHubToken,
                onOpenResetDb = onOpenResetDb
            )
        }
    }

    MainDialogs(
        state = state,
        onOpenReview = onOpenReview,
        onDismissPendingReminder = onDismissPendingReminder,
        onAcceptUpdate = onAcceptUpdate,
        onDeclineUpdate = onDeclineUpdate,
        onSaveGitHubToken = onSaveGitHubToken,
        onClearGitHubToken = onClearGitHubToken,
        onDismissGitHubToken = onDismissGitHubToken,
        onConfirmResetDb = onConfirmResetDb,
        onDismissResetDb = onDismissResetDb,
        onConfirmClearLogs = onConfirmClearLogs,
        onDismissClearLogs = onDismissClearLogs,
        onUpdateDictionaryWord = onUpdateDictionaryWord,
        onDeleteDictionaryWord = onDeleteDictionaryWord,
        onDismissDictionary = onDismissDictionary,
        onConfirmDisconnectCloud = onConfirmDisconnectCloud,
        onDismissDisconnectCloud = onDismissDisconnectCloud,
        onOpenDisplaySettings = onOpenDisplaySettings,
        onDismissFilterBlocked = onDismissFilterBlocked
    )
    if (state.showLogViewerDialog) {
        LogViewerDialog(state.logEntries, onRefreshLogViewer, onDismissLogViewer, onShareDiagBundle)
    }
}

@Composable
private fun StartControlCard(
    state: MainUiState,
    onCalibrationBarReady: (CalibrationBarView) -> Unit,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenDisplaySettings: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.isServiceRunning) {
                FilledTonalButton(
                    onClick = onStopCapture,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                ) {
                    Text("● Overlay Çalışıyor — Durdur", style = MaterialTheme.typography.titleMedium)
                }
            } else {
                Button(
                    onClick = onStartCapture,
                    enabled = !state.checkingStartup,
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                ) {
                    Text(
                        text = if (state.checkingStartup) "Ekran renkleri kontrol ediliyor…" else "Başlat",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
            ReadinessRow(
                hasOverlayPermission = state.hasOverlayPermission,
                activeFilterCount = state.activeFilters.size,
                tdkLoaded = state.tdkLoaded,
                onOpenOverlaySettings = onOpenOverlaySettings,
                onOpenDisplaySettings = onOpenDisplaySettings
            )
            AndroidView(
                factory = { ctx -> CalibrationBarView(ctx).also(onCalibrationBarReady) },
                modifier = Modifier.fillMaxWidth().height(18.dp)
            )
            Text(
                text = "Oynamadan önce gece ışığı, Twilight, ekstra karartma veya okuma modu gibi ekran filtrelerini kapatın; renk değişimi harf/hücre okumayı bozar.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
private fun ConfirmWordsCard(
    state: MainUiState,
    onConfirmWordsChange: (Boolean) -> Unit,
    onOpenReview: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Yeni kelimeleri kaydetmeden önce bana onaylat",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).padding(end = 12.dp)
                )
                Switch(checked = state.confirmWords, onCheckedChange = onConfirmWordsChange)
            }
            if (state.pendingSessions > 0) {
                FilledTonalButton(onClick = onOpenReview, modifier = Modifier.fillMaxWidth()) {
                    Text("Bekleyen onaylar (${state.pendingSessions} bulmaca, ${state.pendingItems} yuva)")
                }
            }
        }
    }
}

@Composable
private fun StatusSummaryCard(
    state: MainUiState,
    onOpenDictionary: () -> Unit,
    onDownloadVisionModel: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Durum", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Kayıtlı kelime: ${state.clueCount} · Harf şablonu: ${state.letterCount}", style = MaterialTheme.typography.bodyMedium)
            Text(state.tdkLine, style = MaterialTheme.typography.bodySmall)
            if (state.visionLine.isNotEmpty()) {
                Text(state.visionLine, style = MaterialTheme.typography.bodySmall)
            }
            if (!state.visionModelAvailable) {
                if (state.visionModelDownloading) {
                    LinearProgressIndicator(
                        progress = { state.visionDownloadProgress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedButton(
                    onClick = onDownloadVisionModel,
                    enabled = !state.visionModelDownloading,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val label = if (state.visionModelDownloading) {
                        "Görsel AI indiriliyor… (%${state.visionDownloadProgress})"
                    } else {
                        "Görsel AI modelini indir (${VisionModelDownloader.MODEL_SIZE_LABEL})"
                    }
                    Text(label)
                }
            }
            Text(state.ghLine, style = MaterialTheme.typography.bodySmall)
            Text(state.cloudLine, style = MaterialTheme.typography.bodySmall)
            Text(state.logLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            FilledTonalButton(
                onClick = onOpenDictionary,
                enabled = state.clueCount > 0,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("📚 Öğrenilen kelimeleri yönet (${state.clueCount})")
            }
        }
    }
}

@Composable
private fun MatchHistoryCard(summary: String, stats: MatchStats?, recent: List<MatchRecord>) {
    var showReport by remember { mutableStateOf(false) }
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Maç İstatistikleri", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (stats != null || recent.isNotEmpty()) {
                    TextButton(onClick = { showReport = true }) {
                        Text("Detaylı Rapor")
                    }
                }
            }
            Text(summary, style = MaterialTheme.typography.bodySmall)
            if (stats != null && stats.durationCount > 0) {
                Text(
                    "Maç süresi — En kısa: ${formatMatchDuration(stats.minDurationMs)} · " +
                        "Ort: ${formatMatchDuration(stats.avgDurationMs)} · " +
                        "En uzun: ${formatMatchDuration(stats.maxDurationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            for (m in recent.take(3)) {
                val icon = when {
                    !m.complete -> "…"
                    m.outcome == MatchOutcome.WIN -> "✔"
                    m.outcome == MatchOutcome.LOSS -> "✖"
                    else -> "="
                }
                val firstTag = when (m.wentFirst) {
                    true -> "1. sıra"
                    false -> "2. sıra"
                    null -> "?"
                }
                val durTag = if (m.durationMs > 0L) " · ${formatMatchDuration(m.durationMs)}" else ""
                val partialTag = if (m.complete) "" else " · yarım"
                Text(
                    "$icon ${m.myScore}–${m.oppScore} ($firstTag · ${m.myTurns} tur$durTag · ${m.wrongPlacements} yanlış$partialTag)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    if (showReport) {
        MatchReportDialog(summary = summary, stats = stats, recent = recent, onDismiss = { showReport = false })
    }
}

@Composable
private fun MatchReportDialog(
    summary: String,
    stats: MatchStats?,
    recent: List<MatchRecord>,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Maç Geçmişi ve Rapor") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(summary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                if (stats != null && stats.total > 0) {
                    val firstPct = if (stats.firstTotal > 0) (stats.firstWins * 100) / stats.firstTotal else 0
                    val secondPct = if (stats.secondTotal > 0) (stats.secondWins * 100) / stats.secondTotal else 0
                    Text(
                        "1. Başlama: ${stats.firstWins}/${stats.firstTotal} (%$firstPct) · " +
                            "2. Başlama: ${stats.secondWins}/${stats.secondTotal} (%$secondPct)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (stats.durationCount > 0) {
                        Text(
                            "Maç süreleri (${stats.durationCount} maç) — " +
                                "Min: ${formatMatchDuration(stats.minDurationMs)} · " +
                                "Ort: ${formatMatchDuration(stats.avgDurationMs)} · " +
                                "Maks: ${formatMatchDuration(stats.maxDurationMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (stats.cleanSecondLosses > 0) {
                        Text(
                            "Temiz 2. sıra kaybı (0 yanlış): ${stats.cleanSecondLosses}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                HorizontalDivider()
                Text("Son ${recent.size} maç:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                for (m in recent) {
                    val icon = when {
                        !m.complete -> "…"
                        m.outcome == MatchOutcome.WIN -> "✔"
                        m.outcome == MatchOutcome.LOSS -> "✖"
                        else -> "="
                    }
                    val diffStr = if (m.diff > 0) "+${m.diff}" else "${m.diff}"
                    val firstTag = when (m.wentFirst) {
                        true -> "1. sıra"
                        false -> "2. sıra"
                        null -> "?"
                    }
                    val durTag = if (m.durationMs > 0L) " · ${formatMatchDuration(m.durationMs)}" else ""
                    val statusTag = if (m.complete) diffStr else "yarım"
                    Text(
                        "$icon ${m.myScore}–${m.oppScore} ($statusTag) · $firstTag · ${m.myTurns} tur$durTag · " +
                            "${m.wrongPlacements} yanlış · Son4:${m.endgameActivations} · ${m.avgAnalysisMs}ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Kapat") } }
    )
}

@Composable
private fun SyncUpdateCard(
    isCloudConnected: Boolean,
    hasGitHubToken: Boolean,
    ghBackupInterval: BackupInterval,
    onCheckUpdate: () -> Unit,
    onSyncGitHub: () -> Unit,
    onGitHubIntervalChange: (BackupInterval) -> Unit,
    onSyncCloudNow: () -> Unit,
    onOpenDisconnectCloud: () -> Unit,
    onCloudCreate: () -> Unit,
    onCloudPick: () -> Unit,
    onExportDb: () -> Unit,
    onImportDb: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Eşitleme ve Güncelleme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onCheckUpdate, modifier = Modifier.weight(1f)) { Text("Güncelle") }
                FilledTonalButton(onClick = onSyncGitHub, modifier = Modifier.weight(1f)) { Text("GitHub yedekle") }
            }
            Text(
                if (hasGitHubToken) {
                    "Yedek: community/backups/crossup_backup.json.gz · Ortak sözlük: community/clues.json"
                } else {
                    "Token yok: yalnız ortak sözlük (community/clues.json) indirilir. Tam yedek yüklemek için aşağıdan GitHub tokenı ekle."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hasGitHubToken) {
                Text(
                    "Otomatik çift yönlü GitHub yedeği:",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (iv in BackupInterval.entries) {
                        FilterChip(
                            selected = ghBackupInterval == iv,
                            onClick = { onGitHubIntervalChange(iv) },
                            label = {
                                Text(
                                    if (iv == BackupInterval.DAILY) "Günlük" else iv.labelTr,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                }
            }
            if (isCloudConnected) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onSyncCloudNow, modifier = Modifier.weight(1f)) { Text("Bulut: şimdi eşitle") }
                    OutlinedButton(
                        onClick = onOpenDisconnectCloud,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f)
                    ) { Text("Bağlantıyı kes") }
                }
            }
            OutlinedButton(onClick = onCloudCreate, modifier = Modifier.fillMaxWidth()) { Text("Bulut: yeni dosya oluştur (ilk cihaz)") }
            OutlinedButton(onClick = onCloudPick, modifier = Modifier.fillMaxWidth()) { Text("Bulut: mevcut dosyayı seç (diğer cihaz)") }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onExportDb, modifier = Modifier.weight(1f)) { Text("Yedek kaydet") }
                OutlinedButton(onClick = onImportDb, modifier = Modifier.weight(1f)) { Text("Yedekten yükle") }
            }
        }
    }
}

@Composable
private fun DiagnosticsCard(
    logEnabled: Boolean,
    logMinLevel: LogLevel,
    logLine: String,
    telemetryEnabled: Boolean,
    telemetrySummary: String,
    integrityLine: String,
    onLogEnabledChange: (Boolean) -> Unit,
    onLogMinLevelChange: (LogLevel) -> Unit,
    onTelemetryEnabledChange: (Boolean) -> Unit,
    onOpenLogViewer: () -> Unit,
    onShareDiagBundle: () -> Unit,
    onShareLog: () -> Unit,
    onClearLogsRequest: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Log kaydı (geliştirici teşhisi)", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = logEnabled, onCheckedChange = onLogEnabledChange)
            }
            if (logLine.isNotEmpty()) {
                Text(
                    logLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = logEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (lvl in listOf(LogLevel.DEBUG, LogLevel.INFO, LogLevel.WARN)) {
                        FilterChip(
                            selected = logMinLevel == lvl,
                            onClick = { onLogMinLevelChange(lvl) },
                            label = { Text(lvl.labelTr, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Performans / çökme telemetrisi (opt-in)", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = telemetryEnabled, onCheckedChange = onTelemetryEnabledChange)
            }
            if (telemetrySummary.isNotEmpty()) {
                Text(
                    telemetrySummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (integrityLine.isNotEmpty()) {
                Text(
                    integrityLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenLogViewer, modifier = Modifier.weight(1f)) {
                    Text("Logları incele")
                }
                OutlinedButton(onClick = onShareDiagBundle, modifier = Modifier.weight(1f)) {
                    Text("Teşhis (.zip)")
                }
            }
            AnimatedVisibility(visible = logEnabled) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onShareLog, modifier = Modifier.weight(1f)) { Text("Logu paylaş") }
                    OutlinedButton(onClick = onClearLogsRequest, modifier = Modifier.weight(1f)) { Text("Logları sil") }
                }
            }
        }
    }
}

@Composable
private fun AdvancedSettingsCard(
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenGitHubToken: () -> Unit,
    onOpenResetDb: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { onToggle() }.padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Gelişmiş", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (expanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
            }
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider()
                    Spacer(Modifier.height(2.dp))
                    OutlinedButton(onClick = onOpenGitHubToken, modifier = Modifier.fillMaxWidth()) { Text("GitHub yükleme tokenı ayarla") }
                    OutlinedButton(
                        onClick = onOpenResetDb,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Veritabanını sıfırla") }
                }
            }
        }
    }
}

@Composable
private fun MainDialogs(
    state: MainUiState,
    onOpenReview: () -> Unit,
    onDismissPendingReminder: () -> Unit,
    onAcceptUpdate: (Updater.Release) -> Unit,
    onDeclineUpdate: (Int) -> Unit,
    onSaveGitHubToken: (String) -> Unit,
    onClearGitHubToken: () -> Unit,
    onDismissGitHubToken: () -> Unit,
    onConfirmResetDb: () -> Unit,
    onDismissResetDb: () -> Unit,
    onConfirmClearLogs: () -> Unit,
    onDismissClearLogs: () -> Unit,
    onUpdateDictionaryWord: (String, String, String) -> Unit,
    onDeleteDictionaryWord: (String, String) -> Unit,
    onDismissDictionary: () -> Unit,
    onConfirmDisconnectCloud: () -> Unit,
    onDismissDisconnectCloud: () -> Unit,
    onOpenDisplaySettings: () -> Unit,
    onDismissFilterBlocked: () -> Unit
) {
    if (state.pendingReminderSessions > 0) {
        AlertDialog(
            onDismissRequest = onDismissPendingReminder,
            title = { Text("Onay bekleyen bulmaca var") },
            text = {
                Text(
                    "Önceki oyundan ${state.pendingReminderSessions} bulmaca için onay bekleyen kelime / çözülmemiş yuva kaldı. " +
                        "Bulmacanın ekran görüntüsü de saklı. Şimdi bakmak ister misin?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDismissPendingReminder()
                    onOpenReview()
                }) { Text("Bak") }
            },
            dismissButton = { TextButton(onClick = onDismissPendingReminder) { Text("Sonra") } }
        )
    }

    state.updatePrompt?.let { rel ->
        UpdatePromptDialog(
            rel = rel,
            cached = state.updatePromptCached,
            onAccept = { onAcceptUpdate(rel) },
            onDecline = { onDeclineUpdate(rel.build) }
        )
    }

    when (state.activeDialog) {
        MainDialog.GITHUB_TOKEN -> {
            var tokenText by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = onDismissGitHubToken,
                title = { Text("GitHub yükleme tokenı") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Çözdüğün kelimelerin haftada bir GitHub'a otomatik yüklenmesi için " +
                                "yalnızca bu depoda \"Contents: Read and write\" yetkili Fine-grained PAT gir.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = tokenText,
                            onValueChange = { tokenText = it },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            label = { Text(if (state.hasGitHubToken) "Yeni token (kayıtlı var)" else "github_pat_...") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { onSaveGitHubToken(tokenText) }) { Text("Kaydet") } },
                dismissButton = {
                    Row {
                        if (state.hasGitHubToken) {
                            TextButton(onClick = onClearGitHubToken) { Text("Tokenı sil") }
                            Spacer(Modifier.width(4.dp))
                        }
                        TextButton(onClick = onDismissGitHubToken) { Text("İptal") }
                    }
                }
            )
        }
        MainDialog.RESET_DB -> AlertDialog(
            onDismissRequest = onDismissResetDb,
            title = { Text("Veritabanı sıfırlansın mı?") },
            text = {
                Text(
                    "Şu kayıtların tamamı kalıcı olarak silinecek:\n" +
                        "• Kayıtlı kelimeler: ${state.clueCount}\n" +
                        "• Harf şablonları: ${state.letterCount}\n" +
                        "• Onay bekleyen bulmacalar: ${state.pendingSessions}\n" +
                        "• Varsa bağlı eşitleme dosyası bağlantısı"
                )
            },
            confirmButton = { TextButton(onClick = onConfirmResetDb) { Text("Evet, sıfırla") } },
            dismissButton = { TextButton(onClick = onDismissResetDb) { Text("İptal") } }
        )
        MainDialog.CLEAR_LOGS -> AlertDialog(
            onDismissRequest = onDismissClearLogs,
            title = { Text("Loglar silinsin mi?") },
            text = { Text("Kayıtlı tüm log dosyaları ve ekran görüntüleri kalıcı olarak silinecek.") },
            confirmButton = { TextButton(onClick = onConfirmClearLogs) { Text("Evet, sil") } },
            dismissButton = { TextButton(onClick = onDismissClearLogs) { Text("İptal") } }
        )
        MainDialog.DISCONNECT_CLOUD -> AlertDialog(
            onDismissRequest = onDismissDisconnectCloud,
            title = { Text("Bulut bağlantısı kesilsin mi?") },
            text = { Text("Seçili bulut dosyasıyla bağlantı kaldırılacak; telefonunuzdaki kayıtlı veriler silinmez.") },
            confirmButton = { TextButton(onClick = onConfirmDisconnectCloud) { Text("Bağlantıyı kes") } },
            dismissButton = { TextButton(onClick = onDismissDisconnectCloud) { Text("İptal") } }
        )
        null -> Unit
    }

    if (state.showDictionaryDialog) {
        DictionaryDialog(
            records = state.dictionaryRecords,
            onUpdateWord = onUpdateDictionaryWord,
            onDeleteWord = onDeleteDictionaryWord,
            onDismiss = onDismissDictionary
        )
    }

    state.filterBlockedMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = onDismissFilterBlocked,
            title = { Text("Ekran filtresi açık") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = {
                    onDismissFilterBlocked()
                    onOpenDisplaySettings()
                }) { Text("Ekran ayarları") }
            },
            dismissButton = { TextButton(onClick = onDismissFilterBlocked) { Text("Tamam") } }
        )
    }
}

@Composable
private fun ReadinessRow(
    hasOverlayPermission: Boolean,
    activeFilterCount: Int,
    tdkLoaded: Boolean,
    onOpenOverlaySettings: () -> Unit,
    onOpenDisplaySettings: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ReadinessBadge(
            text = if (hasOverlayPermission) "✔ İzin" else "⚠ İzin ver",
            ok = hasOverlayPermission,
            onClick = if (hasOverlayPermission) null else onOpenOverlaySettings,
            modifier = Modifier.weight(1f)
        )
        ReadinessBadge(
            text = if (activeFilterCount == 0) "✔ Ekran" else "⚠ $activeFilterCount filtre",
            ok = activeFilterCount == 0,
            onClick = if (activeFilterCount == 0) null else onOpenDisplaySettings,
            modifier = Modifier.weight(1f)
        )
        ReadinessBadge(
            text = if (tdkLoaded) "✔ TDK" else "⏳ TDK",
            ok = tdkLoaded,
            onClick = null,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ReadinessBadge(
    text: String,
    ok: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val bg = if (ok) MaterialTheme.colorScheme.surface.copy(alpha = 0.72f) else MaterialTheme.colorScheme.errorContainer
    val fg = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer
    Surface(
        color = bg,
        shape = MaterialTheme.shapes.small,
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun UpdatePromptDialog(
    rel: Updater.Release,
    cached: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    val cachedNote = if (cached) "\n\n(Paket zaten indirildi — yeniden indirilmeyecek.)" else ""
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text("Yeni sürüm: ${rel.tag}") },
        text = {
            Text(
                "Şu anki sürüm: v${com.example.crossup.BuildConfig.BUILD_NUMBER}\n\n" +
                    "${rel.notes}\n\nŞimdi güncellensin mi?$cachedNote"
            )
        },
        confirmButton = {
            TextButton(onClick = onAccept) {
                Text(if (cached) "Kur (hazır)" else "Güncelle")
            }
        },
        dismissButton = { TextButton(onClick = onDecline) { Text("Sonra") } }
    )
}
