package com.example.crossup.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.crossup.AppScope
import com.example.crossup.GameLog
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.PendingItem
import com.example.crossup.ai.PendingSession
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.ai.TdkDb
import com.example.crossup.game.TR
import com.example.crossup.game.boardLetterFits
import com.example.crossup.parser.BitmapPixelSource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

data class ReviewItemUi(
    val item: PendingItem,
    val clueBitmap: Bitmap?,
    val text: String,
    val checked: Boolean,
    val error: String? = null,
    val suggestions: List<String> = emptyList()
)

data class ReviewUiState(
    val sessionId: String? = null,
    val sessionIndex: Int = 0,
    val sessionTotal: Int = 0,
    val header: String = "",
    val summary: String = "",
    val hasSession: Boolean = false,
    val hasShot: Boolean = false,
    val items: List<ReviewItemUi> = emptyList(),
    val confirmDiscardCount: Int? = null,
    val shotBitmap: Bitmap? = null
)

@HiltViewModel
class ReviewViewModel @Inject constructor(
    app: Application,
    private val store: PendingStore,
    private val db: ClueDb,
    private val tdkDb: TdkDb,
    private val iconClassifier: IconClassifier
) : AndroidViewModel(app) {

    private var wantId: String? = null
    private var fromLearnMode = false
    private var curSession: PendingSession? = null
    private var cachedSessionId: String? = null
    private var loadJob: Job? = null
    private val clueBmpCache = HashMap<String, Bitmap>()

    private val _uiState = MutableStateFlow(ReviewUiState())
    val uiState: StateFlow<ReviewUiState> = _uiState.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    private val _closeScreen = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val closeScreen: SharedFlow<Unit> = _closeScreen.asSharedFlow()

    fun setSessionId(sid: String?, fromLearn: Boolean = false) {
        wantId = sid
        fromLearnMode = fromLearn
        load()
    }

    fun reloadIfChanged() {
        if (loadJob?.isActive == true) return
        viewModelScope.launch(Dispatchers.IO) {
            val all = store.snapshot()
            val s = all.firstOrNull { it.id == wantId } ?: all.maxByOrNull { it.updatedAt }
            val cur = curSession
            if (s?.id != cur?.id || s?.updatedAt != cur?.updatedAt || s?.items?.size != cur?.items?.size) {
                load()
            }
        }
    }

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val all = store.snapshot()
                val s = all.firstOrNull { it.id == wantId } ?: all.maxByOrNull { it.updatedAt }
                curSession = s
                if (s == null) {
                    cachedSessionId = null
                    clueBmpCache.clear()
                    GameLog.i("Review", "onay ekranı açıldı: bekleyen bulmaca yok")
                    ReviewUiState(
                        hasSession = false,
                        header = "Onay bekleyen bir şey yok ✔",
                        summary = "Tüm kelimeler işlendi."
                    )
                } else {
                    if (cachedSessionId != s.id) {
                        cachedSessionId = s.id
                        clueBmpCache.clear()
                    }
                    val kCount = s.items.count { it.word.isNotEmpty() }
                    val uCount = s.items.count { it.word.isEmpty() }
                    GameLog.i(
                        "Review",
                        "onay ekranı yüklendi: bulmaca=${s.id} öğe=${s.items.size} (kelime=$kCount, çözülmemiş=$uCount)"
                    )
                    val idx = all.indexOfFirst { it.id == s.id } + 1
                    val whenTxt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(s.updatedAt))
                    val autos = s.items.count { it.word.isNotEmpty() }
                    val unknowns = s.items.count { it.word.isEmpty() }
                    val head = "Bulmaca $whenTxt" + if (all.size > 1) " ($idx/${all.size})" else ""
                    val sum = "$autos kelime onay bekliyor · $unknowns çözülmemiş yuva\nBu kayıt telefonda saklanır; servisi kapatsan da kaybolmaz."
                    val prevErrors = _uiState.value.items.associate { it.item.id to it.error }
                    val itemsUi = s.items.map { item ->
                        val text = if (item.typed.isNotEmpty()) item.typed else item.word
                        val bmp = clueBmpCache[item.clueFile] ?: store.clueBitmap(item)?.also { clueBmpCache[item.clueFile] = it }
                        val suggestions = if (item.word.isEmpty()) computeSuggestions(item, text) else emptyList()
                        ReviewItemUi(
                            item = item,
                            clueBitmap = bmp,
                            text = text,
                            checked = item.checked,
                            error = prevErrors[item.id],
                            suggestions = suggestions
                        )
                    }
                    ReviewUiState(
                        sessionId = s.id,
                        sessionIndex = idx,
                        sessionTotal = all.size,
                        header = head,
                        summary = sum,
                        hasSession = true,
                        hasShot = s.shotFile.isNotEmpty() && store.shotFile(s).exists(),
                        items = itemsUi,
                        shotBitmap = _uiState.value.shotBitmap
                    )
                }
            }
            _uiState.value = loaded
        }
    }

    private fun computeSuggestions(item: PendingItem, typedText: String): List<String> {
        if (!tdkDb.isLoaded) return emptyList()
        val typed = norm(typedText)
        if (typed.length >= item.length && typed.all { it in TR_ALPHABET }) return emptyList()
        val pat = CharArray(item.length) { i ->
            val t = typed.getOrNull(i)
            when {
                t != null && t in TR_ALPHABET -> t
                else -> item.pattern.getOrNull(i) ?: '_'
            }
        }
        return tdkDb.matchPattern(String(pat), 8)
    }

    fun updateText(itemId: String, newText: String) {
        _uiState.update { st ->
            st.copy(
                items = st.items.map { row ->
                    if (row.item.id != itemId) row
                    else {
                        val clipped = newText.take(row.item.length)
                        val sug = if (row.item.word.isEmpty()) computeSuggestions(row.item, clipped) else emptyList()
                        row.copy(text = clipped, error = null, suggestions = sug)
                    }
                }
            )
        }
    }

    fun selectSuggestion(itemId: String, word: String) {
        updateText(itemId, word)
    }

    fun updateChecked(itemId: String, checked: Boolean) {
        _uiState.update { st ->
            st.copy(
                items = st.items.map { row ->
                    if (row.item.id == itemId) row.copy(checked = checked) else row
                }
            )
        }
    }

    fun setAllAutoChecked(checked: Boolean) {
        _uiState.update { st ->
            st.copy(
                items = st.items.map { row ->
                    if (row.item.word.isNotEmpty()) row.copy(checked = checked) else row
                }
            )
        }
    }

    fun prevSession() = switchSession(-1)

    fun nextSession() = switchSession(1)

    private fun switchSession(delta: Int) {
        val curId = _uiState.value.sessionId
        val drafts = _uiState.value.items.map { Triple(it.item.id, it.text, it.checked) }
        viewModelScope.launch {
            val targetId = withContext(Dispatchers.IO) {
                if (curId != null && drafts.isNotEmpty()) store.updateDrafts(curId, drafts)
                val all = store.snapshot()
                if (all.size <= 1) return@withContext all.firstOrNull()?.id
                val idx = all.indexOfFirst { it.id == curId }.let { if (it < 0) 0 else it }
                val nextIdx = (idx + delta + all.size) % all.size
                all[nextIdx].id
            }
            wantId = targetId
            _uiState.update { it.copy(shotBitmap = null) }
            load()
        }
    }

    fun persistDrafts() {
        val sid = _uiState.value.sessionId ?: return
        val rows = _uiState.value.items
        if (rows.isEmpty()) return
        val drafts = rows.map { Triple(it.item.id, it.text, it.checked) }
        AppScope.launch { store.updateDrafts(sid, drafts) }
    }

    private fun norm(t: String) = t.trim().uppercase(TR)

    private fun validate(w: String, item: PendingItem, auto: Boolean): String? {
        if (w.length != item.length) return "Bu yuva ${item.length} harfli, sen ${w.length} harf yazdın."
        for ((i, ch) in w.withIndex()) {
            if (ch !in TR_ALPHABET) return "'$ch' geçerli bir harf değil."
            if (!auto) {
                val p = item.pattern.getOrNull(i) ?: '_'
                if (p != '_' && !boardLetterFits(p, ch)) {
                    return "${i + 1}. harf tahtada '$p' görünüyor, sen '$ch' yazdın. (Tahtadaki yanlış okunmuş olabilir; emin değilsen boş bırak.)"
                }
            }
        }
        return null
    }

    private fun applyEntriesOnIo(): Triple<Int, Int, Map<String, String>> {
        val sid = _uiState.value.sessionId ?: return Triple(0, 0, emptyMap())
        val rows = _uiState.value.items
        val errors = HashMap<String, String>()
        var saved = 0
        var bad = 0
        var autoCount = 0
        var editedCount = 0
        var manualCount = 0
        val toSave = ArrayList<Pair<String, String>>()
        for (r in rows) {
            val auto = r.item.word.isNotEmpty()
            if (auto && !r.checked) continue
            val w = norm(r.text)
            if (w.isEmpty()) continue
            val e = validate(w, r.item, auto)
            if (e != null) {
                errors[r.item.id] = e
                bad++
                continue
            }
            toSave.add(r.item.key to w)
            if (ClueDb.isVisualKey(r.item.key)) {
                val bmp = r.clueBitmap ?: clueBmpCache[r.item.clueFile]
                if (bmp != null) {
                    iconClassifier.registerLearnedExample(BitmapPixelSource(bmp), w)
                }
            }
            val origWord = norm(r.item.word)
            val sourceLabel = when {
                !auto -> { manualCount++; "elle girilen" }
                w != origWord -> { editedCount++; "düzeltilen:$origWord→$w" }
                else -> { autoCount++; "okunan" }
            }
            GameLog.i("Review", "ONAYLANDI: \"$w\" (${r.item.arrow} ${r.item.row},${r.item.col} $sourceLabel)")
            store.removeItem(sid, r.item.id, false)
            saved++
        }
        if (toSave.isNotEmpty()) db.putAll(toSave)
        if (saved > 0 || bad > 0) {
            GameLog.event(
                "review_saved",
                mapOf("puzzleId" to sid, "saved" to saved, "bad" to bad, "auto" to autoCount, "edited" to editedCount, "manual" to manualCount)
            )
        }
        val app = getApplication<Application>()
        if (saved > 0) {
            if (CloudSync.uri(app) != null) AppScope.launch { CloudSync.sync(app) }
            if (GitHubSync.hasToken(app)) AppScope.launch { GitHubSync.syncIfDue(app) }
        }
        return Triple(saved, bad, errors)
    }

    fun saveClicked() {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                val applied = applyEntriesOnIo()
                val sid = _uiState.value.sessionId
                if (sid != null) {
                    store.updateDrafts(sid, _uiState.value.items.map { Triple(it.item.id, it.text, it.checked) })
                }
                val snap = store.snapshot()
                val curDone = sid == null || snap.none { it.id == sid } ||
                    snap.firstOrNull { it.id == sid }?.items?.all { it.word.isEmpty() } == true
                val remFlag = when {
                    fromLearnMode && applied.second == 0 && curDone -> -1
                    snap.isNotEmpty() -> 1
                    else -> 0
                }
                List4(applied.first, applied.second, applied.third, remFlag)
            }
            val saved = res.saved
            val bad = res.bad
            val errors = res.errors
            val hasMore = res.remaining
            GameLog.i(
                "Review",
                "kaydet tıklandı: kaydedilen=$saved hatalı=$bad" +
                    if (errors.isNotEmpty()) " | hatalar=${errors.entries.joinToString("; ") { "${it.key}:${it.value}" }}" else ""
            )
            _uiState.update { st ->
                st.copy(items = st.items.map { it.copy(error = errors[it.item.id]) })
            }
            val msg = buildString {
                append("$saved kelime kaydedildi.")
                if (bad > 0) append(" $bad satırda hata var (kırmızı yazıya bak).")
            }
            _toasts.tryEmit(msg)
            when {
                hasMore < 0 -> _closeScreen.tryEmit(Unit)
                hasMore > 0 -> load()
                else -> {
                    curSession = null
                    cachedSessionId = null
                    clueBmpCache.clear()
                    _uiState.value = ReviewUiState(
                        hasSession = false,
                        header = "Onay bekleyen bir şey yok ✔",
                        summary = "Tüm kelimeler işlendi."
                    )
                }
            }
        }
    }

    fun finishClicked() {
        val sid = _uiState.value.sessionId ?: return
        viewModelScope.launch {
            val (saved, bad, errors, remaining) = withContext(Dispatchers.IO) {
                val (sv, bd, errs) = applyEntriesOnIo()
                store.updateDrafts(sid, _uiState.value.items.map { Triple(it.item.id, it.text, it.checked) })
                val rem = store.snapshot().firstOrNull { it.id == sid }?.items?.size ?: 0
                List4(sv, bd, errs, rem)
            }
            _uiState.update { st ->
                st.copy(items = st.items.map { it.copy(error = errors[it.item.id]) })
            }
            if (bad > 0) {
                _toasts.tryEmit("$bad satırda hata var. Düzelt (veya sil) sonra tekrar Bitir'e bas.")
                load()
                return@launch
            }
            if (remaining == 0) {
                _toasts.tryEmit("$saved kelime kaydedildi. Bulmaca tamamlandı, görüntü silindi.")
                if (fromLearnMode) {
                    _closeScreen.tryEmit(Unit)
                } else {
                    wantId = null
                    load()
                }
                return@launch
            }
            _uiState.update { it.copy(confirmDiscardCount = remaining) }
        }
    }

    private data class List4(val saved: Int, val bad: Int, val errors: Map<String, String>, val remaining: Int)

    fun dismissConfirmDiscard() {
        _uiState.update { it.copy(confirmDiscardCount = null) }
        load()
    }

    fun confirmDiscardAndFinish() {
        val sid = _uiState.value.sessionId ?: return
        val rem = _uiState.value.confirmDiscardCount ?: 0
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                GameLog.i("Review", "bulmaca bitirildi: kalan $rem yuva atıldı")
                store.finishSession(sid)
            }
            _uiState.update { it.copy(confirmDiscardCount = null) }
            if (fromLearnMode) {
                _closeScreen.tryEmit(Unit)
            } else {
                wantId = null
                load()
            }
        }
    }

    fun openShot() {
        val s = curSession ?: return
        viewModelScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val f = store.shotFile(s)
                if (!f.exists()) null else runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
            if (bmp == null) {
                _toasts.tryEmit("Ekran görüntüsü açılamadı.")
            } else {
                _uiState.update { it.copy(shotBitmap = bmp) }
            }
        }
    }

    fun closeShot() {
        _uiState.update { it.copy(shotBitmap = null) }
    }

    override fun onCleared() {
        clueBmpCache.clear()
        super.onCleared()
    }
}
