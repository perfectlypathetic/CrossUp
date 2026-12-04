package com.example.crossup.service

import android.app.*
import android.content.Intent
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*
import com.example.crossup.AppScope
import com.example.crossup.CrossUpApp
import com.example.crossup.GameLog
import com.example.crossup.R
import com.example.crossup.ReviewActivity
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.game.Analysis
import com.example.crossup.game.GameController
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/** Foreground servis: ekranı yakalar, overlay panel + hücre işaretleri gösterir. */
class CaptureService : Service() {
    companion object {
        const val EXTRA_CAL_RECTS = "cal_rects"
        const val STARTUP_OK = 1
        const val STARTUP_FILTER = 2
        const val STARTUP_ABORTED = 3
        const val CAL_BLUE = 0xFF2196F3.toInt()
        private const val PREF_OVERLAY = "overlay_ui"
        private const val KEY_PANEL_X = "panel_x"
        private const val KEY_PANEL_Y = "panel_y"
        @Volatile var onStartupResult: ((Int, String?) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private var capturer: ScreenCapturer? = null
    private var startupJob: Job? = null
    private var startupPending = false

    private lateinit var controller: GameController
    private lateinit var panel: LinearLayout
    private lateinit var panelLp: WindowManager.LayoutParams
    private lateinit var status: TextView
    private lateinit var markers: MarkerView
    private lateinit var markersLp: WindowManager.LayoutParams
    private var noteOverlay: NoteOverlayController? = null
    private var busy = false
    @Volatile private var progressGen = 0

    private lateinit var btnShowNotes: Button
    private lateinit var btnUseNotes: Button
    private lateinit var btnConfirm: Button
    private lateinit var btnPending: Button
    private lateinit var btnCollapse: Button
    private lateinit var statusScroll: ScrollView
    private lateinit var extraPanelView: LinearLayout
    private var panelCollapsed = false

    override fun onBind(i: Intent?): IBinder? = null

    private fun notifyStartup(code: Int, msg: String? = null) {
        if (!startupPending) return
        startupPending = false
        val cb = onStartupResult
        onStartupResult = null
        if (cb != null) Handler(Looper.getMainLooper()).post { cb(code, msg) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data")
        }
        val calRects = intent?.getIntArrayExtra(EXTRA_CAL_RECTS)
        GameLog.init(applicationContext, forceNew = true)
        GameLog.section("SERVİS BAŞLADI")
        GameLog.i("Service", "onStartCommand: kod=$code veri=${data != null} cal=${calRects?.size ?: 0} DEBUG_TDK=${GameController.DEBUG_TDK}")
        if (data == null) {
            GameLog.e("Service", "ekran yakalama izni verisi yok → servis kapanıyor")
            startupPending = true
            notifyStartup(STARTUP_ABORTED)
            stopSelf(); return START_NOT_STICKY
        }

        // Önceki çalışmadan kalan kaynak varsa temizle (Başlat tekrarlandıysa).
        startupJob?.cancel(); startupJob = null
        noteOverlay?.destroy(); noteOverlay = null
        if (::wm.isInitialized) {
            if (::panel.isInitialized) runCatching { wm.removeView(panel) }
            if (::markers.isInitialized) runCatching { wm.removeView(markers) }
        }
        capturer?.stopSession()

        startupPending = true
        startForeground(1, notification())          // Android 14: önce foreground, sonra projection
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val cap = capturer ?: ScreenCapturer(applicationContext, wm).also { capturer = it }
        cap.start(code, data) { stopSelf() }

        if (calRects != null && calRects.size >= 10) {
            startupJob = scope.launch {
                val errMsg = StartupFilterChecker.check(calRects, cap)
                if (errMsg == null) {
                    finishStartupOk()
                } else {
                    notifyStartup(STARTUP_FILTER, errMsg)
                    stopSelf()
                }
            }
        } else {
            finishStartupOk()
        }
        return START_NOT_STICKY
    }

    private fun finishStartupOk() {
        controller = CrossUpApp.container(applicationContext).createGameController()
        GameLog.i("Service", "GameController hazır")
        setupOverlay()
        noteOverlay = NoteOverlayController(
            context = this,
            wm = wm,
            markers = markers,
            controller = controller,
            setMarkersTouchable = ::setMarkersTouchable,
            setOverlayVisible = ::setOverlayVisible,
            refreshNotes = ::refreshNotes,
            onStatus = { status.text = it },
            onShowNotesEnabled = { btnShowNotes.text = "👁 Notlar: görünür" }
        )
        markers.onTap = { x, y -> noteOverlay?.onBoardTap(x, y) }
        GameLog.i("Service", "yakalama + overlay kuruldu | ${GameLog.mem()}")
        notifyStartup(STARTUP_OK)
    }

    private suspend fun capture(label: String = "ekran"): Bitmap =
        (capturer ?: error("ScreenCapturer başlatılmamış")).capture(label, ::setOverlayVisible)

    /** Bulut bağlıysa verileri arka planda eşitler (sessiz). */
    private fun cloudPush() {
        if (CloudSync.uri(applicationContext) == null) return
        val app = applicationContext
        AppScope.launch { CloudSync.sync(app) }
    }

    // ---------- overlay ----------
    private fun setOverlayVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.INVISIBLE
        // Not modunda ana panel GONE olmalı (INVISIBLE kalırsa penceresi dokunuşları yutar).
        panel.visibility = if (noteOverlay?.isActive == true) View.GONE else vis
        markers.visibility = vis
        noteOverlay?.setVisible(v)
    }

    private fun btn(t: String, weight: Float = 1f, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 10f; isAllCaps = false; minWidth = 0; minimumWidth = 0
        setPadding(8, 0, 8, 0)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
        setOnClickListener {
            GameLog.i("UI", "BUTON: '$t' | ${controller.scoreLabel()} | ${controller.turns.label}")
            onClick()
        }
    }

    private fun setupOverlay() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        markers = MarkerView(this)
        // Normalde dokunulamaz (oyuna dokunuşlar geçer). Sadece not modunda dokunulabilir olur.
        markersLp = WindowManager.LayoutParams(-1, -1, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                // Çentikli ekranlarda işaretlerin kaymaması için tüm ekranı kapla.
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        wm.addView(markers, markersLp)

        status = object : TextView(this@CaptureService) {
            override fun setText(text: CharSequence?, type: android.widget.TextView.BufferType?) {
                GameLog.d("Panel", "panel metni: " + text)
                super.setText(text, type)
            }
        }.apply {
            setTextColor(Color.WHITE); textSize = 12f
            val waiting = PendingStore.get(applicationContext).sessionCount()
            text = "Hazır. 'Analiz'e bas." +
                (if (waiting > 0) "\n📋 Onay bekleyen $waiting bulmaca var ('Bekleyen' tuşuna bas)." else "")
        }
        // İkincil araçlar: varsayılan olarak gizli, ⚙ tuşuyla açılır/kapanır.
        btnConfirm = btn("Onay") {
            val on = !PendingStore.confirmEnabled(applicationContext)
            PendingStore.setConfirmEnabled(applicationContext, on)
            refreshConfirmUi()
            GameLog.i("UI", "onay modu değişti → ${if (on) "AÇIK" else "KAPALI"}")
            status.text = if (on)
                "Kelime onayı AÇIK: yeni kelimeler önce sana sorulur, sen onaylayınca kaydedilir."
            else
                "Kelime onayı KAPALI: yeni kelimeler sormadan doğrudan kaydedilir."
        }
        btnPending = btn("Bekleyen") { openReview() }
        btnShowNotes = btn("👁 Notlar: görünür") {
            markers.showNotes = !markers.showNotes
            btnShowNotes.text = if (markers.showNotes) "👁 Notlar: görünür" else "👁 Notlar: gizli"
            GameLog.i("UI", "not görünürlüğü → ${if (markers.showNotes) "görünür" else "gizli"}")
            markers.invalidate()
        }
        btnUseNotes = btn("Analizde: açık") {
            controller.useNotes = !controller.useNotes
            btnUseNotes.text = if (controller.useNotes) "Analizde: açık" else "Analizde: kapalı"
            GameLog.i("UI", "analizde not kullanımı → ${if (controller.useNotes) "açık" else "kapalı"}")
        }
        val extraRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Öğren") { learn() })
            addView(btn("Yeni oyun") {
                status.text = controller.resetGame()
                noteOverlay?.clearBoard()
                markers.board = null
                markers.clear()
                refreshNotes()
            })
            addView(btnPending)
        }
        val extraRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnConfirm)
            addView(btnShowNotes)
            addView(btnUseNotes)
        }
        val extraPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(extraRow1)
            addView(extraRow2)
        }
        extraPanelView = extraPanel

        btnCollapse = btn("▴", 0.5f) {
            setPanelCollapsed(!panelCollapsed)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Analiz", 1.4f) { analyze() })
            addView(btn("✏ Not", 1.1f) { enterNoteMode() })
            addView(btn("⚙", 0.55f) {
                if (panelCollapsed) setPanelCollapsed(false)
                extraPanel.visibility = if (extraPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            })
            addView(btnCollapse)
            addView(btn("✕", 0.55f) { stopSelf() })
        }

        val dm = resources.displayMetrics
        // Uzun açıklamalar için kaydırılabilir, sınırlı yükseklikte metin alanı.
        val maxTextH = (dm.heightPixels * 0.26f).toInt()
        val scroll = object : ScrollView(this@CaptureService) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(maxTextH, View.MeasureSpec.AT_MOST))
            }
        }
        scroll.addView(status)
        statusScroll = scroll
        val panelW = (dm.widthPixels * 0.92f).toInt()
        val maxX = (dm.widthPixels - panelW).coerceAtLeast(0)
        val maxY = (dm.heightPixels - 100).coerceAtLeast(0)
        val overlayPrefs = getSharedPreferences(PREF_OVERLAY, MODE_PRIVATE)
        val defaultX = (dm.widthPixels * 0.04f).toInt().coerceIn(0, maxX)
        val defaultY = (dm.heightPixels * 0.55f).toInt().coerceIn(0, maxY)
        panelLp = WindowManager.LayoutParams(
            panelW, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = overlayPrefs.getInt(KEY_PANEL_X, defaultX).coerceIn(0, maxX)
            y = overlayPrefs.getInt(KEY_PANEL_Y, defaultY).coerceIn(0, maxY)
        }

        // Sürükleme tutamacı (görsel ipucu; panelin herhangi bir yerinden tutup sürüklenebilir).
        val handle = TextView(this).apply {
            text = "⠿ sürükle ⠿"; setTextColor(0xFFBBBBBB.toInt()); textSize = 11f
            gravity = Gravity.CENTER; setPadding(0, 6, 0, 8)
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        panel = object : LinearLayout(this@CaptureService) {
            private var sx = 0
            private var sy = 0
            private var ox = 0f
            private var oy = 0f
            private var dragging = false
            private var touchInScroll = false

            private fun updatePos(rawX: Float, rawY: Float) {
                panelLp.x = (sx + (rawX - ox).toInt()).coerceIn(0, dm.widthPixels - panelLp.width)
                panelLp.y = (sy + (rawY - oy).toInt()).coerceIn(0, dm.heightPixels - 100)
                wm.updateViewLayout(this, panelLp)
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = panelLp.x; sy = panelLp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = false
                        touchInScroll = ev.x >= scroll.left && ev.x <= scroll.right &&
                            ev.y >= scroll.top && ev.y <= scroll.bottom
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - ox
                        val dy = ev.rawY - oy
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            val canScrollText = touchInScroll &&
                                kotlin.math.abs(dy) > kotlin.math.abs(dx) &&
                                ((dy < 0f && scroll.canScrollVertically(1)) || (dy > 0f && scroll.canScrollVertically(-1)))
                            if (!canScrollText) {
                                dragging = true
                                sx = panelLp.x; sy = panelLp.y
                                ox = ev.rawX; oy = ev.rawY
                                return true
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = panelLp.x; sy = panelLp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = true
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging) updatePos(ev.rawX, ev.rawY)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            getSharedPreferences(PREF_OVERLAY, MODE_PRIVATE).edit()
                                .putInt(KEY_PANEL_X, panelLp.x)
                                .putInt(KEY_PANEL_Y, panelLp.y)
                                .apply()
                        }
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xCC000000.toInt()); setPadding(14, 0, 14, 6)
            addView(handle); addView(scroll); addView(row); addView(extraPanel)
        }
        wm.addView(panel, panelLp)
        refreshConfirmUi()
        GameLog.i("Overlay", "panel eklendi: x=${panelLp.x} y=${panelLp.y} genişlik=${panelLp.width}")
    }

    private fun setPanelCollapsed(collapsed: Boolean) {
        panelCollapsed = collapsed
        statusScroll.visibility = if (collapsed) View.GONE else View.VISIBLE
        if (collapsed) extraPanelView.visibility = View.GONE
        btnCollapse.text = if (collapsed) "▾" else "▴"
    }

    /** Onay düğmesinin ve bekleyen sayacının yazısını günceller. */
    private fun refreshConfirmUi() {
        val on = PendingStore.confirmEnabled(applicationContext)
        btnConfirm.text = if (on) "✔ Onay: açık" else "Onay: kapalı"
        btnPending.text = "📋 Bekleyen (${PendingStore.get(applicationContext).sessionCount()})"
    }

    /** Onay ekranını açar (bekleyen kelimeler, çözülmemiş yuvalar, bulmaca görüntüsü). */
    private fun openReview() {
        if (PendingStore.get(applicationContext).sessionCount() == 0) {
            status.text = "Onay bekleyen bir şey yok."
            return
        }
        try {
            startActivity(
                Intent(this, ReviewActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        } catch (e: Throwable) {
            GameLog.e("Review", "onay ekranı açılamadı", e)
            status.text = "Onay ekranı açılamadı: ${e.message ?: e.javaClass.simpleName}\nUygulamayı açıp 'Bekleyen onaylar' tuşuna bas."
        }
    }

    // ---------- "Bu harf hangisi?" penceresi ----------
    private suspend fun askLetter(crop: Bitmap, guess: Char?, remaining: Int): Char? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Char?> { cont ->
                val dm = resources.displayMetrics
                val box = LinearLayout(this@CaptureService)
                var removed = false
                fun finish(ch: Char?) {
                    GameLog.i("AskLetter", "kullanıcı cevabı: ${ch ?: "ATLA"}")
                    if (!removed) { removed = true; runCatching { wm.removeView(box) } }
                    if (cont.isActive) cont.resume(ch)
                }

                box.orientation = LinearLayout.VERTICAL
                GameLog.i("AskLetter", "'Bu harf hangisi?' penceresi açıldı: tahmin=${guess ?: "yok"} kalan=$remaining")
                box.setBackgroundColor(0xEE000000.toInt())
                box.setPadding(16, 16, 16, 16)

                box.addView(TextView(this@CaptureService).apply {
                    setTextColor(Color.WHITE); textSize = 14f
                    text = "Bu harf hangisi? (kalan: $remaining)\nHarf değilse 'Atla'ya bas." +
                        (if (guess != null) "\nTahmin: $guess (yeşil)" else "")
                })
                box.addView(ImageView(this@CaptureService).apply {
                    setImageBitmap(crop)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFFDDDDDD.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.12f).toInt()
                    ).apply { topMargin = 8; bottomMargin = 8 }
                })
                for (chunk in TR_ALPHABET.chunked(6)) {
                    val r = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
                    for (c in chunk) {
                        r.addView(btn(c.toString()) { finish(c) }.also {
                            it.textSize = 16f
                            if (c == guess) it.setBackgroundColor(0xFF2E7D32.toInt())
                        })
                    }
                    box.addView(r)
                }
                val skipRow = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
                skipRow.addView(btn("Atla (bilmiyorum)") { finish(null) })
                box.addView(skipRow)

                val lp = WindowManager.LayoutParams(
                    (dm.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = (dm.heightPixels * 0.06f).toInt()
                }
                wm.addView(box, lp)
                cont.invokeOnCancellation { box.post { finish(null) } }
            }
        }

    private fun analyze() {
        if (busy) { GameLog.w("Analyze", "ANALİZ isteği yok sayıldı: başka işlem sürüyor"); return }
        if (panelCollapsed) setPanelCollapsed(false)
        busy = true; status.text = "Ekran yakalanıyor…"
        val gen = ++progressGen
        scope.launch {
            val tStart = System.currentTimeMillis()
            GameLog.section("ANALİZ (Analiz tuşu)")
            try {
                val bmp = capture("analiz")
                val a = withTimeoutOrNull(300_000) {
                    withContext(Dispatchers.Default) {
                        controller.analyze(bmp, { c, g, n -> askLetter(c, g, n) }) { msg ->
                            status.post { if (progressGen == gen) status.text = msg }
                        }
                    }
                } ?: error("Analiz zaman aşımına uğradı.")
                progressGen++
                show(a)
                GameLog.i("Analyze", "ANALİZ bitti, toplam süre=${System.currentTimeMillis() - tStart}ms")
            } catch (e: CancellationException) {
                progressGen++
                throw e
            } catch (e: Throwable) {
                progressGen++
                android.util.Log.e("CrossUp", "analyze", e)
                GameLog.e("Analyze", "ANALİZ HATASI", e)
                status.text = "Hata: ${e.message ?: e.javaClass.simpleName}"
            } finally { busy = false; cloudPush(); refreshConfirmUi() }
        }
    }

    /** Sadece öğrenme: ekrandaki dolu yuvaları veritabanına kaydeder. */
    private fun learn() {
        if (busy) { GameLog.w("Learn", "ÖĞREN isteği yok sayıldı: başka işlem sürüyor"); return }
        busy = true; status.text = "Ekran yakalanıyor…"
        val gen = ++progressGen
        scope.launch {
            GameLog.section("ÖĞREN (tuş)")
            try {
                val bmp = capture("ogren")
                val r = withTimeoutOrNull(300_000) {
                    withContext(Dispatchers.Default) {
                        controller.learn(bmp, { c, g, n -> askLetter(c, g, n) }) { msg ->
                            status.post { if (progressGen == gen) status.text = msg }
                        }
                    }
                } ?: error("Zaman aşımı.")
                progressGen++
                markers.clear()
                if (r.confirmMode) {
                    val n = r.queued + r.unsolved
                    status.text = if (n == 0) {
                        "Öğren: yeni kelime yok (hepsi zaten kayıtlı).\n" +
                            (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                            "Kayıtlı toplam: ${r.total}"
                    } else {
                        "Onay bekleyen: ${r.queued} kelime" +
                            (if (r.unsolved > 0) ", ${r.unsolved} çözülmemiş yuva" else "") + "\n" +
                            (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                            "Onay ekranı açılıyor…"
                    }
                    refreshConfirmUi()
                    if (n > 0) openReview()
                } else {
                    status.text = "Öğrenme bitti.\n" +
                        "Dolu yuva: ${r.fullSlots} → yeni kelime: ${r.added}\n" +
                        (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                        "Kayıtlı toplam: ${r.total}"
                }
            } catch (e: CancellationException) {
                progressGen++
                throw e
            } catch (e: Throwable) {
                progressGen++
                android.util.Log.e("CrossUp", "learn", e)
                GameLog.e("Learn", "ÖĞREN HATASI", e)
                status.text = "Hata: ${e.message ?: e.javaClass.simpleName}"
            } finally { busy = false; cloudPush(); refreshConfirmUi() }
        }
    }

    /** Sonucu göster: ekranda koyulacak harfler işaretlenir, panelde plan ve nedenler yazar. */
    private fun show(a: Analysis) {
        markers.set(a)
        refreshNotes()
        if (a.noteWarn.isNotEmpty()) {
            Toast.makeText(this, a.noteWarn, Toast.LENGTH_LONG).show()
        }
        val p = a.plan
        val moves = when {
            p.swap.isNotEmpty() -> "HARF DEĞİŞTİR: " + p.swap.joinToString(" ")
            p.pass -> "PAS"
            else -> p.placements.joinToString("   ") { "${it.letter} → (${it.cell.r + 1},${it.cell.c + 1})" }
        }
        val sb = StringBuilder()
        sb.append("Raf: ").append(a.rack.joinToString("")).append("\n").append(moves)
        if (p.lines.isNotEmpty()) sb.append("\n").append(p.lines.joinToString("\n"))
        if (a.note.isNotEmpty()) sb.append("\n").append(a.note)
        status.text = sb.toString()
        GameLog.i("Show", "KULLANICIYA GÖSTERİLEN:\n" + sb.toString())
        for (pl in p.placements) {
            val r = a.board.cellRects[pl.cell.r][pl.cell.c]
            GameLog.d("Show", "işaret: ${pl.letter} → hücre(${pl.cell.r + 1},${pl.cell.c + 1}) piksel=[${r.x0},${r.y0}-${r.x1},${r.y1}] olasılık=${GameLog.f(pl.p)}")
        }
    }

    private fun refreshNotes() {
        markers.notes = controller.notes.snapshot()
        markers.solved = controller.solvedNotes.snapshot()
        markers.invalidate()
    }

    private fun setMarkersTouchable(t: Boolean) {
        markersLp.flags = if (t) markersLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else markersLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(markers, markersLp) }
    }

    private fun enterNoteMode() {
        if (busy) { GameLog.w("Notes", "NOT isteği yok sayıldı: başka işlem sürüyor"); return }
        busy = true; status.text = "Tahta okunuyor…"
        scope.launch {
            GameLog.section("NOT MODU AÇILIYOR (tuş)")
            try {
                val bmp = capture("not")
                val fallback = noteOverlay?.board ?: markers.board
                val b = withContext(Dispatchers.Default) {
                    try {
                        controller.readGrid(bmp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (fallback == null) throw e
                        GameLog.w("Notes", "tahta yeniden okunamadı (${e.message}), son bilinen ızgara kullanılıyor")
                        fallback
                    }
                }
                noteOverlay?.enter(b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("CrossUp", "enterNoteMode", e)
                GameLog.e("Notes", "NOT MODU HATASI", e)
                status.text = "Hata: ${e.message ?: e.javaClass.simpleName}"
            } finally { busy = false }
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", getString(R.string.notif_channel_capture), NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "cap").setContentTitle(getString(R.string.notif_capture_title))
            .setSmallIcon(R.drawable.ic_notif_crossup).build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        GameLog.w("Service", "uygulama son uygulamalardan kaydırıldı (onTaskRemoved) | ${GameLog.mem()}")
        GameLog.flush()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            GameLog.w("Service", "bellek uyarısı onTrimMemory level=$level | ${GameLog.mem()}")
            GameLog.flush()
        }
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        GameLog.section("SERVİS KAPANIYOR")
        scope.cancel()
        notifyStartup(STARTUP_ABORTED)
        noteOverlay?.destroy(); noteOverlay = null
        if (::wm.isInitialized) {
            if (::panel.isInitialized) runCatching { wm.removeView(panel) }
            if (::markers.isInitialized) runCatching { wm.removeView(markers) }
        }
        capturer?.release(); capturer = null
        GameLog.i("Service", "servis kapandı")
        GameLog.flush()
        super.onDestroy()
    }
}
