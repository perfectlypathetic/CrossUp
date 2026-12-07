package com.example.crossup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.crossup.ai.CloudSync
import com.example.crossup.logging.DiagnosticBundle
import com.example.crossup.service.CaptureService
import com.example.crossup.ui.CalibrationBarView
import com.example.crossup.ui.MainDialog
import com.example.crossup.ui.MainScreen
import com.example.crossup.ui.MainViewModel
import com.example.crossup.ui.theme.CrossUpTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private var calBar: CalibrationBarView? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingRel: Updater.Release? = null

    private val calRefreshRunnable = object : Runnable {
        override fun run() {
            if (!vm.uiState.value.checkingStartup) return
            calBar?.invalidate()
            uiHandler.postDelayed(this, 120L)
        }
    }
    private val startupTimeoutRunnable = Runnable {
        if (!vm.uiState.value.checkingStartup) return@Runnable
        GameLog.w("Main", "başlangıç renk kontrolü zaman aşımına uğradı")
        finishStartupCheck()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        GameLog.i("Main", "projection sonucu=${if (result.resultCode == RESULT_OK) "TAMAM" else result.resultCode} veri=${data != null}")
        if (result.resultCode == RESULT_OK && data != null) {
            GameLog.i("Main", "ekran yakalama izni verildi → başlangıç renk kontrolü ile servis başlatılıyor")
            launchCaptureWithStartupCheck(result.resultCode, data)
        }
    }

    private val cloudNewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            vm.onCloudUriPicked(uri, result.data?.flags ?: 0)
        }
    }

    private val cloudPickLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            vm.onCloudUriPicked(uri, result.data?.flags ?: 0)
        }
    }

    private val exportDbLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) vm.exportSnapshot(uri)
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Reddedilse de indirme/kurulum sürer. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        GameLog.init(this)
        GameLog.i("Main", "MainActivity.onCreate | sürüm v${BuildConfig.BUILD_NUMBER} (${BuildConfig.VERSION_NAME})")
        vm.initReminderIfFreshLaunch(savedInstanceState == null)

        setContent {
            CrossUpTheme {
                val state by vm.uiState.collectAsState()
                LaunchedEffect(Unit) {
                    vm.events.collect { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                MainScreen(
                    state = state,
                    onCalibrationBarReady = { calBar = it },
                    onStartCapture = {
                        if (state.checkingStartup) return@MainScreen
                        GameLog.i("Main", "BUTON: Başlat (üstteGösterme izni=${Settings.canDrawOverlays(this@MainActivity)})")
                        if (!Settings.canDrawOverlays(this@MainActivity)) {
                            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                            Toast.makeText(this@MainActivity, "Üstte gösterme iznini ver, sonra tekrar Başlat", Toast.LENGTH_LONG).show()
                        } else {
                            startCaptureRequest()
                        }
                    },
                    onStopCapture = {
                        GameLog.i("Main", "BUTON: Overlay durdur")
                        stopService(Intent(this@MainActivity, CaptureService::class.java))
                    },
                    onOpenOverlaySettings = {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    },
                    onOpenReview = { startActivity(Intent(this, ReviewActivity::class.java)) },
                    onOpenDictionary = vm::openDictionary,
                    onDownloadVisionModel = vm::downloadVisionModel,
                    onUpdateDictionaryWord = vm::updateDictionaryWord,
                    onDeleteDictionaryWord = vm::deleteDictionaryWord,
                    onDismissDictionary = vm::dismissDictionary,
                    onConfirmWordsChange = vm::setConfirmWords,
                    onCheckUpdate = {
                        GameLog.i("Main", "BUTON: Güncelle")
                        vm.checkUpdate(manual = true)
                    },
                    onAcceptUpdate = { rel ->
                        vm.clearUpdatePrompt()
                        startUpdate(rel)
                    },
                    onDeclineUpdate = vm::declineUpdate,
                    onSyncGitHub = vm::syncGitHubNow,
                    onCloudCreate = {
                        GameLog.i("Main", "BUTON: Bulut yeni dosya")
                        cloudNewLauncher.launch(
                            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/json"
                                putExtra(Intent.EXTRA_TITLE, "crossup_bulut.json")
                                addFlags(
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                )
                            }
                        )
                    },
                    onCloudPick = {
                        GameLog.i("Main", "BUTON: Bulut mevcut dosya")
                        cloudPickLauncher.launch(
                            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/json"
                                addFlags(
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                )
                            }
                        )
                    },
                    onSyncCloudNow = vm::syncCloudNow,
                    onOpenDisconnectCloud = { vm.setDialog(MainDialog.DISCONNECT_CLOUD) },
                    onConfirmDisconnectCloud = vm::confirmDisconnectCloud,
                    onDismissDisconnectCloud = { vm.setDialog(null) },
                    onExportDb = {
                        GameLog.i("Main", "BUTON: Veritabanını farklı kaydet")
                        exportDbLauncher.launch(CloudSync.defaultExportName())
                    },
                    onLogEnabledChange = vm::setLogEnabled,
                    onLogMinLevelChange = vm::setLogMinLevel,
                    onTelemetryEnabledChange = vm::setTelemetryEnabled,
                    onOpenLogViewer = vm::openLogViewer,
                    onDismissLogViewer = vm::dismissLogViewer,
                    onRefreshLogViewer = vm::refreshLogViewer,
                    onShareDiagBundle = ::shareDiagBundle,
                    onShareLog = {
                        GameLog.i("Main", "BUTON: Logu paylaş")
                        GameLog.share(this) { msg ->
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                            vm.refreshInfo()
                        }
                    },
                    onClearLogsRequest = { vm.setDialog(MainDialog.CLEAR_LOGS) },
                    onConfirmClearLogs = vm::confirmClearLogs,
                    onDismissClearLogs = { vm.setDialog(null) },
                    onToggleAdvanced = vm::toggleAdvanced,
                    onOpenGitHubToken = { vm.setDialog(MainDialog.GITHUB_TOKEN) },
                    onSaveGitHubToken = vm::saveGitHubToken,
                    onClearGitHubToken = vm::clearGitHubToken,
                    onDismissGitHubToken = { vm.setDialog(null) },
                    onOpenResetDb = { vm.setDialog(MainDialog.RESET_DB) },
                    onConfirmResetDb = vm::confirmResetDb,
                    onDismissResetDb = { vm.setDialog(null) },
                    onDismissPendingReminder = vm::dismissPendingReminder,
                    onOpenDisplaySettings = { openSettings(Settings.ACTION_DISPLAY_SETTINGS) },
                    onDismissFilterBlocked = { vm.setFilterBlocked(null) }
                )
            }
        }
    }

    private fun shareDiagBundle() {
        val s = vm.uiState.value
        val summary = "Kayıtlı kelime=${s.clueCount}, Harf=${s.letterCount}, TDK=${s.tdkLoaded}"
        DiagnosticBundle.shareBundle(this, summary) { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        Updater.cancelNotif(this, 2)
        Updater.cancelNotif(this, 3)
        Updater.onStatus = { m -> runOnUiThread { if (!isFinishing) vm.setUpdateStatus(m) } }
        if (Updater.busyBuild != 0) vm.setUpdateStatus(Updater.status)

        val pending = pendingRel
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            pendingRel = null
            startUpdate(pending)
        } else if (!vm.uiState.value.checkingStartup) {
            vm.checkUpdate(manual = false)
        }
        vm.refreshReadiness(Settings.canDrawOverlays(this), activeScreenFilters())
        vm.onResumeTasks()
    }

    override fun onPause() {
        Updater.onStatus = null
        super.onPause()
    }

    override fun onDestroy() {
        finishStartupCheck()
        super.onDestroy()
    }

    private fun startCaptureRequest() {
        val active = activeScreenFilters()
        if (active.isNotEmpty()) {
            GameLog.w("Main", "yakalama başlatılamadı: aktif ekran filtreleri=${active.joinToString(", ")}")
            vm.setFilterBlocked(
                "Şu ekran filtreleri açık görünüyor:\n• " + active.joinToString("\n• ") +
                    "\n\nRenkleri bozdukları için harf ve resim tanıma hatalı çalışır. " +
                    "Başlatmak için önce bu filtreleri kapatmalısın."
            )
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    private fun activeScreenFilters(): List<String> {
        val found = mutableListOf<String>()
        fun sec(key: String) = runCatching { Settings.Secure.getInt(contentResolver, key, 0) == 1 }.getOrDefault(false)
        fun sys(key: String) = runCatching { Settings.System.getInt(contentResolver, key, 0) == 1 }.getOrDefault(false)
        if (sec("night_display_activated")) found += "Gece ışığı (Night Light)"
        if (sys("blue_light_filter")) found += "Göz konforu kalkanı (Mavi ışık filtresi)"
        if (sys("screen_paper_mode_enabled")) found += "Okuma modu (Xiaomi)"
        if (sys("eyes_protection_mode") || sys("oem_eyecare_enable") || sys("oplus_customize_eye_protect_enable")) {
            found += "Göz konforu / mavi ışık filtresi"
        }
        if (sec("reduce_bright_colors_activated")) found += "Ekstra karartma (Extra dim)"
        if (sec(Settings.Secure.ACCESSIBILITY_DISPLAY_INVERSION_ENABLED)) found += "Renk ters çevirme"
        if (sec("accessibility_display_daltonizer_enabled")) found += "Renk düzeltme"
        return found
    }

    private fun launchCaptureWithStartupCheck(res: Int, data: Intent) {
        val bar = calBar
        vm.setCheckingStartup(true)
        if (bar == null) {
            startCaptureServiceWithRects(res, data, null)
            return
        }
        bar.post {
            if (isFinishing || isDestroyed) {
                finishStartupCheck()
                return@post
            }
            val loc = IntArray(2)
            bar.getLocationOnScreen(loc)
            val cw = bar.width
            val ch = bar.height
            val vis = Rect()
            val visible = bar.getGlobalVisibleRect(vis) && vis.height() >= 10
            val bounds = windowManager.currentWindowMetrics.bounds
            val calRects = if (visible && cw >= 20 && ch >= 10) {
                val x0 = loc[0]
                val y0 = loc[1]
                val midX = x0 + cw / 2
                intArrayOf(x0, y0, midX, y0 + ch, midX, y0, x0 + cw, y0 + ch, bounds.width(), bounds.height())
            } else null
            startCaptureServiceWithRects(res, data, calRects)
        }
    }

    private fun startCaptureServiceWithRects(res: Int, data: Intent, calRects: IntArray?) {
        CaptureService.onStartupResult = { resultCode, filterMsg ->
            finishStartupCheck()
            when (resultCode) {
                CaptureService.STARTUP_OK -> {
                    if (!isFinishing && !isDestroyed) moveTaskToBack(true)
                }
                CaptureService.STARTUP_FILTER -> {
                    val msg = filterMsg
                        ?: "Ekranda renk değişimi tespit edildi. Twilight veya ekran filtresini kapatıp tekrar dene."
                    if (!isFinishing && !isDestroyed) vm.setFilterBlocked(msg)
                }
            }
        }
        uiHandler.removeCallbacks(calRefreshRunnable)
        uiHandler.postDelayed(calRefreshRunnable, 120L)
        uiHandler.removeCallbacks(startupTimeoutRunnable)
        uiHandler.postDelayed(startupTimeoutRunnable, 4000L)

        val svcIntent = Intent(this, CaptureService::class.java)
            .putExtra("code", res)
            .putExtra("data", data)
        if (calRects != null) svcIntent.putExtra(CaptureService.EXTRA_CAL_RECTS, calRects)
        startForegroundService(svcIntent)
    }

    private fun finishStartupCheck() {
        vm.setCheckingStartup(false)
        CaptureService.onStartupResult = null
        uiHandler.removeCallbacks(calRefreshRunnable)
        uiHandler.removeCallbacks(startupTimeoutRunnable)
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (e: Exception) {
            Toast.makeText(this, "Ayar ekranı açılamadı. Elle: Ayarlar'dan ekran / erişilebilirlik bölümüne gir.", Toast.LENGTH_LONG).show()
        }
    }

    private fun startUpdate(rel: Updater.Release) {
        if (Updater.busyBuild != 0) {
            vm.setUpdateStatus(Updater.status)
            return
        }
        GameLog.i("Update", "güncelleme başlatıldı: ${rel.tag} (kurulum izni=${packageManager.canRequestPackageInstalls()})")
        if (!packageManager.canRequestPackageInstalls()) {
            pendingRel = rel
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            Toast.makeText(this, "Bu uygulamaya \"bilinmeyen uygulamaları yükle\" iznini ver, sonra uygulamaya geri dön; güncelleme otomatik devam eder", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        Updater.begin(rel.build)
        vm.setUpdateStatus(Updater.status)
        try {
            startForegroundService(
                Intent(this, UpdateService::class.java)
                    .putExtra("url", rel.apkUrl)
                    .putExtra("build", rel.build)
                    .putExtra("tag", rel.tag)
                    .putExtra("sha256Url", rel.sha256Url)
            )
        } catch (e: Exception) {
            GameLog.e("Update", "güncelleme servisi başlatılamadı", e)
            Updater.finish("Güncelleme başlatılamadı: ${e.message}")
            vm.setUpdateStatus(Updater.status)
        }
    }
}
