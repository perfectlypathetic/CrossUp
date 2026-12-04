package com.example.crossup

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.*
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.service.CaptureService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private lateinit var goBtn: Button
    private lateinit var calBar: CalibrationBarView
    private lateinit var rootScroll: ScrollView
    private lateinit var info: TextView
    private lateinit var updInfo: TextView
    private lateinit var pendBtn: Button

    // Başlatma sırasında renk filtresi / Twilight kontrolü durumu
    private var checkingStartup = false
    private val uiHandler = Handler(Looper.getMainLooper())

    /** Ekrana bağlı kapsam: Activity yok olunca iptal edilir, sonuç kapanmış ekrana yazılmaz. */
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * [work]'ü arka planda ([AppScope], ekran kapansa da tamamlanır) çalıştırır; sonucu ekran hâlâ
     * açıksa ana iş parçacığında [onResult]'a verir. Hata loglanır, uygulama çökmez.
     */
    private fun <T> background(tag: String, work: () -> T, onResult: (T) -> Unit = {}) {
        uiScope.launch {
            val result = try {
                AppScope.async { work() }.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                GameLog.e("Main", "arka plan işi hata verdi: $tag", e)
                return@launch
            }
            if (!isFinishing && !isDestroyed) onResult(result)
        }
    }
    private val calRefreshRunnable = object : Runnable {
        override fun run() {
            if (!checkingStartup) return
            calBar.invalidate()
            uiHandler.postDelayed(this, 120L)
        }
    }
    private val startupTimeoutRunnable = Runnable {
        if (!checkingStartup) return@Runnable
        GameLog.w("Main", "başlangıç renk kontrolü zaman aşımına uğradı")
        finishStartupCheck()
    }

    // Güncelleme kontrolü için yardımcı değişkenler
    private var lastCheck = 0L                       // en son ne zaman kontrol edildi
    private var dialogShowing = false                // "Yeni sürüm" penceresi açık mı
    private var pendingRel: Updater.Release? = null  // izin bekleyen güncelleme

    private companion object {
        const val REQ_PROJECTION = 100
        const val REQ_CLOUD_NEW = 103
        const val REQ_CLOUD_PICK = 104
        const val REQ_EXPORT_DB = 105
        const val CHECK_INTERVAL_MS = 30_000L        // art arda kontrolü engeller
        var declinedBuild = 0                        // "Sonra" denen sürüm, tekrar sorulmaz
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        GameLog.init(this)
        GameLog.i("Main", "MainActivity.onCreate | sürüm v${BuildConfig.BUILD_NUMBER}")
        goBtn = Button(this).apply { text = "Başlat"; setOnClickListener {
            if (checkingStartup) return@setOnClickListener
            GameLog.i("Main", "BUTON: Başlat (üstteGösterme izni=${Settings.canDrawOverlays(this@MainActivity)})")
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                Toast.makeText(this@MainActivity, "Üstte gösterme iznini ver, sonra tekrar Başlat", Toast.LENGTH_LONG).show()
            } else {
                startCaptureRequest()
            }
        } }
        val calH = (14 * resources.displayMetrics.density).toInt().coerceAtLeast(18)
        val calM = (4 * resources.displayMetrics.density).toInt()
        calBar = CalibrationBarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, calH).apply {
                topMargin = calM; bottomMargin = calM
            }
        }

        // Kelime onayı: yeni kelimeler kaydedilmeden önce sana sorulsun mu?
        val confirmSwitch = Switch(this).apply {
            text = "Yeni kelimeleri kaydetmeden önce bana onaylat"
            setPadding(0, 20, 0, 10)
            isChecked = PendingStore.confirmEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                PendingStore.setConfirmEnabled(this@MainActivity, on)
                Toast.makeText(this@MainActivity,
                    if (on) "Kelime onayı AÇIK" else "Kelime onayı KAPALI: yeni kelimeler sormadan kaydedilir",
                    Toast.LENGTH_SHORT).show()
            }
        }
        pendBtn = Button(this).apply {
            text = "Bekleyen onaylar"
            setOnClickListener { openReview() }
        }

        info = TextView(this).apply { textSize = 14f; setPadding(0, 40, 0, 10) }

        updInfo = TextView(this).apply {
            textSize = 14f; setPadding(0, 10, 0, 10)
            text = "Sürüm: v${BuildConfig.BUILD_NUMBER}"
        }
        val updateBtn = Button(this).apply {
            text = "Güncelle"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Güncelle")
                checkUpdate(manual = true)
            }
        }

        val ghSyncBtn = Button(this).apply {
            text = "Ortak GitHub: şimdi eşitle"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Ortak GitHub eşitle")
                Toast.makeText(this@MainActivity, "GitHub ile eşitleniyor…", Toast.LENGTH_SHORT).show()
                background("github-sync", { GitHubSync.syncNow(applicationContext) }) { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    refreshInfo()
                }
            }
        }
        val cloudNew = Button(this).apply {
            text = "Bulut: yeni dosya oluştur (ilk cihaz)"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Bulut yeni dosya")
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "crossup_bulut.json")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }, REQ_CLOUD_NEW
                )
            }
        }
        val cloudPick = Button(this).apply {
            text = "Bulut: mevcut dosyayı seç (diğer cihaz)"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Bulut mevcut dosya")
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }, REQ_CLOUD_PICK
                )
            }
        }
        val exportDbBtn = Button(this).apply {
            text = "Veritabanını farklı kaydet"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Veritabanını farklı kaydet")
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, CloudSync.defaultExportName())
                    }, REQ_EXPORT_DB
                )
            }
        }
        val ghTokenBtn = Button(this).apply {
            text = "GitHub yükleme tokenı ayarla"
            visibility = View.GONE
            setOnClickListener { askGitHubToken() }
        }
        val resetDb = Button(this).apply {
            text = "Veritabanını sıfırla"
            visibility = View.GONE
            setOnClickListener { confirmResetDb() }
        }
        val advancedToggle = TextView(this).apply {
            text = "Gelişmiş ▸"
            textSize = 14f
            setTextColor(Color.GRAY)
            setPadding(0, 32, 0, 12)
            setOnClickListener {
                val show = resetDb.visibility != View.VISIBLE
                val v = if (show) View.VISIBLE else View.GONE
                ghTokenBtn.visibility = v
                resetDb.visibility = v
                text = if (show) "Gelişmiş ▾" else "Gelişmiş ▸"
            }
        }
        val filterNote = TextView(this).apply {
            textSize = 13f; setPadding(0, 20, 0, 6)
            text = "⚠ Oynamadan önce ekran filtrelerini kapat: gece ışığı, Twilight, ekstra karartma, göz konforu kalkanı, okuma modu, renk ters çevirme. Renkleri değiştirdikleri için harf/hücre okumayı bozar."
        }
        val logSwitch = Switch(this).apply {
            text = "Log kaydı (sadece sorun arayan geliştirici için)"
            setPadding(0, 20, 0, 20)
            isChecked = GameLog.isEnabled(this@MainActivity)
        }
        val logShare = Button(this).apply {
            text = "Logu paylaş / gönder"
            setOnClickListener {
                GameLog.i("Main", "BUTON: Logu paylaş")
                GameLog.share(this@MainActivity) { m ->
                    Toast.makeText(this@MainActivity, m, Toast.LENGTH_LONG).show()
                    refreshInfo()
                }
            }
        }
        val logClear = Button(this).apply {
            text = "Eski logları sil"
            setOnClickListener { confirmClearLogs() }
        }

        // Log düğmeleri sadece log açıkken görünür.
        fun applyLogUi(on: Boolean) {
            val v = if (on) android.view.View.VISIBLE else android.view.View.GONE
            logShare.visibility = v; logClear.visibility = v
        }
        applyLogUi(logSwitch.isChecked)
        logSwitch.setOnCheckedChangeListener { _, on ->
            GameLog.setEnabled(this@MainActivity, on)
            applyLogUi(on)
            refreshInfo()
            Toast.makeText(this@MainActivity,
                if (on) "Log kaydı AÇIK (kapatana kadar açık kalır)" else "Log kaydı kapatıldı",
                Toast.LENGTH_SHORT).show()
        }

        rootScroll = ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40)
                addView(goBtn); addView(calBar)
                addView(confirmSwitch); addView(pendBtn)
                addView(filterNote)
                addView(info)
                addView(updInfo); addView(updateBtn)
                addView(ghSyncBtn)
                addView(cloudNew); addView(cloudPick); addView(exportDbBtn)
                addView(logSwitch); addView(logShare); addView(logClear)
                addView(advancedToggle); addView(ghTokenBtn); addView(resetDb)
            })
        }
        setContentView(rootScroll)
        // Güncelleme kontrolü onResume'da otomatik yapılır (uygulama her açıldığında).

        // Uygulama yeni açıldıysa ve önceki oyundan onay bekleyen bir şey kaldıysa (ör. telefon kapanmıştı) sor.
        val waiting = PendingStore.get(this).sessionCount()
        if (s == null && waiting > 0) {
            AlertDialog.Builder(this)
                .setTitle("Onay bekleyen bulmaca var")
                .setMessage("Önceki oyundan $waiting bulmaca için onay bekleyen kelime / çözülmemiş yuva kaldı. " +
                    "Bulmacanın ekran görüntüsü de saklı. Şimdi bakmak ister misin?")
                .setPositiveButton("Bak") { _, _ -> openReview() }
                .setNegativeButton("Sonra", null)
                .show()
        }
    }

    private fun openReview() {
        startActivity(Intent(this, ReviewActivity::class.java))
    }

    private fun askGitHubToken() {
        val has = GitHubSync.hasToken(this)
        val input = EditText(this).apply {
            hint = if (has) "Yeni token (kayıtlı token var)" else "github_pat_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(input)
        }
        val b = AlertDialog.Builder(this)
            .setTitle("GitHub yükleme tokenı")
            .setMessage(
                "Çözdüğün kelimelerin haftada bir GitHub'a otomatik yüklenmesi için " +
                    "sadece bu depoda \"Contents: Read and write\" yetkili Fine-grained PAT gir.\n\n" +
                    "Token girmeden de ortak kelimeleri haftada bir otomatik indirebilirsin."
            )
            .setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isEmpty()) {
                    Toast.makeText(this, "Token boş bırakıldı", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                GitHubSync.setToken(this, t)
                refreshInfo()
                Toast.makeText(this, "Token kaydedildi (haftalık yükleme aktif)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
        if (has) {
            b.setNeutralButton("Tokenı sil") { _, _ ->
                GitHubSync.setToken(this, null)
                refreshInfo()
                Toast.makeText(this, "GitHub yükleme tokenı silindi", Toast.LENGTH_SHORT).show()
            }
        }
        b.show()
    }

    private fun confirmResetDb() {
        val words = ClueDb.get(this).size()
        val letters = LetterDb.get(this).size()
        val pend = PendingStore.get(this).sessionCount()
        AlertDialog.Builder(this)
            .setTitle("Veritabanı sıfırlansın mı?")
            .setMessage(
                "Şu kayıtların tamamı kalıcı olarak silinecek:\n" +
                    "• Kayıtlı kelimeler: $words\n" +
                    "• Harf şablonları: $letters\n" +
                    "• Onay bekleyen bulmacalar: $pend\n" +
                    "• Varsa bağlı eşitleme dosyası (sync) bağlantısı"
            )
            .setPositiveButton("Evet, sıfırla") { _, _ ->
                GameLog.i("Main", "BUTON: Veritabanını sıfırla")
                val app = applicationContext
                background("db-reset", {
                    CloudSync.clear(app)
                    ClueDb.get(app).clear()
                    LetterDb.get(app).clear()
                    PendingStore.get(app).clear()
                }) {
                    refreshInfo()
                    Toast.makeText(this@MainActivity, "Veritabanı sıfırlandı", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun confirmClearLogs() {
        AlertDialog.Builder(this)
            .setTitle("Loglar silinsin mi?")
            .setMessage("Kayıtlı tüm log dosyaları ve ekran görüntüleri kalıcı olarak silinecek.")
            .setPositiveButton("Evet, sil") { _, _ ->
                GameLog.i("Main", "BUTON: Eski logları sil")
                GameLog.clearOld(this@MainActivity) { m ->
                    Toast.makeText(this@MainActivity, m, Toast.LENGTH_LONG).show()
                    refreshInfo()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    // ---------- Ekran filtresi uyarısı ----------

    private fun checkSystemFiltersAndWarn(): Boolean {
        val active = activeScreenFilters()
        if (active.isEmpty()) return false
        GameLog.w("Main", "yakalama başlatılamadı: aktif ekran filtreleri=${active.joinToString(", ")}")
        showFilterBlockedDialog(
            "Şu ekran filtreleri açık görünüyor:\n• " + active.joinToString("\n• ") +
                "\n\nRenkleri bozdukları için harf ve resim tanıma hatalı çalışır. " +
                "Başlatmak için önce bu filtreleri kapatmalısın."
        )
        return true
    }

    private fun showFilterBlockedDialog(message: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Ekran filtresi açık")
            .setMessage(message)
            .setPositiveButton("Ekran ayarları") { _, _ -> openSettings(Settings.ACTION_DISPLAY_SETTINGS) }
            .setNegativeButton("Tamam", null)
            .show()
    }

    private fun startCaptureRequest() {
        if (checkSystemFiltersAndWarn()) return
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        startActivityForResult(intent, REQ_PROJECTION)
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

    private fun finishStartupCheck() {
        checkingStartup = false
        CaptureService.onStartupResult = null
        uiHandler.removeCallbacks(calRefreshRunnable)
        uiHandler.removeCallbacks(startupTimeoutRunnable)
        if (::goBtn.isInitialized) {
            goBtn.isEnabled = true
            goBtn.text = "Başlat"
        }
    }

    private fun openSettings(action: String) {
        try { startActivity(Intent(action)) } catch (e: Exception) {
            Toast.makeText(this, "Ayar ekranı açılamadı. Elle: Ayarlar'dan ekran / erişilebilirlik bölümüne gir.", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- Otomatik güncelleme (GitHub Releases) ----------

    private fun checkUpdate(manual: Boolean = false) {
        // Güncelleme zaten indiriliyor / kurulum onayı bekliyor: tekrar sorma.
        if (Updater.busyBuild != 0) {
            updInfo.text = Updater.status
            if (manual) Toast.makeText(this, Updater.status, Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        if (!manual && now - lastCheck < CHECK_INTERVAL_MS) return
        lastCheck = now

        updInfo.text = "Güncelleme kontrol ediliyor…"
        background("update-check", { runCatching { Updater.latest() } }) { result ->
            run {
                val rel = result.getOrNull()
                if (rel == null) GameLog.w("Update", "kontrol başarısız: ${result.exceptionOrNull()?.message}")
                else GameLog.i("Update", "kontrol: son=${rel.tag} şu an=v${BuildConfig.BUILD_NUMBER} yeni=${rel.isNewer}")
                if (rel == null) {
                    val msg = "Güncelleme kontrolü başarısız: ${result.exceptionOrNull()?.message}"
                    updInfo.text = msg
                    if (manual) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                } else if (rel.isNewer) {
                    updInfo.text = "Yeni sürüm var: ${rel.tag} (şu an: v${BuildConfig.BUILD_NUMBER})"
                    if ((manual || rel.build != declinedBuild) && Updater.busyBuild == 0) askUpdate(rel)
                } else {
                    val msg = "Uygulama güncel (v${BuildConfig.BUILD_NUMBER})"
                    updInfo.text = msg
                    if (manual) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun askUpdate(rel: Updater.Release) {
        if (dialogShowing) return
        dialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Yeni sürüm: ${rel.tag}")
            .setMessage("Şu anki sürüm: v${BuildConfig.BUILD_NUMBER}\n\n${rel.notes}\n\nŞimdi güncellensin mi?")
            .setPositiveButton("Güncelle") { _, _ -> startUpdate(rel) }
            .setNegativeButton("Sonra") { _, _ -> declinedBuild = rel.build }
            .setOnDismissListener { dialogShowing = false }
            .show()
    }

    private fun startUpdate(rel: Updater.Release) {
        if (Updater.busyBuild != 0) { updInfo.text = Updater.status; return }   // çift başlatma yok
        GameLog.i("Update", "güncelleme başlatıldı: ${rel.tag} (kurulum izni=${packageManager.canRequestPackageInstalls()})")
        if (!packageManager.canRequestPackageInstalls()) {
            pendingRel = rel   // izin verilip geri dönünce güncelleme kendiliğinden devam eder
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            Toast.makeText(this, "Bu uygulamaya \"bilinmeyen uygulamaları yükle\" iznini ver, sonra uygulamaya geri dön; güncelleme otomatik devam eder", Toast.LENGTH_LONG).show()
            return
        }
        // Bildirim izni (Android 13+): indirme ilerlemesi bildirimde görünsün. Reddedilse de güncelleme sürer.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 200)
        }
        // İndirme + kurulum ön plan servisinde yapılır: başka uygulamaya geçsen de devam eder.
        Updater.begin(rel.build)
        updInfo.text = Updater.status
        try {
            startForegroundService(Intent(this, UpdateService::class.java)
                .putExtra("url", rel.apkUrl)
                .putExtra("build", rel.build)
                .putExtra("tag", rel.tag)
                .putExtra("sha256Url", rel.sha256Url))
        } catch (e: Exception) {
            GameLog.e("Update", "güncelleme servisi başlatılamadı", e)
            Updater.finish("Güncelleme başlatılamadı: ${e.message}")
            updInfo.text = Updater.status
        }
    }

    override fun onPause() {
        Updater.onStatus = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refreshInfo()
        Updater.cancelNotif(this, 2); Updater.cancelNotif(this, 3)
        // Güncelleme arka planda sürüyorsa durumunu canlı göster.
        Updater.onStatus = { m -> runOnUiThread { if (!isFinishing) updInfo.text = m } }
        if (Updater.busyBuild != 0) updInfo.text = Updater.status

        // İzin için ayarlara gitmiş ve izni vermişse güncellemeye kaldığı yerden devam et,
        // aksi halde yeni sürüm var mı diye otomatik bak.
        val pending = pendingRel
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            pendingRel = null
            startUpdate(pending)
        } else if (!checkingStartup) {
            checkUpdate()
        }

        // TDK sözlüğünü arka planda yükle (yüklüyse hemen biter).
        val tdkDb = TdkDb.get(this)
        if (!tdkDb.isLoaded) {
            background("tdk-load", { tdkDb.ensureLoaded() }) { refreshInfo() }
        }

        // Bulut bağlıysa arka planda eşitle.
        if (CloudSync.uri(this) != null) {
            background("cloud-sync", { CloudSync.sync(applicationContext) }) { refreshInfo() }
        }

        // Haftalık ortak GitHub eşitlemesi (zamanı geldiyse arka planda indirir ve token varsa yükler).
        background("github-sync-due", { GitHubSync.syncIfDue(applicationContext) }) { changed ->
            if (changed) refreshInfo()
        }
    }

    private fun refreshInfo() {
        val cloud = if (CloudSync.uri(this) == null) "Bulut: bağlı değil"
        else "Bulut: bağlı\n" + CloudSync.lastMessage(this)
        val ghRole = if (GitHubSync.hasToken(this)) "indirme + yükleme" else "sadece indirme"
        val ghLast = GitHubSync.lastMessage(this)
        val ghLine = "Ortak GitHub ($ghRole): " + (ghLast.ifBlank { "haftalık otomatik" })
        val tdkDb = TdkDb.get(this)
        val tdkLine = when {
            tdkDb.isLoaded -> "TDK: yüklendi (${tdkDb.wordCount} madde)"
            tdkDb.lastError.isNotEmpty() -> "TDK: yüklenemedi (${tdkDb.lastError})"
            else -> "TDK: yükleniyor…"
        }
        val ps = PendingStore.get(this)
        pendBtn.text = "Bekleyen onaylar (${ps.sessionCount()} bulmaca)"
        pendBtn.visibility = if (ps.sessionCount() > 0) android.view.View.VISIBLE else android.view.View.GONE
        info.text = "Kayıtlı kelime: ${ClueDb.get(this).size()}\n" +
            (if (ps.sessionCount() > 0) "Onay bekleyen: ${ps.sessionCount()} bulmaca, ${ps.itemCount()} yuva\n" else "") +
            "Kayıtlı harf şablonu: ${LetterDb.get(this).size()}\n" +
            tdkLine + "\n" +
            ghLine + "\n" +
            cloud + "\n" +
            GameLog.statusLine()
    }

    override fun onDestroy() {
        finishStartupCheck()
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        GameLog.i("Main", "onActivityResult istek=$req sonuç=${if (res == RESULT_OK) "TAMAM" else res.toString()} veri=${data != null}")
        if (res != RESULT_OK || data == null) return

        when (req) {
            REQ_PROJECTION -> {
                GameLog.i("Main", "ekran yakalama izni verildi → başlangıç renk kontrolü ile servis başlatılıyor")
                launchCaptureWithStartupCheck(res, data)
            }
            REQ_CLOUD_NEW, REQ_CLOUD_PICK -> {
                val uri = data.data ?: return
                CloudSync.setUri(this, uri, data.flags)
                Toast.makeText(this, "Eşitleniyor…", Toast.LENGTH_SHORT).show()
                background("cloud-sync-first", { CloudSync.sync(applicationContext) }) { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    refreshInfo()
                }
            }
            REQ_EXPORT_DB -> {
                val uri = data.data ?: return
                Toast.makeText(this, "Veritabanı kaydediliyor…", Toast.LENGTH_SHORT).show()
                background("db-export", { CloudSync.exportSnapshot(applicationContext, uri) }) { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchCaptureWithStartupCheck(res: Int, data: Intent) {
        checkingStartup = true
        goBtn.isEnabled = false
        goBtn.text = "Ekran renkleri kontrol ediliyor…"

        val vis = Rect()
        if (!calBar.getGlobalVisibleRect(vis) || vis.height() < 12) {
            rootScroll.scrollTo(0, 0)
        }

        calBar.post {
            if (isFinishing || isDestroyed) {
                finishStartupCheck()
                return@post
            }
            val loc = IntArray(2)
            calBar.getLocationOnScreen(loc)
            val cw = calBar.width
            val ch = calBar.height
            val bounds = windowManager.currentWindowMetrics.bounds
            val calRects = if (cw >= 20 && ch >= 10) {
                val x0 = loc[0]; val y0 = loc[1]; val midX = x0 + cw / 2
                intArrayOf(x0, y0, midX, y0 + ch, midX, y0, x0 + cw, y0 + ch, bounds.width(), bounds.height())
            } else null

            CaptureService.onStartupResult = { resultCode, filterMsg ->
                finishStartupCheck()
                when (resultCode) {
                    CaptureService.STARTUP_OK -> {
                        if (!isFinishing && !isDestroyed) moveTaskToBack(true) // Bundle'a geç
                    }
                    CaptureService.STARTUP_FILTER -> {
                        val msg = filterMsg
                            ?: "Ekranda renk değişimi tespit edildi. Twilight veya ekran filtresini kapatıp tekrar dene."
                        showFilterBlockedDialog(msg)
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
    }

    /**
     * Başlatma sırasında ekran filtresi / Twilight tespiti için sabit renkli referans şerit.
     * Bitmap ile çizildiği ve force-dark kapatıldığı için OEM koyu tema müdahalesinden etkilenmez.
     * Sol yarı: saf beyaz (#FFFFFF), sağ yarı: referans mavi (#2196F3).
     */
    private class CalibrationBarView(ctx: Context) : View(ctx) {
        private val bmp = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888).apply {
            setPixel(0, 0, Color.WHITE)
            setPixel(1, 0, CaptureService.CAL_BLUE)
        }
        private val paint = Paint().apply {
            isFilterBitmap = false
            isDither = false
        }
        private val srcLeft = Rect(0, 0, 1, 1)
        private val srcRight = Rect(1, 0, 2, 1)
        private val dstLeft = Rect()
        private val dstRight = Rect()

        init {
            isForceDarkAllowed = false
        }

        override fun onDraw(canvas: Canvas) {
            val mid = width / 2
            dstLeft.set(0, 0, mid, height)
            dstRight.set(mid, 0, width, height)
            canvas.drawBitmap(bmp, srcLeft, dstLeft, paint)
            canvas.drawBitmap(bmp, srcRight, dstRight, paint)
        }
    }
}
