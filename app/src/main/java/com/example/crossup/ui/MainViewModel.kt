package com.example.crossup.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.crossup.AppScope
import com.example.crossup.BuildConfig
import com.example.crossup.GameLog
import com.example.crossup.Updater
import com.example.crossup.ai.AndroidTdkDb
import com.example.crossup.ai.BackupInterval
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.ClueRecord
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.ai.TfliteIconEmbedder
import com.example.crossup.ai.VisionModelDownloader
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.game.MatchHistoryStore
import com.example.crossup.game.MatchRecord
import com.example.crossup.game.MatchStats
import com.example.crossup.logging.LogEntry
import com.example.crossup.logging.LogLevel
import com.example.crossup.logging.TelemetryStore
import com.example.crossup.security.AppIntegrityChecker
import com.example.crossup.service.CaptureService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class MainDialog { GITHUB_TOKEN, RESET_DB, CLEAR_LOGS, DISCONNECT_CLOUD }

data class MainUiState(
    val clueCount: Int = 0,
    val letterCount: Int = 0,
    val pendingSessions: Int = 0,
    val pendingItems: Int = 0,
    val tdkLine: String = "TDK: yükleniyor…",
    val visionLine: String = "",
    val visionLearnedCount: Int = 0,
    val visionModelAvailable: Boolean = false,
    val visionModelDownloading: Boolean = false,
    val visionDownloadProgress: Int = 0,
    val ghLine: String = "",
    val ghBackupInterval: BackupInterval = BackupInterval.DAILY,
    val cloudLine: String = "",
    val logLine: String = "",
    val logEnabled: Boolean = false,
    val logMinLevel: LogLevel = LogLevel.DEBUG,
    val telemetryEnabled: Boolean = false,
    val telemetrySummary: String = "",
    val matchSummary: String = "",
    val matchStats: MatchStats? = null,
    val recentMatches: List<MatchRecord> = emptyList(),
    val integrityLine: String = "",
    val confirmWords: Boolean = true,
    val updateStatus: String = "Sürüm: v${BuildConfig.BUILD_NUMBER} (${BuildConfig.VERSION_NAME})",
    val checkingStartup: Boolean = false,
    val isServiceRunning: Boolean = false,
    val hasOverlayPermission: Boolean = true,
    val activeFilters: List<String> = emptyList(),
    val tdkLoaded: Boolean = false,
    val isCloudConnected: Boolean = false,
    val advancedExpanded: Boolean = false,
    val hasGitHubToken: Boolean = false,
    val pendingReminderSessions: Int = 0,
    val updatePrompt: Updater.Release? = null,
    val updatePromptCached: Boolean = false,
    val activeDialog: MainDialog? = null,
    val showDictionaryDialog: Boolean = false,
    val dictionaryRecords: List<ClueRecord> = emptyList(),
    val showLogViewerDialog: Boolean = false,
    val logEntries: List<LogEntry> = emptyList(),
    val filterBlockedMessage: String? = null
)

@HiltViewModel
class MainViewModel @Inject constructor(
    app: Application,
    private val clueDb: ClueDb,
    private val letterDb: LetterDb,
    private val pendingStore: PendingStore,
    private val tdkDb: TdkDb,
    private val db: CrossUpDatabase,
    private val iconEmbedder: TfliteIconEmbedder
) : AndroidViewModel(app) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var lastUpdateCheckMs = 0L
    private var declinedBuild = 0

    companion object {
        private const val CHECK_INTERVAL_MS = 30_000L
    }

    init {
        viewModelScope.launch {
            CaptureService.isRunning.collect { running ->
                _uiState.update { it.copy(isServiceRunning = running) }
            }
        }
        viewModelScope.launch {
            combine(
                db.clueDao().observeCount(),
                db.letterDao().observeCount(),
                db.pendingDao().observeSessionCount(),
                db.pendingDao().observeItemCount()
            ) { clues, letters, pSessions, pItems ->
                intArrayOf(clues, letters, pSessions, pItems)
            }.collect { counts ->
                _uiState.update {
                    it.copy(
                        clueCount = counts[0],
                        letterCount = counts[1],
                        pendingSessions = counts[2],
                        pendingItems = counts[3]
                    )
                }
            }
        }
        viewModelScope.launch {
            AndroidTdkDb.readyFlow.collect { ready ->
                if (ready) refreshInfo(fastOnly = true)
            }
        }
        viewModelScope.launch {
            iconEmbedder.readyFlow.collect { ready ->
                if (ready) refreshInfo(fastOnly = false)
            }
        }
        viewModelScope.launch {
            val flow = withContext(Dispatchers.IO) { MatchHistoryStore.observe(getApplication(), 15) }
            flow.collect { snap ->
                if (snap != null) {
                    _uiState.update {
                        it.copy(
                            matchSummary = snap.summaryLine,
                            matchStats = snap.stats,
                            recentMatches = snap.recent
                        )
                    }
                }
            }
        }
    }

    fun refreshReadiness(hasOverlayPermission: Boolean, activeFilters: List<String>) {
        _uiState.update {
            it.copy(
                hasOverlayPermission = hasOverlayPermission,
                activeFilters = activeFilters
            )
        }
    }

    fun initReminderIfFreshLaunch(isFreshLaunch: Boolean) {
        if (!isFreshLaunch) return
        viewModelScope.launch {
            val waiting = withContext(Dispatchers.IO) { pendingStore.sessionCount() }
            if (waiting > 0) {
                _uiState.update { it.copy(pendingReminderSessions = waiting) }
            }
        }
    }

    fun dismissPendingReminder() {
        _uiState.update { it.copy(pendingReminderSessions = 0) }
    }

    fun refreshInfo(fastOnly: Boolean = false) {
        val tdkLineFast = when {
            tdkDb.isLoaded -> "TDK: yüklendi (${tdkDb.wordCount} madde)"
            tdkDb.lastError.isNotEmpty() -> "TDK: yüklenemedi (${tdkDb.lastError})"
            else -> "TDK: yükleniyor…"
        }
        _uiState.update { cur ->
            cur.copy(
                tdkLine = tdkLineFast,
                tdkLoaded = tdkDb.isLoaded,
                visionLine = iconEmbedder.peekStatusSummary(),
                visionModelAvailable = iconEmbedder.isModelAvailable
            )
        }
        if (fastOnly) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                val tdkLine = when {
                    tdkDb.isLoaded -> "TDK: yüklendi (${tdkDb.wordCount} madde)"
                    tdkDb.lastError.isNotEmpty() -> "TDK: yüklenemedi (${tdkDb.lastError})"
                    else -> "TDK: yükleniyor…"
                }
                val visionLine = iconEmbedder.peekStatusSummary()
                val visionLearnedCount = if (iconEmbedder.isReady) iconEmbedder.learnedCount else 0
                val visionModelAvailable = iconEmbedder.isModelAvailable
                val hasToken = GitHubSync.hasToken(ctx)
                val backupInterval = GitHubSync.getBackupInterval(ctx)
                val ghRole = if (hasToken) "çift yönlü yedek (${backupInterval.labelTr})" else "sadece indirme"
                val ghLast = GitHubSync.lastMessage(ctx)
                val ghLine = "GitHub ($ghRole): " + ghLast.ifBlank { if (hasToken) "otomatik" else "haftalık otomatik" }
                val cloudConnected = CloudSync.uri(ctx) != null
                val cloudLine = if (!cloudConnected) "Bulut: bağlı değil"
                else "Bulut: bağlı\n" + CloudSync.lastMessage(ctx)
                val hist = MatchHistoryStore.observe(ctx, 15).value
                val cur = _uiState.value
                MainUiState(
                    clueCount = clueDb.peekSize().takeIf { it > 0 } ?: cur.clueCount,
                    letterCount = letterDb.peekSize().takeIf { it > 0 } ?: cur.letterCount,
                    pendingSessions = pendingStore.peekSessionCount().takeIf { it > 0 } ?: cur.pendingSessions,
                    pendingItems = pendingStore.peekItemCount().takeIf { it > 0 } ?: cur.pendingItems,
                    tdkLine = tdkLine,
                    visionLine = visionLine,
                    visionLearnedCount = visionLearnedCount,
                    visionModelAvailable = visionModelAvailable,
                    tdkLoaded = tdkDb.isLoaded,
                    ghLine = ghLine,
                    ghBackupInterval = backupInterval,
                    cloudLine = cloudLine,
                    isCloudConnected = cloudConnected,
                    logLine = GameLog.statusLine(),
                    logEnabled = GameLog.isEnabled(ctx),
                    logMinLevel = GameLog.getMinLevel(ctx),
                    telemetryEnabled = TelemetryStore.isEnabled(ctx),
                    telemetrySummary = TelemetryStore.summaryLine(ctx),
                    matchSummary = hist?.summaryLine ?: MatchHistoryStore.summaryLine(ctx),
                    matchStats = hist?.stats ?: MatchHistoryStore.stats(ctx),
                    recentMatches = hist?.recent ?: MatchHistoryStore.recent(ctx, 15),
                    integrityLine = AppIntegrityChecker.check(ctx).summaryLabel(),
                    confirmWords = PendingStore.confirmEnabled(ctx),
                    hasGitHubToken = hasToken
                )
            }
            _uiState.update { cur ->
                cur.copy(
                    clueCount = snap.clueCount,
                    letterCount = snap.letterCount,
                    pendingSessions = snap.pendingSessions,
                    pendingItems = snap.pendingItems,
                    tdkLine = snap.tdkLine,
                    visionLine = snap.visionLine,
                    visionLearnedCount = snap.visionLearnedCount,
                    visionModelAvailable = snap.visionModelAvailable,
                    tdkLoaded = snap.tdkLoaded,
                    ghLine = snap.ghLine,
                    ghBackupInterval = snap.ghBackupInterval,
                    cloudLine = snap.cloudLine,
                    isCloudConnected = snap.isCloudConnected,
                    logLine = snap.logLine,
                    logEnabled = snap.logEnabled,
                    logMinLevel = snap.logMinLevel,
                    telemetryEnabled = snap.telemetryEnabled,
                    telemetrySummary = snap.telemetrySummary,
                    matchSummary = snap.matchSummary,
                    matchStats = snap.matchStats,
                    recentMatches = snap.recentMatches,
                    integrityLine = snap.integrityLine,
                    confirmWords = snap.confirmWords,
                    hasGitHubToken = snap.hasGitHubToken
                )
            }
        }
    }

    fun onResumeTasks() {
        val ctx = getApplication<Application>()
        refreshInfo()
        if (!tdkDb.isLoaded) {
            viewModelScope.launch(Dispatchers.IO) {
                val ok = tdkDb.ensureLoaded()
                AndroidTdkDb.notifyReady(ok)
                refreshInfo()
            }
        }
        if (CloudSync.uri(ctx) != null) {
            viewModelScope.launch(Dispatchers.IO) {
                clueDb.ensureLoaded()
                letterDb.ensureLoaded()
                CloudSync.sync(ctx)
                refreshInfo()
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (GitHubSync.syncIfDue(ctx)) refreshInfo()
        }
    }

    fun setConfirmWords(on: Boolean) {
        val ctx = getApplication<Application>()
        PendingStore.setConfirmEnabled(ctx, on)
        _uiState.update { it.copy(confirmWords = on) }
        _events.tryEmit(if (on) "Kelime onayı AÇIK" else "Kelime onayı KAPALI: yeni kelimeler sormadan kaydedilir")
    }

    fun setLogEnabled(on: Boolean) {
        val ctx = getApplication<Application>()
        GameLog.setEnabled(ctx, on)
        _uiState.update { it.copy(logEnabled = on) }
        refreshInfo()
        _events.tryEmit(if (on) "Log kaydı AÇIK (kapatana kadar açık kalır)" else "Log kaydı kapatıldı")
    }

    fun setLogMinLevel(level: LogLevel) {
        val ctx = getApplication<Application>()
        GameLog.setMinLevel(ctx, level)
        _uiState.update { it.copy(logMinLevel = level) }
        refreshInfo()
    }

    fun setTelemetryEnabled(on: Boolean) {
        val ctx = getApplication<Application>()
        TelemetryStore.setEnabled(ctx, on)
        _uiState.update { it.copy(telemetryEnabled = on) }
        refreshInfo()
        _events.tryEmit(if (on) "Opt-in telemetri AÇIK (cihaz içinde tutulur)" else "Telemetri kapatıldı")
    }

    fun openLogViewer() {
        _uiState.update {
            it.copy(showLogViewerDialog = true, logEntries = GameLog.recentEntries(2000))
        }
    }

    fun dismissLogViewer() {
        _uiState.update { it.copy(showLogViewerDialog = false) }
    }

    fun toggleAdvanced() {
        _uiState.update { it.copy(advancedExpanded = !it.advancedExpanded) }
    }

    fun setCheckingStartup(checking: Boolean) {
        _uiState.update { it.copy(checkingStartup = checking) }
    }

    fun setFilterBlocked(msg: String?) {
        _uiState.update { it.copy(filterBlockedMessage = msg) }
    }

    fun downloadVisionModel() {
        if (_uiState.value.visionModelDownloading) return
        _uiState.update { it.copy(visionModelDownloading = true, visionDownloadProgress = 0) }
        GameLog.i("Vision", "BUTON: Görsel AI modelini indir")
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    VisionModelDownloader.download(iconEmbedder.modelFile()) { pct ->
                        _uiState.update { it.copy(visionDownloadProgress = pct) }
                    }.map {
                        iconEmbedder.reload()
                    }
                }
                res.onSuccess {
                    GameLog.i("Vision", "model hazır: ${iconEmbedder.statusSummary()}")
                    _events.tryEmit("Görsel AI modeli indirildi ve etkinleştirildi")
                    refreshInfo()
                }.onFailure { err ->
                    GameLog.w("Vision", "model indirilemedi: ${err.message}")
                    _events.tryEmit("Görsel AI indirilemedi: ${err.message}")
                }
            } finally {
                _uiState.update { it.copy(visionModelDownloading = false, visionDownloadProgress = 0) }
            }
        }
    }

    fun syncGitHubNow() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Ortak GitHub eşitle")
        _events.tryEmit("GitHub ile eşitleniyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { GitHubSync.syncNow(ctx) }
            _events.tryEmit(msg)
            refreshInfo()
        }
    }

    fun setGitHubBackupInterval(interval: BackupInterval) {
        val ctx = getApplication<Application>()
        GitHubSync.setBackupInterval(ctx, interval)
        _uiState.update { it.copy(ghBackupInterval = interval) }
        refreshInfo()
        _events.tryEmit("Otomatik GitHub yedeği: ${interval.labelTr}")
    }

    fun syncCloudNow() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Bulut şimdi eşitle")
        _events.tryEmit("Bulut ile eşitleniyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { CloudSync.sync(ctx) }
            _events.tryEmit(msg)
            refreshInfo()
        }
    }

    fun setDialog(dialog: MainDialog?) {
        _uiState.update { it.copy(activeDialog = dialog) }
    }

    fun confirmDisconnectCloud() {
        val ctx = getApplication<Application>()
        _uiState.update { it.copy(activeDialog = null) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CloudSync.clear(ctx) }
            refreshInfo()
            _events.tryEmit("Bulut bağlantısı kesildi (yerel veriler korundu)")
        }
    }

    fun openDictionary() {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { clueDb.listRecords() }
            _uiState.update { it.copy(showDictionaryDialog = true, dictionaryRecords = list) }
        }
    }

    fun dismissDictionary() {
        _uiState.update { it.copy(showDictionaryDialog = false) }
    }

    fun updateDictionaryWord(clueKey: String, oldWord: String, newWord: String) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                clueDb.updateWord(clueKey, oldWord, newWord)
            }
            if (ok) {
                val list = withContext(Dispatchers.IO) { clueDb.listRecords() }
                _uiState.update { it.copy(dictionaryRecords = list) }
                refreshInfo()
                _events.tryEmit("\"$oldWord\" → \"$newWord\" güncellendi")
                if (CloudSync.uri(ctx) != null) {
                    AppScope.launch { CloudSync.sync(ctx) }
                }
            } else {
                _events.tryEmit("Kelime güncellenemedi (yalnızca Türkçe harfler kullanın)")
            }
        }
    }

    fun deleteDictionaryWord(clueKey: String, word: String) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                clueDb.deleteWord(clueKey, word)
            }
            if (ok) {
                val list = withContext(Dispatchers.IO) { clueDb.listRecords() }
                _uiState.update { it.copy(dictionaryRecords = list) }
                refreshInfo()
                _events.tryEmit("\"$word\" silindi (${ClueDb.displayClue(clueKey)})")
            }
        }
    }

    fun onCloudUriPicked(uri: Uri, flags: Int) {
        val ctx = getApplication<Application>()
        CloudSync.setUri(ctx, uri, flags)
        _events.tryEmit("Eşitleniyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { CloudSync.sync(ctx) }
            _events.tryEmit(msg)
            refreshInfo()
        }
    }

    fun exportSnapshot(uri: Uri) {
        val ctx = getApplication<Application>()
        _events.tryEmit("Tam yedek kaydediliyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { CloudSync.exportSnapshot(ctx, uri) }
            _events.tryEmit(msg)
        }
    }

    fun importSnapshot(uri: Uri) {
        val ctx = getApplication<Application>()
        _events.tryEmit("Yedekten içe aktarılıyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { CloudSync.importSnapshot(ctx, uri) }
            _events.tryEmit(msg)
            refreshInfo()
        }
    }

    fun setUpdateStatus(status: String) {
        _uiState.update { it.copy(updateStatus = status) }
    }

    fun checkUpdate(manual: Boolean = false) {
        if (Updater.busyBuild != 0) {
            _uiState.update { it.copy(updateStatus = Updater.status) }
            if (manual) _events.tryEmit(Updater.status)
            return
        }
        val now = System.currentTimeMillis()
        if (!manual && now - lastUpdateCheckMs < CHECK_INTERVAL_MS) return
        lastUpdateCheckMs = now

        _uiState.update { it.copy(updateStatus = "Güncelleme kontrol ediliyor…") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Updater.latest() } }
            val rel = result.getOrNull()
            if (rel == null) {
                val err = result.exceptionOrNull()?.message
                GameLog.w("Update", "kontrol başarısız: $err")
                val msg = "Güncelleme kontrolü başarısız: $err"
                _uiState.update { it.copy(updateStatus = msg) }
                if (manual) _events.tryEmit(msg)
            } else {
                GameLog.i("Update", "kontrol: son=${rel.tag} şu an=v${BuildConfig.BUILD_NUMBER} yeni=${rel.isNewer}")
                if (rel.isNewer) {
                    val cached = withContext(Dispatchers.IO) { Updater.hasCachedApk(getApplication(), rel) }
                    _uiState.update {
                        it.copy(
                            updateStatus = "Yeni sürüm var: ${rel.tag} (şu an: v${BuildConfig.BUILD_NUMBER})" +
                                if (cached) " · Paket hazır" else "",
                            updatePrompt = if ((manual || rel.build != declinedBuild) && Updater.busyBuild == 0) rel else null,
                            updatePromptCached = cached
                        )
                    }
                } else {
                    val msg = "Uygulama güncel (v${BuildConfig.BUILD_NUMBER} · ${BuildConfig.VERSION_NAME})"
                    _uiState.update { it.copy(updateStatus = msg) }
                    if (manual) _events.tryEmit(msg)
                }
            }
        }
    }

    fun dismissUpdatePrompt(declineBuild: Int = 0) {
        if (declineBuild > 0) declinedBuild = declineBuild
        _uiState.update { it.copy(updatePrompt = null) }
    }

    fun saveGitHubToken(raw: String) {
        val ctx = getApplication<Application>()
        val t = raw.trim()
        if (t.isEmpty()) {
            _events.tryEmit("Token boş bırakıldı")
            return
        }
        val saved = GitHubSync.setToken(ctx, t)
        if (!saved) {
            _events.tryEmit("Güvenlik hatası: Android Keystore erişilemedi, token kaydedilmedi")
            return
        }
        _uiState.update { it.copy(activeDialog = null) }
        refreshInfo()
        _events.tryEmit("Token güvenli şekilde kaydedildi (haftalık yükleme aktif)")
    }

    fun clearGitHubToken() {
        val ctx = getApplication<Application>()
        GitHubSync.setToken(ctx, null)
        _uiState.update { it.copy(activeDialog = null) }
        refreshInfo()
        _events.tryEmit("GitHub yükleme tokenı silindi")
    }

    fun confirmResetDb() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Veritabanını sıfırla")
        _uiState.update { it.copy(activeDialog = null) }
        AppScope.launch {
            CloudSync.clear(ctx)
            clueDb.clear()
            letterDb.clear()
            pendingStore.clear()
            iconEmbedder.clearLearned()
            refreshInfo()
            _events.tryEmit("Veritabanı ve öğrenilen görsel AI kayıtları sıfırlandı")
        }
    }

    fun confirmClearLogs() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Eski logları sil")
        _uiState.update { it.copy(activeDialog = null) }
        GameLog.clearOld(ctx) { msg ->
            TelemetryStore.clear(ctx)
            _events.tryEmit(msg)
            refreshInfo()
        }
    }
}
