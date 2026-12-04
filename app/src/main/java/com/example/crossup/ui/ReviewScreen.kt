package com.example.crossup.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(
    state: ReviewUiState,
    onTextChange: (String, String) -> Unit,
    onCheckedChange: (String, Boolean) -> Unit,
    onSuggestionClick: (String, String) -> Unit,
    onSetAllAutoChecked: (Boolean) -> Unit,
    onPrevSession: () -> Unit,
    onNextSession: () -> Unit,
    onOpenShot: () -> Unit,
    onCloseShot: () -> Unit,
    onSave: () -> Unit,
    onFinish: () -> Unit,
    onClose: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onDismissConfirmDiscard: () -> Unit
) {
    val autoItems = remember(state.items) { state.items.filter { it.item.word.isNotEmpty() } }
    val unknownItems = remember(state.items) { state.items.filter { it.item.word.isEmpty() } }
    val allAutoChecked = remember(autoItems) { autoItems.isNotEmpty() && autoItems.all { it.checked } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(state.header.ifBlank { "Onaylar" }, fontWeight = FontWeight.Bold)
                        if (state.summary.isNotBlank()) {
                            Text(
                                state.summary.substringBefore('\n'),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    if (state.sessionTotal > 1) {
                        TextButton(onClick = onPrevSession) { Text("◀") }
                        TextButton(onClick = onNextSession) { Text("▶") }
                    }
                }
            )
        },
        bottomBar = {
            ReviewBottomBar(
                hasSession = state.hasSession,
                onSave = onSave,
                onFinish = onFinish,
                onClose = onClose
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                ReviewHeaderExtras(state.summary, state.hasShot, onOpenShot)
            }

            if (autoItems.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = "ONAY BEKLEYEN KELİMELER",
                        subtitle = "İşaretli olanlar kaydedilir. Yanlış okunmuşsa kutudaki kelimeyi düzelt veya işareti kaldır.",
                        actionLabel = if (allAutoChecked) "Seçimi kaldır" else "Tümünü seç",
                        onAction = { onSetAllAutoChecked(!allAutoChecked) }
                    )
                }
                items(autoItems, key = { it.item.id }) { row ->
                    ReviewRowCard(
                        row = row,
                        auto = true,
                        onTextChange = { onTextChange(row.item.id, it) },
                        onCheckedChange = { onCheckedChange(row.item.id, it) },
                        onSuggestionClick = {}
                    )
                }
            }

            if (unknownItems.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = "ÇÖZÜLMEMİŞ YUVALAR",
                        subtitle = "Cevabını bildiklerini yaz. Boş bıraktıkların kaydedilmez. Hatırlamıyorsan üstteki bulmaca görüntüsüne bakıp çözebilirsin."
                    )
                }
                items(unknownItems, key = { it.item.id }) { row ->
                    ReviewRowCard(
                        row = row,
                        auto = false,
                        onTextChange = { onTextChange(row.item.id, it) },
                        onCheckedChange = {},
                        onSuggestionClick = { word -> onSuggestionClick(row.item.id, word) }
                    )
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }

    state.confirmDiscardCount?.let { rem ->
        AlertDialog(
            onDismissRequest = onDismissConfirmDiscard,
            title = { Text("Kalanlar atılsın mı?") },
            text = {
                Text(
                    "Kalan $rem yuva (işareti kaldırdıkların ve boş bıraktıkların) kaydedilmeyecek; " +
                        "bulmaca görüntüsü de silinecek."
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDiscard) { Text("Evet, at ve sil") }
            },
            dismissButton = {
                TextButton(onClick = onDismissConfirmDiscard) { Text("Hayır, devam") }
            }
        )
    }

    state.shotBitmap?.let { bmp ->
        ReviewShotDialog(bmp = bmp, onCloseShot = onCloseShot)
    }
}

@Composable
private fun ReviewBottomBar(
    hasSession: Boolean,
    onSave: () -> Unit,
    onFinish: () -> Unit,
    onClose: () -> Unit
) {
    Surface(tonalElevation = 3.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (hasSession) {
                Button(onClick = onSave, modifier = Modifier.weight(1f)) { Text("✔ Kaydet") }
                FilledTonalButton(onClick = onFinish, modifier = Modifier.weight(1f)) { Text("Bitir") }
            }
            OutlinedButton(onClick = onClose, modifier = Modifier.weight(1f)) { Text("Kapat") }
        }
    }
}

@Composable
private fun ReviewHeaderExtras(summary: String, hasShot: Boolean, onOpenShot: () -> Unit) {
    Spacer(Modifier.height(4.dp))
    if (summary.isNotBlank()) {
        Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (hasShot) {
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = onOpenShot, modifier = Modifier.fillMaxWidth()) {
            Text("🖼 Bulmacanın tam görüntüsünü aç")
        }
    }
}

@Composable
private fun ReviewShotDialog(
    bmp: android.graphics.Bitmap,
    onCloseShot: () -> Unit
) {
    var scale by remember(bmp) { mutableFloatStateOf(1f) }
    var offset by remember(bmp) { mutableStateOf(Offset.Zero) }
    val imgBmp = remember(bmp) { bmp.asImageBitmap() }

    Dialog(
        onDismissRequest = onCloseShot,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        if (scale > 1.1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (scale > 1.1f) "🔍 Sıfırla (${"%.1f".format(scale)}×)" else "🔍 Yakınlaştır (2.5×)")
                }
                OutlinedButton(onClick = onCloseShot, modifier = Modifier.weight(1f)) {
                    Text("✕ Kapat", color = Color.White)
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .pointerInput(bmp) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(bmp) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = newScale
                            offset = if (newScale <= 1.01f) Offset.Zero else offset + pan
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = imgBmp,
                    contentDescription = "Bulmaca ekran görüntüsü",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y
                        )
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ReviewRowCard(
    row: ReviewItemUi,
    auto: Boolean,
    onTextChange: (String) -> Unit,
    onCheckedChange: (Boolean) -> Unit,
    onSuggestionClick: (String) -> Unit
) {
    val item = row.item
    val shownPattern = item.pattern.toCharArray().joinToString(" ")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            row.clueBitmap?.let { bmp ->
                val imgBmp = remember(bmp) { bmp.asImageBitmap() }
                Image(
                    bitmap = imgBmp,
                    contentDescription = "İpucu görseli",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .height(84.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
            }
            Text(
                text = "${item.arrow} satır ${item.row}, sütun ${item.col} · ${item.length} harf" +
                    if (item.pattern.any { it != '_' }) "\nTahtada: $shownPattern" else "",
                style = MaterialTheme.typography.bodySmall
            )
            if (auto) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = row.checked, onCheckedChange = onCheckedChange)
                    Text("Kaydet", style = MaterialTheme.typography.bodyMedium)
                }
            }
            OutlinedTextField(
                value = row.text,
                onValueChange = onTextChange,
                singleLine = true,
                isError = row.error != null,
                label = { Text(if (auto) "Kelime" else "Cevap (${item.length} harf)") },
                supportingText = row.error?.let { err -> { Text(err) } },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false
                ),
                modifier = Modifier.fillMaxWidth()
            )
            if (!auto && row.suggestions.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(row.suggestions, key = { it }) { word ->
                        SuggestionChip(
                            onClick = { onSuggestionClick(word) },
                            label = { Text(word) }
                        )
                    }
                }
            }
        }
    }
}
