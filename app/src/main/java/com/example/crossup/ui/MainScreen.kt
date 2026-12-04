package com.example.crossup.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: MainUiState,
    onCalibrationBarReady: (CalibrationBarView) -> Unit,
    onStartCapture: () -> Unit,
    onOpenReview: () -> Unit,
    onConfirmWordsChange: (Boolean) -> Unit,
    onCheckUpdate: () -> Unit,
    onAcceptUpdate: (Updater.Release) -> Unit,
    onDeclineUpdate: (Int) -> Unit,
    onSyncGitHub: () -> Unit,
    onCloudCreate: () -> Unit,
    onCloudPick: () -> Unit,
    onExportDb: () -> Unit,
    onLogEnabledChange: (Boolean) -> Unit,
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
            // Başlat kartı + renk kalibrasyon şeridi (StartupFilterChecker referansı)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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

            // Bekleyen onaylar & onay ayarı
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
                        FilledTonalButton(
                            onClick = onOpenReview,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Bekleyen onaylar (${state.pendingSessions} bulmaca, ${state.pendingItems} yuva)")
                        }
                    }
                }
            }

            // Durum özeti
            Card {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Durum", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("Kayıtlı kelime: ${state.clueCount} · Harf şablonu: ${state.letterCount}", style = MaterialTheme.typography.bodyMedium)
                    Text(state.tdkLine, style = MaterialTheme.typography.bodySmall)
                    Text(state.ghLine, style = MaterialTheme.typography.bodySmall)
                    Text(state.cloudLine, style = MaterialTheme.typography.bodySmall)
                    Text(state.logLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // Eşitleme & Yedekleme & Güncelleme
            Card {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Eşitleme ve Güncelleme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onCheckUpdate, modifier = Modifier.weight(1f)) {
                            Text("Güncelle")
                        }
                        FilledTonalButton(onClick = onSyncGitHub, modifier = Modifier.weight(1f)) {
                            Text("Ortak GitHub")
                        }
                    }
                    OutlinedButton(onClick = onCloudCreate, modifier = Modifier.fillMaxWidth()) {
                        Text("Bulut: yeni dosya oluştur (ilk cihaz)")
                    }
                    OutlinedButton(onClick = onCloudPick, modifier = Modifier.fillMaxWidth()) {
                        Text("Bulut: mevcut dosyayı seç (diğer cihaz)")
                    }
                    OutlinedButton(onClick = onExportDb, modifier = Modifier.fillMaxWidth()) {
                        Text("Veritabanını farklı kaydet (yedek)")
                    }
                }
            }

            // Geliştirici logları
            Card {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Log kaydı (geliştirici teşhisi)", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = state.logEnabled, onCheckedChange = onLogEnabledChange)
                    }
                    AnimatedVisibility(visible = state.logEnabled) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onShareLog, modifier = Modifier.weight(1f)) {
                                Text("Logu paylaş")
                            }
                            OutlinedButton(onClick = onClearLogsRequest, modifier = Modifier.weight(1f)) {
                                Text("Logları sil")
                            }
                        }
                    }
                }
            }

            // Gelişmiş ayarlar
            Card {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onToggleAdvanced() }.padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Gelişmiş", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (state.advancedExpanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
                    }
                    AnimatedVisibility(visible = state.advancedExpanded) {
                        Column(modifier = Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HorizontalDivider()
                            Spacer(Modifier.height(2.dp))
                            OutlinedButton(onClick = onOpenGitHubToken, modifier = Modifier.fillMaxWidth()) {
                                Text("GitHub yükleme tokenı ayarla")
                            }
                            OutlinedButton(
                                onClick = onOpenResetDb,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Veritabanını sıfırla")
                            }
                        }
                    }
                }
            }
        }
    }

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
            dismissButton = {
                TextButton(onClick = onDismissPendingReminder) { Text("Sonra") }
            }
        )
    }

    state.updatePrompt?.let { rel ->
        AlertDialog(
            onDismissRequest = { onDeclineUpdate(rel.build) },
            title = { Text("Yeni sürüm: ${rel.tag}") },
            text = { Text("Şu anki sürüm: v${com.example.crossup.BuildConfig.BUILD_NUMBER}\n\n${rel.notes}\n\nŞimdi güncellensin mi?") },
            confirmButton = {
                TextButton(onClick = { onAcceptUpdate(rel) }) { Text("Güncelle") }
            },
            dismissButton = {
                TextButton(onClick = { onDeclineUpdate(rel.build) }) { Text("Sonra") }
            }
        )
    }

    if (state.showGitHubTokenDialog) {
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
            confirmButton = {
                TextButton(onClick = { onSaveGitHubToken(tokenText) }) { Text("Kaydet") }
            },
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

    if (state.showResetDbDialog) {
        AlertDialog(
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
            confirmButton = {
                TextButton(onClick = onConfirmResetDb) { Text("Evet, sıfırla") }
            },
            dismissButton = {
                TextButton(onClick = onDismissResetDb) { Text("İptal") }
            }
        )
    }

    if (state.showClearLogsDialog) {
        AlertDialog(
            onDismissRequest = onDismissClearLogs,
            title = { Text("Loglar silinsin mi?") },
            text = { Text("Kayıtlı tüm log dosyaları ve ekran görüntüleri kalıcı olarak silinecek.") },
            confirmButton = {
                TextButton(onClick = onConfirmClearLogs) { Text("Evet, sil") }
            },
            dismissButton = {
                TextButton(onClick = onDismissClearLogs) { Text("İptal") }
            }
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
            dismissButton = {
                TextButton(onClick = onDismissFilterBlocked) { Text("Tamam") }
            }
        )
    }
}
