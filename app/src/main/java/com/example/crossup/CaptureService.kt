package com.example.crossup.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.*
import android.widget.*
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.PendingStore
import com.example.crossup.ReviewActivity
import com.example.crossup.GameLog
import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.game.Analysis
import com.example.crossup.game.GameController
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot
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
        @Volatile var onStartupResult: ((Int, String?) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private val thread = HandlerThread("cap").apply { start() }
    private val lock = Any()
    private var held: Image? = null
    @Volatile private var heldAt = 0L
    @Volatile private var frames = 0
    private var startupJob: Job? = null
    private var startupPending = false

    private lateinit var controller: GameController
    private lateinit var panel: LinearLayout
    private lateinit var panelLp: WindowManager.LayoutParams
    private lateinit var status: TextView
    private lateinit var markers: MarkerView
    private var busy = false
    @Volatile private var progressGen = 0

    // ---------- Not (kalem) modu ----------
    private lateinit var markersLp: WindowManager.LayoutParams
    private var kb: LinearLayout? = null
    private var kbLp: WindowManager.LayoutParams? = null
    private var kbInfo: TextView? = null
    private lateinit var btnShowNotes: Button
    private lateinit var btnUseNotes: Button
    private lateinit var btnConfirm: Button
    private lateinit var btnPending: Button
    private var noteMode = false
    private var noteDir = Dir.ACROSS
    private var noteSel: CellPos? = null
    private var noteBoard: ParsedBoard? = null
    private var lastClearTap = 0L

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
        val data: Intent? = intent?.getParcelableExtra("data")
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
        if (::wm.isInitialized) {
            kb?.let { v -> runCatching { wm.removeView(v) } }; kb = null
            if (::panel.isInitialized) runCatching { wm.removeView(panel) }
            if (::markers.isInitialized) runCatching { wm.removeView(markers) }
        }
        synchronized(lock) { held?.close(); held = null; heldAt = 0L; frames = 0 }
        vd?.release(); vd = null
        reader?.close(); reader = null
        val oldProj = projection
        projection = null
        oldProj?.stop()

        startupPending = true
        startForeground(1, notification())          // Android 14: önce foreground, sonra projection
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection !== proj) return
                GameLog.w("Service", "MediaProjection durduruldu (sistem/kullanıcı) → servis kapanıyor")
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        setupCapture()
        if (calRects != null && calRects.size >= 10) {
            startupJob = scope.launch { runStartupFilterCheck(calRects) }
        } else {
            finishStartupOk()
        }
        return START_NOT_STICKY
    }

    /**
     * Başlatma sırasında MainActivity'deki bilinen referans şeridini (beyaz #FFFFFF + mavi #2196F3)
     * gerçek yakalanan kareden ölçerek Twilight / mavi ışık / karartma / gri tonlama filtresi olup olmadığını doğrular.
     * Renk değişimi tespit edilirse overlay hiç açılmaz, kullanıcı uyarılır ve servis kapatılır.
     */
    private suspend fun runStartupFilterCheck(calRects: IntArray) {
        delay(250) // Ekran yakalama izin penceresinin kapanma animasyonu bitsin.
        val screenW = calRects[8]
        val screenH = calRects[9]
        var lastBmp: Bitmap? = null
        var lastWhite: Triple<Int, Int, Int>? = null
        var lastBlue: Triple<Int, Int, Int>? = null

        for (attempt in 1..8) {
            val bmp = synchronized(lock) { held?.toBitmap() }
            if (bmp != null) {
                val sx = if (screenW > 0) bmp.width.toFloat() / screenW else 1f
                val sy = if (screenH > 0) bmp.height.toFloat() / screenH else 1f
                val wRgb = sampleMedianRgb(bmp, calRects[0], calRects[1], calRects[2], calRects[3], sx, sy)
                val cRgb = sampleMedianRgb(bmp, calRects[4], calRects[5], calRects[6], calRects[7], sx, sy)
                if (wRgb != null && cRgb != null) {
                    lastBmp = bmp
                    lastWhite = wRgb
                    lastBlue = cRgb
                    val (wr, wg, wb) = wRgb
                    val (cr, cg, cb) = cRgb
                    val wMaxDiff = maxOf(255 - wr, 255 - wg, 255 - wb)
                    val wTint = maxOf(wr, wg, wb) - minOf(wr, wg, wb)
                    val cMaxDiff = maxOf(
                        kotlin.math.abs(cr - 0x21),
                        kotlin.math.abs(cg - 0x96),
                        kotlin.math.abs(cb - 0xF3)
                    )
                    val whiteOk = wMaxDiff < 10 && wTint < 8
                    val colorOk = cMaxDiff < 14
                    if (whiteOk && colorOk) {
                        GameLog.i("Filter", "başlangıç renk kontrolü TEMİZ (deneme #$attempt): beyaz=($wr,$wg,$wb) mavi=($cr,$cg,$cb)")
                        finishStartupOk()
                        return
                    }
                    GameLog.d("Filter", "başlangıç renk kontrolü deneme #$attempt: beyaz=($wr,$wg,$wb) [sapma=$wMaxDiff ton=$wTint] mavi=($cr,$cg,$cb) [sapma=$cMaxDiff]")
                }
            }
            if (attempt < 8) delay(150)
        }

        val wRgb = lastWhite
        val cRgb = lastBlue
        if (wRgb == null || cRgb == null) {
            GameLog.w("Filter", "başlangıç renk kontrolü: kare/örnek alınamadı (frames=$frames), kontrol atlanıp devam ediliyor")
            finishStartupOk()
            return
        }

        val (wr, wg, wb) = wRgb
        val (cr, cg, cb) = cRgb
        val wMaxDiff = maxOf(255 - wr, 255 - wg, 255 - wb)
        val wTint = maxOf(wr, wg, wb) - minOf(wr, wg, wb)
        lastBmp?.let { GameLog.d("Filter", "başlangıç filtre görüntüsü: " + GameLog.saveShot(it, "startup_filter")) }
        GameLog.w("Filter", "başlangıç renk kontrolü BAŞARISIZ: beyaz=($wr,$wg,$wb) [beklenen 255,255,255] mavi=($cr,$cg,$cb) [beklenen 33,150,243] → başlatma iptal")

        val msg = when {
            wTint >= 8 ->
                "Ekranda renk değişimi tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Twilight, gece ışığı, göz konforu veya benzeri bir ekran filtresi açık görünüyor. " +
                    "Renkler değiştiği için harf ve tahta okuma hatalı çalışır.\n\n" +
                    "Başlatmak için önce filtreyi kapatmalısın."
            wMaxDiff >= 10 && wr < 40 && wg < 40 && wb < 40 ->
                "Ekranda renk ters çevirme veya aşırı karartma tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Başlatmak için önce bu ekran filtresini kapatmalısın."
            wMaxDiff >= 10 ->
                "Ekranda karartma filtresi tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Twilight karartması, Ekstra karartma (Extra dim) veya benzeri bir filtre açık görünüyor. " +
                    "Başlatmak için önce filtreyi kapatmalısın."
            else ->
                "Ekranda renk filtresi tespit edildi (referans mavi $cr,$cg,$cb görünüyor).\n\n" +
                    "Gri tonlama (Uyku modu), renk düzeltme veya benzeri bir ekran filtresi açık görünüyor. " +
                    "Başlatmak için önce filtreyi kapatmalısın."
        }

        notifyStartup(STARTUP_FILTER, msg)
        stopSelf()
    }

    private fun finishStartupOk() {
        controller = GameController(applicationContext)
        GameLog.i("Service", "GameController hazır")
        setupOverlay()
        GameLog.i("Service", "yakalama + overlay kuruldu | ${GameLog.mem()}")
        notifyStartup(STARTUP_OK)
    }

    private fun sampleMedianRgb(
        bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, sx: Float, sy: Float
    ): Triple<Int, Int, Int>? {
        val rx0 = (x0 * sx).toInt()
        val ry0 = (y0 * sy).toInt()
        val rx1 = (x1 * sx).toInt()
        val ry1 = (y1 * sy).toInt()
        val rw = rx1 - rx0
        val rh = ry1 - ry0
        if (rw < 6 || rh < 4) return null
        val ix0 = (rx0 + rw * 20 / 100).coerceIn(0, bmp.width - 1)
        val ix1 = (rx1 - rw * 20 / 100).coerceIn(ix0 + 1, bmp.width)
        val iy0 = (ry0 + rh * 25 / 100).coerceIn(0, bmp.height - 1)
        val iy1 = (ry1 - rh * 25 / 100).coerceIn(iy0 + 1, bmp.height)
        val rs = ArrayList<Int>(40)
        val gs = ArrayList<Int>(40)
        val bs = ArrayList<Int>(40)
        for (row in 0 until 4) {
            val y = (iy0 + (iy1 - iy0) * (row * 2 + 1) / 8).coerceIn(0, bmp.height - 1)
            for (col in 0 until 10) {
                val x = (ix0 + (ix1 - ix0) * (col * 2 + 1) / 20).coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                rs.add((p shr 16) and 0xFF)
                gs.add((p shr 8) and 0xFF)
                bs.add(p and 0xFF)
            }
        }
        if (rs.isEmpty()) return null
        rs.sort(); gs.sort(); bs.sort()
        return Triple(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
    }

    // ---------- yakalama (VirtualDisplay bir kez kurulur, Android 14 tek kullanımlık token) ----------
    private fun setupCapture() {
        val b = wm.currentWindowMetrics.bounds
        val w = b.width(); val h = b.height()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                synchronized(lock) { held?.close(); held = img; heldAt = System.currentTimeMillis(); frames++ }
            }, Handler(thread.looper))
        }
        vd = projection!!.createVirtualDisplay("crossup", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
            GameLog.i("Service", "yakalama kuruldu: ${w}x${h} dpi=${resources.displayMetrics.densityDpi}")
    }

    private suspend fun capture(label: String = "ekran"): Bitmap {
        val t0 = System.currentTimeMillis()
        val framesBefore = frames
        setOverlayVisible(false)
        delay(700)                                   // overlay kaybolsun, yeni kare gelsin (panel yakalanmasın)
        var extra = 0
        while (frames == framesBefore && extra < 300) {
            delay(50)
            extra += 50
        }
        val got = synchronized(lock) {
            val b = held?.toBitmap()
            val age = if (heldAt > 0L) System.currentTimeMillis() - heldAt else -1L
            Pair(b, age)
        }
        val bmp = got.first
        val age = got.second
        setOverlayVisible(true)
        GameLog.i("Capture", "ekran yakalandı ($label): ${if (bmp == null) "KARE YOK" else "${bmp.width}x${bmp.height}"} | son kare ${age}ms önce geldi | toplam kare=$frames (bekleme sırasında yeni=${frames - framesBefore}) | süre=${System.currentTimeMillis() - t0}ms | ${GameLog.mem()}")
        if (bmp == null) {
            GameLog.e("Capture", "ekran karesi alınamadı")
            error("Ekran karesi alınamadı")
        }
        if (age > 5000) GameLog.w("Capture", "UYARI: son kare ${age}ms önce geldi. Ekran değişmediği için eski kare olabilir.")
        GameLog.d("Capture", "ekran görüntüsü dosyası: " + GameLog.saveShot(bmp, label))
        return bmp
    }

    private fun Image.toBitmap(): Bitmap {
        val p = planes[0]
        val rowPad = p.rowStride - p.pixelStride * width
        val full = Bitmap.createBitmap(width + rowPad / p.pixelStride, height, Bitmap.Config.ARGB_8888)
        p.buffer.rewind(); full.copyPixelsFromBuffer(p.buffer)
        return Bitmap.createBitmap(full, 0, 0, width, height)
    }

    /** Bulut bağlıysa verileri arka planda eşitler (sessiz). */
    private fun cloudPush() {
        if (CloudSync.uri(applicationContext) == null) return
        val app = applicationContext
        Thread { CloudSync.sync(app) }.start()
    }

    // ---------- overlay ----------
    private fun setOverlayVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.INVISIBLE
        // Not modunda ana panel GONE olmalı (INVISIBLE kalırsa penceresi dokunuşları yutar).
        panel.visibility = if (noteMode) View.GONE else vis
        markers.visibility = vis
        kb?.visibility = vis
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
        markers.onTap = { x, y -> onBoardTap(x, y) }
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
            addView(btn("Yeni oyun") { status.text = controller.resetGame(); noteBoard = null; markers.board = null; markers.clear(); refreshNotes() })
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

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Analiz", 1.4f) { analyze() })
            addView(btn("✏ Not", 1.1f) { enterNoteMode() })
            addView(btn("⚙", 0.6f) {
                extraPanel.visibility = if (extraPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            })
            addView(btn("✕", 0.6f) { stopSelf() })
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
        panelLp = WindowManager.LayoutParams(
            (dm.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels * 0.04f).toInt(); y = (dm.heightPixels * 0.55f).toInt()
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
            startActivity(Intent(this, ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

    // =====================================================================
    //  NOT (KALEM) MODU
    //  - "✏ Not" → tahta okunur, ekranın altında QWERTY harf klavyesi açılır.
    //  - Hücreye dokun → seç; harfe bas → boşsa yazılır, sonraki hücreye geçer (dolu hücre atlanmaz).
    //  - İpucu (yeşil) hücresine dokun → o kelimenin ilk hücresi seçilir.
    //  - Seçili hücreye tekrar dokun → yön değişir (→ / ↓).
    //  - "Bitti" → katman dokunuşa kapanır, oyunu normal oynarsın; notlar ekranda kalır.
    //  - Ekran yakalanırken notlar zaten gizlenir (overlay kapanır), analiz bozulmaz.
    // =====================================================================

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
                val fallback = noteBoard ?: markers.board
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
                noteBoard = b
                markers.board = b
                markers.showNotes = true
                btnShowNotes.text = "👁 Notlar: görünür"
                val keep = noteSel
                noteSel = if (keep != null && keep.r in 0 until b.rows && keep.c in 0 until b.cols &&
                    b.kinds[keep.r][keep.c] != CellKind.CLUE) keep
                    else b.cellsOf(CellKind.EMPTY).firstOrNull()
                noteMode = true
                showKeyboard()
                setMarkersTouchable(true)
                setOverlayVisible(true)
                ensureDirValid()
                refreshNoteUi()
                GameLog.i("Notes", "not modu açıldı: not=${controller.notes.size}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("CrossUp", "enterNoteMode", e)
                GameLog.e("Notes", "NOT MODU HATASI", e)
                noteMode = false
                status.text = "Hata: ${e.message ?: e.javaClass.simpleName}"
            } finally { busy = false }
        }
    }

    private fun exitNoteMode() {
        noteMode = false
        noteSel = null
        markers.selected = null; markers.wordCells = emptyList()
        setMarkersTouchable(false)
        kb?.let { v -> runCatching { wm.removeView(v) } }
        kb = null; kbLp = null; kbInfo = null
        refreshNotes()
        setOverlayVisible(true)
        status.text = "Not modu kapandı. ${controller.notes.size} not (mavi), ${controller.solvedNotes.size} analiz çözümü (yeşil) görünür.\n" +
            "Sıran gelince oyunu normal oyna; Analiz'e basınca notların tahmin olarak dikkate alınır."
        GameLog.i("Notes", "not modu kapandı: not=${controller.notes.size}")
    }

    private fun currentSlot(): WordSlot? {
        val b = noteBoard ?: return null
        val sel = noteSel ?: return null
        return b.slots.firstOrNull { it.dir == noteDir && sel in it.cells }
    }

    /** Seçili hücre bu yönde bir kelimede değilse, diğer yöne geç. */
    private fun ensureDirValid() {
        if (currentSlot() != null) return
        val b = noteBoard ?: return
        val sel = noteSel ?: return
        val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
        if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
    }

    private fun onBoardTap(x: Float, y: Float) {
        if (!noteMode) return
        val b = noteBoard ?: return
        var hit: CellPos? = null
        loop@ for (r in 0 until b.rows) for (c in 0 until b.cols) {
            val rc = b.cellRects[r][c]
            if (x >= rc.x0 && x < rc.x1 && y >= rc.y0 && y < rc.y1) { hit = CellPos(r, c); break@loop }
        }
        val h = hit ?: return
        when (b.kinds[h.r][h.c]) {
            CellKind.EMPTY, CellKind.FILLED -> {
                if (noteSel == h) {
                    // aynı hücreye tekrar dokunuş: yön değiştir (diğer yönde kelime varsa)
                    val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                    if (b.slots.any { it.dir == other && h in it.cells }) noteDir = other
                } else {
                    noteSel = h
                    ensureDirValid()
                }
            }
            CellKind.CLUE -> {
                val slots = b.slots.filter { it.clueCell == h }
                if (slots.isEmpty()) return
                val cur = currentSlot()
                val pick = if (cur != null && cur in slots && slots.size > 1) slots.first { it != cur }
                    else (slots.firstOrNull { it.dir == noteDir } ?: slots.first())
                noteDir = pick.dir
                noteSel = pick.cells.firstOrNull()
            }
        }
        refreshNoteUi()
    }

    private fun typeLetter(ch: Char) {
        val b = noteBoard ?: return
        val sel = noteSel ?: return
        if (b.kinds[sel.r][sel.c] == CellKind.EMPTY) {
            controller.putUserNote(sel, ch)
        }
        val slot = currentSlot()
        if (slot != null) {
            val i = slot.cells.indexOf(sel)
            val next = slot.cells.getOrNull(i + 1)
            if (next != null) noteSel = next
        }
        refreshNoteUi()
    }

    private fun backspace() {
        val b = noteBoard ?: return
        val sel = noteSel ?: return
        if (b.kinds[sel.r][sel.c] == CellKind.EMPTY &&
            (controller.notes.get(sel) != null || controller.solvedNotes.get(sel) != null)) {
            controller.removeNoteOrSolved(sel)
        } else {
            val slot = currentSlot()
            if (slot != null) {
                val i = slot.cells.indexOf(sel)
                val prev = slot.cells.getOrNull(i - 1)
                if (prev != null) {
                    noteSel = prev
                    if (b.kinds[prev.r][prev.c] == CellKind.EMPTY) controller.removeNoteOrSolved(prev)
                }
            }
        }
        refreshNoteUi()
    }

    private fun clearWordNotes() {
        val b = noteBoard ?: return
        val slot = currentSlot() ?: return
        var removed = 0
        for (p in slot.cells) {
            if (b.kinds[p.r][p.c] == CellKind.EMPTY) {
                if (controller.notes.get(p) != null || controller.solvedNotes.get(p) != null) removed++
                controller.removeNoteOrSolved(p)
            }
        }
        GameLog.i("Notes", "kelime notları silindi: ${if (slot.dir == Dir.ACROSS) "→" else "↓"}(${slot.clueCell.r + 1},${slot.clueCell.c + 1})×${slot.length} silinen=$removed")
        refreshNoteUi()
    }

    /** Seçimi, notları ve klavyedeki bilgi satırını günceller. */
    private fun refreshNoteUi() {
        val b = noteBoard
        val slot = currentSlot()
        markers.selected = noteSel
        markers.wordCells = slot?.cells ?: emptyList()
        markers.notes = controller.notes.snapshot()
        markers.solved = controller.solvedNotes.snapshot()
        markers.invalidate()
        val arrow = if (noteDir == Dir.ACROSS) "→" else "↓"
        val info = StringBuilder()
        val sel = noteSel
        if (sel != null) info.append("Seçili: satır ${sel.r + 1}, sütun ${sel.c + 1}  $arrow")
        else info.append("Bir hücreye dokun")
        if (slot != null && b != null) {
            val pat = slot.cells.joinToString(" ") { p ->
                when (b.kinds[p.r][p.c]) {
                    CellKind.FILLED -> (controller.letterAt(p) ?: '•').toString()
                    else -> (controller.notes.get(p) ?: controller.solvedNotes.get(p) ?: '_').toString()
                }
            }
            info.append("   ·   ${slot.length} harf:  ").append(pat)
        }
        info.append("   ·   not: ${controller.notes.size}  çözüm: ${controller.solvedNotes.size}")
        kbInfo?.text = info.toString()
    }

    private fun showKeyboard() {
        kb?.let { v -> runCatching { wm.removeView(v) } }
        val dm = resources.displayMetrics
        val d = dm.density
        val screenH = wm.currentWindowMetrics.bounds.height()
        val keyRadius = 6f * d
        val mH = (2 * d).toInt()
        val mV = (3 * d).toInt()

        fun keyBg(normal: Int, pressed: Int) = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(pressed); cornerRadius = keyRadius
            })
            addState(intArrayOf(), GradientDrawable().apply {
                setColor(normal); cornerRadius = keyRadius
            })
        }

        fun key(
            label: String,
            w: Float = 1f,
            heightDp: Int = 48,
            sp: Float = 18f,
            bg: Int = 0xFF2C2F36.toInt(),
            pressedBg: Int = 0xFF5C85D6.toInt(),
            fg: Int = Color.WHITE,
            onClick: () -> Unit
        ) = TextView(this).apply {
            text = label
            textSize = sp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            isClickable = true
            isFocusable = false
            background = keyBg(bg, pressedBg)
            layoutParams = LinearLayout.LayoutParams(0, (heightDp * d).toInt(), w).apply {
                setMargins(mH, mV, mH, mV)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }

        fun spacer(w: Float) = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, w)
        }

        val info = TextView(this).apply {
            setTextColor(0xFFE0E0E0.toInt()); textSize = 12f
            setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (4 * d).toInt())
        }
        kbInfo = info

        val handle = TextView(this).apply {
            text = "⠿ sürükle (klavyeyi taşı) ⠿"; setTextColor(0xFFAAAAAA.toInt()); textSize = 11f
            gravity = Gravity.CENTER; setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF014161A.toInt())
            val padH = (3 * d).toInt()
            setPadding(padH, 0, padH, (6 * d).toInt())
            addView(handle); addView(info)

            // 1) Türkçe özel harfler: ayrı üst satırda geniş tuşlar (ana QWERTY 10 tuşta kalsın)
            val trRow = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in "ÇĞİÖŞÜ") {
                trRow.addView(key(c.toString(), heightDp = 42, bg = 0xFF3A3F4B.toInt()) { typeLetter(c) })
            }
            addView(trRow)

            // 2) Standart mobil 10 tuşlu QWERTY düzeni (geniş dokunma alanı)
            val qwertyRows = listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")
            for ((idx, rowLetters) in qwertyRows.withIndex()) {
                val r = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
                when (idx) {
                    1 -> r.addView(spacer(0.4f))
                    2 -> r.addView(spacer(0.6f))
                }
                for (c in rowLetters) {
                    val fg = if (c == 'Q' || c == 'W' || c == 'X') 0xFF777C87.toInt() else Color.WHITE
                    r.addView(key(c.toString(), fg = fg) { typeLetter(c) })
                }
                when (idx) {
                    1 -> r.addView(spacer(0.4f))
                    2 -> r.addView(
                        key("⌫", w = 2.4f, sp = 20f, bg = 0xFF4A2E2E.toInt(), pressedBg = 0xFF7A3E3E.toInt()) {
                            backspace()
                        }
                    )
                }
                addView(r)
            }

            val ctl = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
            ctl.addView(key("→ / ↓", w = 1.0f, heightDp = 42, sp = 13f, bg = 0xFF343A46.toInt()) {
                val b = noteBoard
                val sel = noteSel
                if (b != null && sel != null) {
                    val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                    if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
                }
                refreshNoteUi()
            })
            ctl.addView(key("Kelime sil", w = 1.2f, heightDp = 42, sp = 13f, bg = 0xFF343A46.toInt()) {
                clearWordNotes()
            })
            val clearBtn = key(
                "Hepsini sil", w = 1.3f, heightDp = 42, sp = 13f,
                bg = 0xFF4A2E2E.toInt(), pressedBg = 0xFF7A3E3E.toInt()
            ) {}
            clearBtn.setOnClickListener {
                clearBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val now = System.currentTimeMillis()
                if (now - lastClearTap < 3000) {
                    controller.clearAllNotes(); lastClearTap = 0L
                    clearBtn.text = "Hepsini sil"
                    clearBtn.background = keyBg(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                    refreshNoteUi()
                } else {
                    lastClearTap = now
                    clearBtn.text = "Emin misin?"
                    clearBtn.background = keyBg(0xFFB71C1C.toInt(), 0xFFD32F2F.toInt())
                    clearBtn.postDelayed({
                        clearBtn.text = "Hepsini sil"
                        clearBtn.background = keyBg(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                    }, 3000)
                }
            }
            ctl.addView(clearBtn)
            ctl.addView(key(
                "Bitti", w = 1.1f, heightDp = 42, sp = 14f,
                bg = 0xFF2E7D32.toInt(), pressedBg = 0xFF43A047.toInt()
            ) { exitNoteMode() })
            addView(ctl)
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = (screenH - 320 * d).toInt().coerceAtLeast(0)
        }
        kbLp = lp

        var sy = 0; var oy = 0f
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sy = lp.y; oy = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = (sy + (e.rawY - oy).toInt()).coerceIn(0, screenH - (60 * d).toInt())
                    runCatching { wm.updateViewLayout(box, lp) }
                }
            }
            true
        }
        wm.addView(box, lp)
        kb = box
        box.post {
            if (kb === box && box.height > 0) {
                lp.y = (screenH - box.height - (16 * d).toInt()).coerceAtLeast(0)
                runCatching { wm.updateViewLayout(box, lp) }
            }
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "CrossUp", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "cap").setContentTitle("CrossUp asistanı çalışıyor")
            .setSmallIcon(android.R.drawable.ic_menu_view).build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        GameLog.w("Service", "uygulama son uygulamalardan kaydırıldı (onTaskRemoved) | ${GameLog.mem()}")
        GameLog.flush()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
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
        if (::wm.isInitialized) {
            kb?.let { v -> runCatching { wm.removeView(v) } }
            if (::panel.isInitialized) runCatching { wm.removeView(panel) }
            if (::markers.isInitialized) runCatching { wm.removeView(markers) }
        }
        synchronized(lock) { held?.close(); held = null }
        vd?.release(); reader?.close(); projection?.stop(); thread.quitSafely()
        GameLog.i("Service", "servis kapandı")
        GameLog.flush()
        super.onDestroy()
    }
}

/**
 * Hücrelerin üstüne çizer (ekran görüntüsü koordinatı = ekran koordinatı).
 * Planın önerdiği hamleler: kırmızı daire içinde koyulacak harf. Bilgisi olmayan hücreler: sarı nokta.
 * Kullanıcı notları: hücrede mavi (kalem) harf. Not modunda seçili kelime sarı, seçili hücre turuncu çerçeve.
 * Dokunulabilirlik pencere bayrağıyla (FLAG_NOT_TOUCHABLE) servis tarafından açılıp kapanır.
 */
class MarkerView(ctx: Context) : View(ctx) {
    private var a: Analysis? = null
    /** En son bilinen tahta (analizden veya not modundan); notları çizmek için gerekir. */
    var board: ParsedBoard? = null
    var notes: Map<CellPos, Char> = emptyMap()
    var solved: Map<CellPos, Char> = emptyMap()
    var showNotes = true
    var selected: CellPos? = null
    var wordCells: List<CellPos> = emptyList()
    var onTap: ((Float, Float) -> Unit)? = null

    private val bg = Paint().apply { color = 0xCCE53935.toInt(); style = Paint.Style.FILL }
    private val tx = Paint().apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }
    // Kelimesi bilinmeyen (bilgi yok) hücreler: küçük sarı nokta.
    private val unk = Paint().apply { color = 0xCCFFC107.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val wordTint = Paint().apply { color = 0x55FFEB3B.toInt(); style = Paint.Style.FILL }
    private val selFill = Paint().apply { color = 0x66FF9800.toInt(); style = Paint.Style.FILL }
    private val selLine = Paint().apply { color = 0xFFFF6D00.toInt(); style = Paint.Style.STROKE; strokeWidth = 5f }
    private val noteBg = Paint().apply { color = 0x2E1565C0.toInt(); style = Paint.Style.FILL }
    private val noteTx = Paint().apply { color = 0xFF0D47A1.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }
    private val solvedBg = Paint().apply { color = 0x282E7D32.toInt(); style = Paint.Style.FILL }
    private val solvedTx = Paint().apply { color = 0xFF1B5E20.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }

    fun set(x: Analysis) { a = x; board = x.board; invalidate() }
    fun clear() { a = null; invalidate() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) onTap?.invoke(e.x, e.y)
        return true
    }

    override fun onDraw(c: Canvas) {
        val b = board
        if (b != null) {
            // Seçili kelime ve seçili hücre (sadece not modunda doludur).
            for (p in wordCells) {
                val r = b.cellRects[p.r][p.c]
                c.drawRect(r.x0.toFloat(), r.y0.toFloat(), r.x1.toFloat(), r.y1.toFloat(), wordTint)
            }
            selected?.let { p ->
                val r = b.cellRects[p.r][p.c]
                c.drawRect(r.x0.toFloat(), r.y0.toFloat(), r.x1.toFloat(), r.y1.toFloat(), selFill)
                c.drawRect(r.x0.toFloat() + 3f, r.y0.toFloat() + 3f, r.x1.toFloat() - 3f, r.y1.toFloat() - 3f, selLine)
            }
            // Analizin kendi çözdüğü harfler (yeşil) ve kullanıcı notları (mavi): sadece hâlâ BOŞ olan hücrelerde.
            if (showNotes) {
                val plannedCells = a?.plan?.placements?.map { it.cell }?.toSet().orEmpty()
                for ((p, ch) in solved) {
                    if (p in notes || p in plannedCells) continue
                    if (p.r !in 0 until b.rows || p.c !in 0 until b.cols) continue
                    if (b.kinds[p.r][p.c] != CellKind.EMPTY) continue
                    val r = b.cellRects[p.r][p.c]
                    c.drawRect(r.x0.toFloat() + 2f, r.y0.toFloat() + 2f, r.x1.toFloat() - 2f, r.y1.toFloat() - 2f, solvedBg)
                    val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
                    solvedTx.textSize = (r.x1 - r.x0) * 0.62f
                    c.drawText(ch.toString(), cx, cy + solvedTx.textSize * 0.35f, solvedTx)
                }
                for ((p, ch) in notes) {
                    if (p.r !in 0 until b.rows || p.c !in 0 until b.cols) continue
                    if (b.kinds[p.r][p.c] != CellKind.EMPTY) continue
                    val r = b.cellRects[p.r][p.c]
                    c.drawRect(r.x0.toFloat() + 2f, r.y0.toFloat() + 2f, r.x1.toFloat() - 2f, r.y1.toFloat() - 2f, noteBg)
                    val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
                    noteTx.textSize = (r.x1 - r.x0) * 0.62f
                    c.drawText(ch.toString(), cx, cy + noteTx.textSize * 0.35f, noteTx)
                }
            }
        }
        val an = a ?: return
        for (uc in an.plan.unknownCells) {
            if (b != null && (uc.r !in 0 until b.rows || uc.c !in 0 until b.cols || b.kinds[uc.r][uc.c] != CellKind.EMPTY)) continue
            val r = an.board.cellRects[uc.r][uc.c]
            val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
            c.drawCircle(cx, cy, (r.x1 - r.x0) * 0.09f, unk)
        }
        for (pl in an.plan.placements) {
            if (b != null && (pl.cell.r !in 0 until b.rows || pl.cell.c !in 0 until b.cols || b.kinds[pl.cell.r][pl.cell.c] != CellKind.EMPTY)) continue
            val r = an.board.cellRects[pl.cell.r][pl.cell.c]
            val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
            val rad = (r.x1 - r.x0) * 0.38f
            c.drawCircle(cx, cy, rad, bg)
            tx.textSize = rad * 1.2f
            c.drawText(pl.letter.toString(), cx, cy + tx.textSize * 0.35f, tx)
        }
    }
}
