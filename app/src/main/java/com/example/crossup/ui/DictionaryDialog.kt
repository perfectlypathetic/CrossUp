package com.example.crossup.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.crossup.ai.ClueRecord
import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.ai.TdkDb
import com.example.crossup.game.TR

private enum class DictFilter { ALL, TEXT, VISUAL }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DictionaryDialog(
    records: List<ClueRecord>,
    onUpdateWord: (clueKey: String, oldWord: String, newWord: String) -> Unit,
    onDeleteWord: (clueKey: String, word: String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(DictFilter.ALL) }
    var editing by remember { mutableStateOf<ClueRecord?>(null) }
    var deleting by remember { mutableStateOf<ClueRecord?>(null) }

    val filtered = remember(records, query, filter) {
        val qFold = TdkDb.fold(query.trim())
        records.filter { rec ->
            val typeOk = when (filter) {
                DictFilter.ALL -> true
                DictFilter.TEXT -> rec.isText
                DictFilter.VISUAL -> !rec.isText
            }
            if (!typeOk) false
            else if (qFold.isEmpty()) true
            else TdkDb.fold(rec.word).contains(qFold) || TdkDb.fold(rec.displayClue).contains(qFold)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Öğrenilen Kelimeler", fontWeight = FontWeight.Bold)
                            Text(
                                "${filtered.size} / ${records.size} kayıt",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        TextButton(onClick = onDismiss) { Text("Kapat") }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("Kelime veya ipucu ara") },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = filter == DictFilter.ALL,
                        onClick = { filter = DictFilter.ALL },
                        label = { Text("Tümü") }
                    )
                    FilterChip(
                        selected = filter == DictFilter.TEXT,
                        onClick = { filter = DictFilter.TEXT },
                        label = { Text("Metin") }
                    )
                    FilterChip(
                        selected = filter == DictFilter.VISUAL,
                        onClick = { filter = DictFilter.VISUAL },
                        label = { Text("Görsel") }
                    )
                }
                if (filtered.isEmpty()) {
                    Spacer(Modifier.height(24.dp))
                    Text(
                        text = "Eşleşen kayıt bulunamadı.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filtered, key = { "${it.clueKey}#${it.word}" }) { rec ->
                            DictionaryRowCard(
                                record = rec,
                                onEdit = { editing = rec },
                                onDelete = { deleting = rec }
                            )
                        }
                        item { Spacer(Modifier.height(12.dp)) }
                    }
                }
            }
        }
    }

    editing?.let { rec ->
        DictionaryEditDialog(
            rec = rec,
            onSave = { newWord ->
                onUpdateWord(rec.clueKey, rec.word, newWord)
                editing = null
            },
            onDismiss = { editing = null }
        )
    }

    deleting?.let { rec ->
        DictionaryDeleteDialog(
            rec = rec,
            onConfirm = {
                onDeleteWord(rec.clueKey, rec.word)
                deleting = null
            },
            onDismiss = { deleting = null }
        )
    }
}

@Composable
private fun DictionaryEditDialog(
    rec: ClueRecord,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(rec) { mutableStateOf(rec.word) }
    var error by remember(rec) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Kelimeyi düzenle") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(rec.displayClue, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    label = { Text("Kelime") },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val norm = text.trim().uppercase(TR)
                    val bad = norm.firstOrNull { it !in TR_ALPHABET }
                    when {
                        norm.isEmpty() -> error = "Kelime boş olamaz."
                        bad != null -> error = "'$bad' geçerli bir Türkçe harf değil."
                        else -> onSave(norm)
                    }
                }
            ) { Text("Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } }
    )
}

@Composable
private fun DictionaryDeleteDialog(
    rec: ClueRecord,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Kelime silinsin mi?") },
        text = { Text("\"${rec.word}\" (${rec.displayClue}) kaydı kalıcı olarak silinecek.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Sil") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } }
    )
}

@Composable
private fun DictionaryRowCard(
    record: ClueRecord,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(record.word, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    record.displayClue,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row {
                TextButton(onClick = onEdit) { Text("Düzenle") }
                TextButton(onClick = onDelete) { Text("Sil", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}
