package com.example.crossup.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.crossup.AppScope
import com.example.crossup.BuildConfig
import com.example.crossup.CrossUpApp
import com.example.crossup.GameLog
import com.example.crossup.Updater
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import com.example.crossup.ai.PendingStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val clueCount: Int = 0,
    val letterCount: Int = 0,
    val pendingSessions: Int = 0,
    val pendingItems: Int = 0,
    val tdkLine: String = "TDK: yükleniyor…",
    val ghLine: String = "",
    val cloudLine: String = "",
    val logLine: String = "",
    val logEnabled: Boolean = false,
    val confirmWords: Boolean = true,
    val updateStatus: String = "Sürüm: v${BuildConfig.BUILD_NUMBER} (${BuildConfig.VERSION_NAME})",
    val checkingStartup: Boolean = false,
    val advancedExpanded: Boolean = false,
    val hasGitHubToken: Boolean = false,
    val pendingReminderSessions: Int = 0,
    val updatePrompt: Updater.Release? = null,
    val showGitHubTokenDialog: Boolean = false,
    val showResetDbDialog: Boolean = false,
    val showClearLogsDialog: Boolean = false,
    val filterBlockedMessage: String? = null
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val container = CrossUpApp.container(app)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var lastUpdateCheckMs = 0L
    private var declinedBuild = 0

    companion object {
        private const val CHECK_INTERVAL_MS = 30_000L
    }

    fun initReminderIfFreshLaunch(isFreshLaunch: Boolean) {
        if (!isFreshLaunch) return
        viewModelScope.launch {
            val waiting = withContext(Dispatchers.IO) { container.pendingStore.sessionCount() }
            if (waiting > 0) {
                _uiState.update { it.copy(pendingReminderSessions = waiting) }
            }
        }
    }

    fun dismissPendingReminder() {
        _uiState.update { it.copy(pendingReminderSessions = 0) }
    }

    fun refreshInfo() {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                val tdkDb = container.tdkDb
                val tdkLine = when {
                    tdkDb.isLoaded -> "TDK: yüklendi (${tdkDb.wordCount} madde)"
                    tdkDb.lastError.isNotEmpty() -> "TDK: yüklenemedi (${tdkDb.lastError})"
                    else -> "TDK: yükleniyor…"
                }
                val hasToken = GitHubSync.hasToken(ctx)
                val ghRole = if (hasToken) "indirme + yükleme" else "sadece indirme"
                val ghLast = GitHubSync.lastMessage(ctx)
                val ghLine = "Ortak GitHub ($ghRole): " + ghLast.ifBlank { "haftalık otomatik" }
                val cloudLine = if (CloudSync.uri(ctx) == null) "Bulut: bağlı değil"
                else "Bulut: bağlı\n" + CloudSync.lastMessage(ctx)
                val ps = container.pendingStore
                MainUiState(
                    clueCount = container.clueDb.size(),
                    letterCount = container.letterDb.size(),
                    pendingSessions = ps.sessionCount(),
                    pendingItems = ps.itemCount(),
                    tdkLine = tdkLine,
                    ghLine = ghLine,
                    cloudLine = cloudLine,
                    logLine = GameLog.statusLine(),
                    logEnabled = GameLog.isEnabled(ctx),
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
                    ghLine = snap.ghLine,
                    cloudLine = snap.cloudLine,
                    logLine = snap.logLine,
                    logEnabled = snap.logEnabled,
                    confirmWords = snap.confirmWords,
                    hasGitHubToken = snap.hasGitHubToken
                )
            }
        }
    }

    fun onResumeTasks() {
        val ctx = getApplication<Application>()
        refreshInfo()
        val tdkDb = container.tdkDb
        if (!tdkDb.isLoaded) {
            viewModelScope.launch(Dispatchers.IO) {
                tdkDb.ensureLoaded()
                refreshInfo()
            }
        }
        if (CloudSync.uri(ctx) != null) {
            viewModelScope.launch(Dispatchers.IO) {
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

    fun toggleAdvanced() {
        _uiState.update { it.copy(advancedExpanded = !it.advancedExpanded) }
    }

    fun setCheckingStartup(checking: Boolean) {
        _uiState.update { it.copy(checkingStartup = checking) }
    }

    fun showFilterBlocked(msg: String) {
        _uiState.update { it.copy(filterBlockedMessage = msg) }
    }

    fun dismissFilterBlocked() {
        _uiState.update { it.copy(filterBlockedMessage = null) }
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
        _events.tryEmit("Veritabanı kaydediliyor…")
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) { CloudSync.exportSnapshot(ctx, uri) }
            _events.tryEmit(msg)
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
                    _uiState.update {
                        it.copy(
                            updateStatus = "Yeni sürüm var: ${rel.tag} (şu an: v${BuildConfig.BUILD_NUMBER})",
                            updatePrompt = if ((manual || rel.build != declinedBuild) && Updater.busyBuild == 0) rel else null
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

    fun declineUpdate(build: Int) {
        declinedBuild = build
        _uiState.update { it.copy(updatePrompt = null) }
    }

    fun clearUpdatePrompt() {
        _uiState.update { it.copy(updatePrompt = null) }
    }

    fun openGitHubTokenDialog() {
        _uiState.update { it.copy(showGitHubTokenDialog = true) }
    }

    fun dismissGitHubTokenDialog() {
        _uiState.update { it.copy(showGitHubTokenDialog = false) }
    }

    fun saveGitHubToken(raw: String) {
        val ctx = getApplication<Application>()
        val t = raw.trim()
        if (t.isEmpty()) {
            _events.tryEmit("Token boş bırakıldı")
            return
        }
        GitHubSync.setToken(ctx, t)
        _uiState.update { it.copy(showGitHubTokenDialog = false) }
        refreshInfo()
        _events.tryEmit("Token kaydedildi (haftalık yükleme aktif)")
    }

    fun clearGitHubToken() {
        val ctx = getApplication<Application>()
        GitHubSync.setToken(ctx, null)
        _uiState.update { it.copy(showGitHubTokenDialog = false) }
        refreshInfo()
        _events.tryEmit("GitHub yükleme tokenı silindi")
    }

    fun openResetDbDialog() {
        _uiState.update { it.copy(showResetDbDialog = true) }
    }

    fun dismissResetDbDialog() {
        _uiState.update { it.copy(showResetDbDialog = false) }
    }

    fun confirmResetDb() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Veritabanını sıfırla")
        _uiState.update { it.copy(showResetDbDialog = false) }
        AppScope.launch {
            CloudSync.clear(ctx)
            container.clueDb.clear()
            container.letterDb.clear()
            container.pendingStore.clear()
            refreshInfo()
            _events.tryEmit("Veritabanı sıfırlandı")
        }
    }

    fun openClearLogsDialog() {
        _uiState.update { it.copy(showClearLogsDialog = true) }
    }

    fun dismissClearLogsDialog() {
        _uiState.update { it.copy(showClearLogsDialog = false) }
    }

    fun confirmClearLogs() {
        val ctx = getApplication<Application>()
        GameLog.i("Main", "BUTON: Eski logları sil")
        _uiState.update { it.copy(showClearLogsDialog = false) }
        GameLog.clearOld(ctx) { msg ->
            _events.tryEmit(msg)
            refreshInfo()
        }
    }
}
